package tv.own.owntv.core.cinema

import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.metadata.MetadataImages
import tv.own.owntv.core.metadata.MetadataProvider
import tv.own.owntv.core.metadata.TitleMatchScorer
import tv.own.owntv.core.network.HttpClient

/**
 * Finds a poster and a few facts for a card, from whatever source will answer.
 *
 * Douban first, then TMDB, then TVMaze, because none of them is good everywhere:
 *
 * 1. **Douban's suggest endpoint** — no key, and the only source that reliably knows Chinese
 *    titles, which is what a Chinese library is mostly made of. Its pictures refuse to load without
 *    a `Referer`, so every poster is copied onto this device and the wall reads it from disk.
 * 2. **TMDB** through the app's own [MetadataProvider] — the best data, and the fallback when Douban
 *    has nothing. It only answers when the user has put their own TMDB key in Settings; a build
 *    without one falls back to the shared Worker, which answers 403 to a fork it does not know —
 *    that reads here as "no answer", exactly like being offline.
 * 3. **TVMaze** — no key, shows only, and the one source with a usable poster for most Western series.
 *
 * A source that matched but could not hand over a picture does not end the search: the next one is
 * asked for the poster, and the first match is kept when nobody has one.
 *
 * A poster is never hotlinked: whatever is found is downloaded once into [posters] and the wall loads
 * a local file, so a slow or blocked CDN cannot leave a card blank that was already resolved.
 */
class CinemaScraper(
    private val http: HttpClient,
    private val metadata: MetadataProvider,
    private val posters: File,
) {

    /** Everything the sources found for [card]; null when none of them had a confident answer. */
    suspend fun scrape(card: CinemaCard): CinemaArt? {
        val query = card.title.trim()
        if (query.isEmpty()) return null
        val series = card.kind == CinemaKind.SERIES
        val douban = douban(query, card.year)
        if (douban?.posterPath != null) return douban
        val tmdb = tmdb(query, card.year, series)
        if (tmdb?.posterPath != null) return tmdb
        return douban ?: tmdb ?: if (series) tvmaze(query) else null
    }

    private suspend fun tmdb(query: String, year: Int?, series: Boolean): CinemaArt? {
        val results = (if (series) metadata.searchTv(query, year) else metadata.searchMovie(query, year)) ?: return null
        val best = results
            .map { it to TitleMatchScorer.score(query, year, it.title, it.originalTitle, it.year) }
            .maxByOrNull { it.second } ?: return null
        if (best.second < MIN_SCORE) return null
        val hit = best.first
        return CinemaArt(
            title = hit.title, year = hit.year, overview = hit.overview,
            posterPath = MetadataImages.poster(hit.posterPath, "w500")?.let { save(it, emptyMap()) },
            source = SOURCE_TMDB,
        )
    }

    private suspend fun douban(query: String, year: Int?): CinemaArt? {
        val body = runCatching {
            http.getText("$DOUBAN_SUGGEST?q=${enc(query)}", userAgent = BROWSER_UA, headers = DOUBAN_HEADERS)
        }.getOrNull() ?: return null
        val array = runCatching { JSONArray(body) }.getOrNull() ?: return null
        var best: Pair<JSONObject, Double>? = null
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val title = item.optString("title").trim()
            if (title.isEmpty()) continue
            val score = TitleMatchScorer.score(query, year, title, item.optString("sub_title").takeIf { it.isNotBlank() },
                item.optString("year").toIntOrNull())
            if (best == null || score > best.second) best = item to score
        }
        val hit = best?.takeIf { it.second >= MIN_SCORE }?.first ?: return null
        // `s_ratio_poster` is the thumbnail; the same picture is served larger under another name.
        val image = hit.optString("img").takeIf { it.isNotBlank() }
            ?.replace("/s_ratio_poster/", "/m_ratio_poster/")
        return CinemaArt(
            title = hit.optString("title").trim().takeIf { it.isNotEmpty() },
            year = hit.optString("year").toIntOrNull(),
            posterPath = image?.let { save(it, DOUBAN_HEADERS) },
            source = SOURCE_DOUBAN,
        )
    }

    private suspend fun tvmaze(query: String): CinemaArt? {
        val body = runCatching { http.getText("$TVMAZE_SEARCH?q=${enc(query)}", userAgent = BROWSER_UA) }.getOrNull() ?: return null
        val show = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val name = show.optString("name").trim().takeIf { it.isNotEmpty() } ?: return null
        val image = show.optJSONObject("image")?.let { it.optString("original").takeIf { s -> s.isNotBlank() } ?: it.optString("medium") }
        return CinemaArt(
            title = name,
            year = show.optString("premiered").take(4).toIntOrNull(),
            overview = show.optString("summary").replace(HTML_TAG, " ").trim().takeIf { it.isNotEmpty() },
            rating = show.optJSONObject("rating")?.optDouble("average")?.takeIf { it > 0 }?.let { String.format(java.util.Locale.US, "%.1f", it) },
            posterPath = image?.takeIf { it.isNotBlank() }?.let { save(it, emptyMap()) },
            source = SOURCE_TVMAZE,
        )
    }

    /**
     * Copies [url] into [posters] and returns its path; null when it cannot be read or is not a
     * picture worth keeping. The name is derived from the address, so asking twice costs one download.
     */
    suspend fun save(url: String, headers: Map<String, String>): String? = withContext(Dispatchers.IO) {
        val extension = url.substringAfterLast('.', "").takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) } ?: "jpg"
        val name = "${digest(url)}.$extension"
        val target = File(posters, name)
        if (target.isFile && target.length() > 0) return@withContext target.absolutePath
        runCatching {
            http.get(url, userAgent = BROWSER_UA, headers = headers) { input ->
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
     * sign-in) and returns its path. [name] only names the extension; the address is the key.
     */
    suspend fun saveBytes(name: String, bytes: ByteArray): String? = withContext(Dispatchers.IO) {
        val extension = name.substringAfterLast('.', "").takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) } ?: "jpg"
        val target = File(posters, "${digest(name)}.$extension")
        runCatching {
            posters.mkdirs()
            target.writeBytes(bytes)
        }
        target.takeIf { it.isFile && it.length() > 0 }?.absolutePath
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    private companion object {
        /** Below this the best hit is a guess, and a wrong poster is worse than none. */
        const val MIN_SCORE = 0.6
        const val MAX_POSTER_BYTES = 8L * 1024 * 1024

        const val SOURCE_TMDB = "tmdb"
        const val SOURCE_DOUBAN = "douban"
        const val SOURCE_TVMAZE = "tvmaze"

        const val DOUBAN_SUGGEST = "https://movie.douban.com/j/subject_suggest"
        const val TVMAZE_SEARCH = "https://api.tvmaze.com/singlesearch/shows"

        /** Douban answers a bare client with a 418, and its pictures want the same Referer. */
        val BROWSER_UA = "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
        val DOUBAN_HEADERS = mapOf("Referer" to "https://movie.douban.com/", "Accept" to "application/json")
        val HTML_TAG = Regex("<[^>]*>")
    }
}
