package tv.own.owntv.core.cinema

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import tv.own.owntv.core.metadata.MetadataImages
import tv.own.owntv.core.metadata.MetadataProvider
import tv.own.owntv.core.metadata.MetadataSearchResult
import tv.own.owntv.core.metadata.TitleNormalizer
import tv.own.owntv.core.network.HttpClient

/**
 * Finds a poster and a few facts for a card from TMDB, through the app's own [MetadataProvider].
 *
 * TMDB is the only source asked. It has the best data, it answers in Chinese when the app's metadata
 * language is Chinese — which is what a Chinese library is named in — and its pictures come from a
 * CDN that needs no `Referer`. It answers when the user has put their own TMDB key in Settings or
 * uses the shared Worker.
 *
 * A card is searched by everything its files know, not only the cleaned wall title: the raw folder
 * and file names, a bilingual name split into its scripts, and the year the name carries. The
 * cleaned title is tried first and a confident hit ends the lookup there, so the common card still
 * costs one request; only a title that matched nothing falls back to the other names and a search
 * without the year. The same search drives the title page's "match another title" list
 * ([candidates]), where the user picks the right record when names or years collide.
 *
 * A poster is never hotlinked: whatever is found is downloaded once into [posters] and the wall loads
 * a local file, so a slow or blocked CDN cannot leave a card blank that was already resolved.
 */
class CinemaScraper(
    private val http: HttpClient,
    private val metadata: MetadataProvider,
    private val posters: File,
) {

    /** What TMDB knows about [card]; null when it had no confident answer. */
    suspend fun scrape(card: CinemaCard): CinemaArt? {
        val best = gather(card, exhaustive = false).orEmpty().maxByOrNull { it.score } ?: return null
        if (best.score < MIN_SCORE) return null
        return artFrom(best.hit)
    }

    /**
     * Every plausible TMDB match for [card], best first — what the "match another title" list
     * offers. Null only when every search failed to get an answer; an empty list is a real "no
     * results".
     */
    suspend fun candidates(card: CinemaCard): List<MetadataSearchResult>? {
        val ranked = gather(card, exhaustive = true) ?: return null
        return ranked.map { it.hit }
    }

    /**
     * The record for a title the user picked by hand. Returned at once, without its poster: the
     * title page must flip to the chosen title immediately while the poster downloads.
     */
    fun fromMatch(hit: MetadataSearchResult): CinemaArt = CinemaArt(
        title = hit.title,
        year = hit.year,
        overview = hit.overview,
        rating = hit.rating?.let { formatRating(it) },
        source = SOURCE_TMDB,
        tmdbId = hit.tmdbId,
    )

    /** Downloads the picked title's poster (w500); null when TMDB has none or it cannot be read. */
    suspend fun posterFor(hit: MetadataSearchResult): String? =
        MetadataImages.poster(hit.posterPath, "w500")?.let { save(it) }

    private suspend fun artFrom(hit: MetadataSearchResult): CinemaArt =
        fromMatch(hit).copy(posterPath = posterFor(hit))

    /** One search request variant: a name the files carry and the year it carries, if any. */
    private data class Query(val text: String, val year: Int?)

    private data class Ranked(val hit: MetadataSearchResult, val score: Double)

    /**
     * Searches TMDB by the card's own names and years and ranks what came back.
     *
     * [exhaustive] asks every variant with and without the year — the list the user chooses from
     * has to include a title the automatic threshold would have rejected, and the year in a file
     * name can be a release year, an upload year or plain wrong. Without it the search stops at the
     * first confident answer, keeping the wall's scan as cheap as a one-query lookup.
     */
    private suspend fun gather(card: CinemaCard, exhaustive: Boolean): List<Ranked>? {
        val queries = queries(card)
        if (queries.isEmpty()) return emptyList()
        val series = card.kind == CinemaKind.SERIES
        val ranked = LinkedHashMap<Int, Ranked>()
        var answered = false

        fun record(query: Query, hits: List<MetadataSearchResult>) {
            val year = card.year ?: query.year
            for (hit in hits) {
                val score = maxOf(
                    CinemaMatchScorer.score(query.text, year, hit.title, hit.originalTitle, hit.year),
                    CinemaMatchScorer.score(card.title, year, hit.title, hit.originalTitle, hit.year),
                )
                val previous = ranked[hit.tmdbId]
                if (previous == null || score > previous.score) ranked[hit.tmdbId] = Ranked(hit, score)
            }
        }

        suspend fun ask(query: Query, year: Int?): Boolean {
            val hits = if (series) metadata.searchTv(query.text, year) else metadata.searchMovie(query.text, year)
            if (hits == null) return false
            answered = true
            record(query, hits)
            return true
        }

        if (exhaustive) {
            // Only the network runs side by side; results are merged on this coroutine so the
            // ranking map is never touched by two coroutines at once.
            val batches = coroutineScope {
                queries.map { query ->
                    async {
                        val requests = buildList {
                            add(query to query.year)
                            if (query.year != null) add(query to null)
                        }
                        requests.map { (q, y) ->
                            val hits = if (series) metadata.searchTv(q.text, y) else metadata.searchMovie(q.text, y)
                            q to hits
                        }
                    }
                }.awaitAll()
            }
            for (batch in batches) {
                for ((query, hits) in batch) {
                    if (hits == null) continue
                    answered = true
                    record(query, hits)
                }
            }
            if (!answered) return null
        } else {
            for (query in queries) {
                if (!ask(query, query.year)) return null
                var best = ranked.values.maxOfOrNull { it.score } ?: 0.0
                if (best >= MIN_SCORE) break
                if (query.year != null) {
                    if (!ask(query, null)) return null
                    best = ranked.values.maxOfOrNull { it.score } ?: 0.0
                    if (best >= MIN_SCORE) break
                }
            }
        }
        val sorted = ranked.values.sortedWith(
            compareByDescending<Ranked> { it.score }
                .thenByDescending { it.hit.popularity }
                .thenByDescending { it.hit.year ?: 0 },
        )
        return if (exhaustive) sorted.take(MAX_CANDIDATES) else sorted
    }

    /**
     * The names to ask TMDB about, most reliable first: the wall title, then the scripts of a
     * bilingual name on their own, then the raw folder (for a film alone in it) and file names.
     * A generic library folder ("电影", "Movies") says nothing about the film and is never asked.
     */
    private fun queries(card: CinemaCard): List<Query> {
        val out = LinkedHashMap<String, Query>()
        fun offer(text: String?, year: Int?) {
            val query = text?.trim().orEmpty()
            if (query.isEmpty()) return
            val key = query.lowercase()
            val existing = out[key]
            if (existing == null) out[key] = Query(query, year)
            else if (existing.year == null && year != null) out[key] = existing.copy(year = year)
        }
        fun offerName(raw: String?, genericFolder: Boolean = false) {
            if (raw.isNullOrBlank() || genericFolder) return
            val flat = raw.replace('.', ' ').replace('_', ' ')
            val normalized = TitleNormalizer.normalize(flat)
            // A bare file number ("00589", episode codes) says nothing about a title; TMDB's
            // fuzzy search would happily turn it into some unrelated film.
            if (normalized.query.none { it.isLetter() }) return
            offer(normalized.query, normalized.year)
            splitScripts(normalized.query).forEach { offer(it, normalized.year) }
        }
        offer(card.title, card.year)
        splitScripts(card.title).forEach { offer(it, card.year) }
        if (card.files.size == 1) {
            card.folder.lastOrNull()?.let { folder ->
                offerName(folder, genericFolder = CinemaLibrary.isGenericFolder(folder))
            }
        }
        offerName(card.primary.name.substringBeforeLast('.'))
        return out.values.toList()
    }

    /**
     * Splits "流浪地球 The Wandering Earth" into its Chinese and Latin runs: TMDB indexes each
     * title once per language, and a query mixing both matches neither.
     */
    private fun splitScripts(title: String): List<String> {
        val tokens = title.trim().split(WHITESPACE).filter { it.isNotBlank() }
        if (tokens.size < 2) return emptyList()
        val cjk = tokens.filter { token -> token.any(::isCjk) }
        if (cjk.isEmpty() || cjk.size == tokens.size) return emptyList()
        val latin = tokens.filterNot { it in cjk }
        return listOf(cjk.joinToString(" "), latin.joinToString(" ")).filter { it.length >= 2 }
    }

    private fun isCjk(c: Char): Boolean {
        val block = Character.UnicodeBlock.of(c) ?: return false
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.HANGUL_SYLLABLES
    }

    /**
     * The full TMDB record for a card that already matched ([CinemaArt.tmdbId]): backdrop, genres,
     * running time, cast, rating. One request, made by the repository's background enrichment so a
     * library of hundreds fills in without the user opening every title page.
     *
     * The backdrop and the large poster are both fetched at TMDB's original size: the backdrop is
     * the first screen of the title page, and the large poster is what stands in when a title has
     * no backdrop — the w500 poster on the wall would be blown up 2–3× there.
     *
     * Null when there is nothing to ask about or no answer — the caller keeps the artwork it had and
     * tries again after the retry window.
     */
    suspend fun details(card: CinemaCard, art: CinemaArt): CinemaArt? {
        // Records scraped before [CinemaArt.tmdbId] was kept have nothing to ask details about yet:
        // match the title again — one search — instead of leaving their title page without a
        // backdrop, cast and runtime forever.
        val id = art.tmdbId ?: resolveId(card, art) ?: return null
        val details = (if (card.kind == CinemaKind.SERIES) metadata.tvDetails(id) else metadata.movieDetails(id))
            ?: return null
        // A card whose w500 poster never made it to disk — the download failed when it was matched,
        // or a manifest picked by hand came without one — gets it here, from the same record the
        // details belong to, so a title page always has a poster to fall back on.
        val poster = art.posterPath ?: details.posterPath
            ?.let { MetadataImages.poster(it, "w500") }
            ?.let { save(it) }
        val backdrop = details.backdropPath
            ?.let { MetadataImages.backdrop(it, BACKDROP_SIZE) }
            ?.let { save(it) }
        val posterLarge = details.posterPath
            ?.let { MetadataImages.poster(it, POSTER_LARGE_SIZE) }
            ?.let { save(it) }
        // A film's collection and a show's seasons come from the same details response. Their
        // artwork is copied locally like every other poster, so the collection/seasons wall never
        // depends on a CDN either; the same URL is only downloaded once.
        val collection = details.collection
        val collectionPoster = collection?.posterPath
            ?.let { MetadataImages.poster(it, "w500") }
            ?.let { save(it) }
        val collectionBackdrop = collection?.backdropPath
            ?.let { MetadataImages.backdrop(it, "w1280") }
            ?.let { save(it) }
        // Only seasons this show actually has locally need their posters copied: ask for all
        // when nothing could be read from the folders, otherwise skip seasons not on the server.
        val localSeasons = if (card.kind == CinemaKind.SERIES) {
            CinemaSeasons.seasons(card, null).mapNotNull { it.seasonNumber }.toSet()
        } else {
            emptySet()
        }
        val seasons = details.seasons
            .filter { localSeasons.isEmpty() || it.seasonNumber in localSeasons }
            .map { season ->
                CinemaSeasonArt(
                    seasonNumber = season.seasonNumber,
                    name = season.name,
                    posterPath = season.posterPath
                        ?.let { MetadataImages.poster(it, "w500") }
                        ?.let { save(it) },
                    episodeCount = season.episodeCount,
                    year = season.year,
                )
            }
        return art.copy(
            title = details.title.takeIf { it.isNotBlank() && it != "?" } ?: art.title,
            year = details.year ?: art.year,
            overview = details.overview?.takeIf { it.isNotBlank() } ?: art.overview,
            rating = details.rating?.let { formatRating(it) } ?: art.rating,
            posterPath = poster ?: art.posterPath,
            backdropPath = backdrop ?: art.backdropPath,
            posterLargePath = posterLarge ?: art.posterLargePath,
            genres = details.genres,
            runtimeMinutes = details.runtime,
            cast = details.cast,
            tmdbId = id,
            detailsVersion = DETAILS_VERSION,
            collectionId = collection?.id,
            collectionName = collection?.name,
            collectionOverview = collection?.overview,
            collectionPosterPath = collectionPoster,
            collectionBackdropPath = collectionBackdrop,
            seasons = seasons,
        )
    }

    /** The TMDB id [art] was matched to, searched again when the record predates the saved id. */
    private suspend fun resolveId(card: CinemaCard, art: CinemaArt): Int? {
        val query = art.title?.takeIf { it.isNotBlank() } ?: card.title.trim()
        if (query.isEmpty()) return null
        val year = art.year ?: card.year
        val series = card.kind == CinemaKind.SERIES
        val results = (if (series) metadata.searchTv(query, year) else metadata.searchMovie(query, year)) ?: return null
        val best = results
            .map { it to CinemaMatchScorer.score(query, year, it.title, it.originalTitle, it.year) }
            .maxByOrNull { it.second } ?: return null
        return best.first.tmdbId.takeIf { best.second >= MIN_SCORE }
    }

    /** One decimal, no locale surprises: "7.5" reads the same everywhere the poster does. */
    private fun formatRating(value: Double): String {
        val tenths = kotlin.math.round(value * 10).toInt()
        return "${tenths / 10}.${tenths % 10}"
    }

    /**
     * Copies [url] into [posters] and returns its path; null when it cannot be read or is not a
     * picture worth keeping. The name is derived from the address, so asking twice costs one download.
     */
    suspend fun save(url: String): String? = withContext(Dispatchers.IO) {
        val extension = url.substringAfterLast('.', "").takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) } ?: "jpg"
        val name = "${digest(url)}.$extension"
        val target = File(posters, name)
        if (target.isFile && target.length() > 0) return@withContext target.absolutePath
        runCatching {
            http.get(url, userAgent = BROWSER_UA) { input ->
                posters.mkdirs()
                val partial = File(posters, "$name.part")
                partial.outputStream().use { out ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_POSTER_BYTES) throw java.io.IOException("poster too large")
                        out.write(buffer, 0, read)
                    }
                }
                if (!partial.renameTo(target)) {
                    partial.copyTo(target, overwrite = true)
                    partial.delete()
                }
            }
        }
        target.takeIf { it.isFile && it.length() > 0 }?.absolutePath
    }

    /**
     * Stores a picture that was already read (a sidecar on the server, fetched with that server's
     * sign-in) and returns its path. [name] only names the extension; [key] — the address it was read
     * from — is what makes the file unique, because every show's own picture tends to be called the
     * same thing and keying on the name alone left the whole wall showing one poster.
     */
    suspend fun saveBytes(key: String, name: String, bytes: ByteArray): String? = withContext(Dispatchers.IO) {
        val extension = name.substringAfterLast('.', "").takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) } ?: "jpg"
        val target = File(posters, "${digest(key)}.$extension")
        runCatching {
            posters.mkdirs()
            target.writeBytes(bytes)
        }
        target.takeIf { it.isFile && it.length() > 0 }?.absolutePath
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    internal companion object {
        /** Below this the best hit is a guess, and a wrong poster is worse than none. */
        const val MIN_SCORE = 0.6
        /** How many matches the "match another title" list shows — enough to choose from, one screen. */
        const val MAX_CANDIDATES = 12
        const val MAX_POSTER_BYTES = 8L * 1024 * 1024

        const val SOURCE_TMDB = "tmdb"
        /** Original size: the title page fills a 1080p/4K screen with these, so w1280 was still soft. */
        const val BACKDROP_SIZE = "original"
        const val POSTER_LARGE_SIZE = "original"
        /** Bump when the detail record gains fields older builds did not fetch (3: collection + season artwork). */
        const val DETAILS_VERSION = 3

        val WHITESPACE = Regex("""\s+""")

        val BROWSER_UA = "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
