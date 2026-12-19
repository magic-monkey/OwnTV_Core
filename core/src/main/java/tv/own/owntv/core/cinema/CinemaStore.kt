package tv.own.owntv.core.cinema

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.metadata.MetadataCast

/**
 * The scraped artwork, kept between launches so the wall is there the moment the app opens and a
 * second scan costs nothing.
 *
 * A file rather than preferences: a share can hold thousands of cards, and one JSON blob rewritten
 * on every new poster would otherwise be copied in and out of memory each time. Written to a
 * temporary file and renamed, so a kill mid-write leaves the previous cache rather than a truncated one.
 */
class CinemaStore(private val file: File) {

    private val lock = Mutex()
    private var loaded: MutableMap<String, CinemaArt>? = null
    // The wall itself, so opening 影视 draws last time's posters at once instead of an empty page
    // while the servers are walked again for new films and episodes. Kept beside the artwork, in
    // its own file, because the artwork file is rewritten whenever one poster is fetched.
    private val cardsFile = File(file.parentFile, "cinema_cards.json")
    private val cardsLock = Mutex()
    private var loadedCards: List<CinemaCard>? = null

    /** The wall as it was last scanned; empty the first time, never null. */
    suspend fun cards(): List<CinemaCard> = withContext(Dispatchers.IO) {
        cardsLock.withLock {
            loadedCards?.let { return@withLock it }
            val list = runCatching {
                val arr = JSONArray(cardsFile.readText())
                (0 until arr.length()).mapNotNull { idx -> arr.optJSONObject(idx)?.let(::parseCard) }
            }.getOrDefault(emptyList())
            list.also { loadedCards = it }
        }
    }

    suspend fun putCards(cards: List<CinemaCard>) = withContext(Dispatchers.IO) {
        cardsLock.withLock {
            loadedCards = cards
            persistCards(cards)
        }
    }

    private fun parseCard(o: JSONObject): CinemaCard? {
        val id = o.optString("i").takeIf { it.isNotBlank() } ?: return null
        val serverId = o.optString("s").takeIf { it.isNotBlank() } ?: return null
        val folder = o.optJSONArray("f")?.let(::strings).orEmpty()
        val filesArr = o.optJSONArray("fs") ?: return null
        val files = (0 until filesArr.length()).mapNotNull { idx ->
            val f = filesArr.optJSONObject(idx) ?: return@mapNotNull null
            val name = f.optString("n").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CinemaFile(
                name = name,
                folder = f.optJSONArray("f")?.let(::strings) ?: folder,
                sizeBytes = f.optLong("b", -1L).takeIf { it >= 0L },
                modifiedAt = f.optLong("m", 0L).takeIf { it > 0L },
            )
        }
        if (files.isEmpty()) return null
        return CinemaCard(
            id = id,
            serverId = serverId,
            serverTitle = o.optString("st"),
            kind = if (o.optString("k") == KIND_SERIES) CinemaKind.SERIES else CinemaKind.MOVIE,
            title = o.optString("t"),
            year = o.optInt("y", 0).takeIf { it > 0 },
            folder = folder,
            files = files,
            sidecar = o.optString("p").takeIf { it.isNotBlank() },
        )
    }

    private fun strings(arr: JSONArray): List<String> =
        (0 until arr.length()).mapNotNull { idx -> arr.optString(idx).takeIf { it.isNotBlank() } }

    private fun persistCards(cards: List<CinemaCard>) {
        val arr = JSONArray()
        cards.forEach { card ->
            arr.put(JSONObject().apply {
                put("i", card.id)
                put("s", card.serverId)
                put("st", card.serverTitle)
                put("k", if (card.kind == CinemaKind.SERIES) KIND_SERIES else KIND_MOVIE)
                put("t", card.title)
                card.year?.let { put("y", it) }
                put("f", JSONArray(card.folder))
                card.sidecar?.let { put("p", it) }
                put("fs", JSONArray().apply {
                    card.files.forEach { file ->
                        put(JSONObject().apply {
                            put("n", file.name)
                            put("f", JSONArray(file.folder))
                            file.sizeBytes?.let { put("b", it) }
                            file.modifiedAt?.let { put("m", it) }
                        })
                    }
                })
            })
        }
        runCatching {
            cardsFile.parentFile?.mkdirs()
            val partial = File(cardsFile.parentFile, "${cardsFile.name}.part")
            partial.writeText(arr.toString())
            if (!partial.renameTo(cardsFile)) {
                partial.copyTo(cardsFile, overwrite = true)
                partial.delete()
            }
        }
    }

    /**
     * Everything saved so far, read once per process.
     *
     * A snapshot, never the live cache: the wall keeps what it is handed and compares it whenever
     * its state changes, so a later [put] writing into that same map crashed the app with a
     * `ConcurrentModificationException` while a scan was still filling the wall in.
     */
    suspend fun all(): Map<String, CinemaArt> = withContext(Dispatchers.IO) {
        lock.withLock { cache().toMap() }
    }

    suspend fun put(id: String, art: CinemaArt) = withContext(Dispatchers.IO) {
        lock.withLock {
            val map = cache()
            map[id] = art
            persist(map)
        }
    }

    /** Forgets one card, so the next scrape asks again. */
    suspend fun forget(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val map = cache()
            if (map.remove(id) != null) persist(map)
        }
    }

    private fun cache(): MutableMap<String, CinemaArt> {
        loaded?.let { return it }
        val map = mutableMapOf<String, CinemaArt>()
        runCatching {
            val root = JSONObject(file.readText())
            // A file written by an older layout is dropped, not read: its sidecar posters were keyed
            // by file name, so a whole wall of cards points at one picture and no single entry can
            // be recognised as wrong. Starting empty asks every card again, once.
            if (root.optInt(SCHEMA_KEY, 0) == SCHEMA) {
                val keys = root.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    val entry = root.optJSONObject(id) ?: continue
                    map[id] = CinemaArt(
                        title = entry.optString("t").takeIf { it.isNotBlank() },
                        year = entry.optInt("y", 0).takeIf { it > 0 },
                        overview = entry.optString("o").takeIf { it.isNotBlank() },
                        rating = entry.optString("r").takeIf { it.isNotBlank() },
                        posterPath = entry.optString("p").takeIf { it.isNotBlank() },
                        source = entry.optString("s").takeIf { it.isNotBlank() },
                        attemptedAt = entry.optLong("a"),
                        customTitle = entry.optString("n").takeIf { it.isNotBlank() },
                        tmdbId = entry.optInt("i", 0).takeIf { it > 0 },
                        manualMatch = entry.optInt("mm", 0) != 0,
                        backdropPath = entry.optString("b").takeIf { it.isNotBlank() },
                        posterLargePath = entry.optString("lp").takeIf { it.isNotBlank() },
                        genres = entry.optJSONArray("g")?.let { arr ->
                            (0 until arr.length()).mapNotNull { idx -> arr.optString(idx).takeIf { s -> s.isNotBlank() } }
                        }.orEmpty(),
                        runtimeMinutes = entry.optInt("rt", 0).takeIf { it > 0 },
                        cast = MetadataCast.parse(entry.optJSONArray("c")?.toString()),
                        detailsAt = entry.optLong("d"),
                        detailsAttemptedAt = entry.optLong("da"),
                        detailsVersion = entry.optInt("dv", 0),
                        collectionId = entry.optInt("cid", 0).takeIf { it > 0 },
                        collectionName = entry.optString("cn").takeIf { it.isNotBlank() && it != "null" },
                        collectionOverview = entry.optString("co").takeIf { it.isNotBlank() && it != "null" },
                        collectionPosterPath = entry.optString("cpp").takeIf { it.isNotBlank() && it != "null" },
                        collectionBackdropPath = entry.optString("cbp").takeIf { it.isNotBlank() && it != "null" },
                        seasons = parseSeasons(entry.optJSONArray("ss")),
                    )
                }
            }
        }
        return map.also { loaded = it }
    }

    private fun parseSeasons(arr: JSONArray?): List<CinemaSeasonArt> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { idx ->
            val o = arr.optJSONObject(idx) ?: return@mapNotNull null
            val number = o.optInt("n", -1)
            if (number < 0) return@mapNotNull null
            CinemaSeasonArt(
                seasonNumber = number,
                name = o.optString("nm").takeIf { it.isNotBlank() && it != "null" },
                posterPath = o.optString("p").takeIf { it.isNotBlank() && it != "null" },
                episodeCount = o.optInt("e", 0).takeIf { it > 0 },
                year = o.optInt("y", 0).takeIf { it > 0 },
            )
        }
    }

    private fun persist(map: Map<String, CinemaArt>) {
        val root = JSONObject()
        root.put(SCHEMA_KEY, SCHEMA)
        map.forEach { (id, art) ->
            root.put(id, JSONObject().apply {
                art.title?.let { put("t", it) }
                art.year?.let { put("y", it) }
                art.overview?.let { put("o", it) }
                art.rating?.let { put("r", it) }
                art.posterPath?.let { put("p", it) }
                art.source?.let { put("s", it) }
                art.customTitle?.let { put("n", it) }
                art.tmdbId?.let { put("i", it) }
                if (art.manualMatch) put("mm", 1)
                art.backdropPath?.let { put("b", it) }
                art.posterLargePath?.let { put("lp", it) }
                if (art.genres.isNotEmpty()) put("g", JSONArray(art.genres))
                art.runtimeMinutes?.let { put("rt", it) }
                if (art.cast.isNotEmpty()) put("c", JSONArray(MetadataCast.serialize(art.cast)))
                if (art.detailsAt > 0L) put("d", art.detailsAt)
                if (art.detailsAttemptedAt > 0L) put("da", art.detailsAttemptedAt)
                if (art.detailsVersion > 0) put("dv", art.detailsVersion)
                art.collectionId?.let { put("cid", it) }
                art.collectionName?.let { put("cn", it) }
                art.collectionOverview?.let { put("co", it) }
                art.collectionPosterPath?.let { put("cpp", it) }
                art.collectionBackdropPath?.let { put("cbp", it) }
                if (art.seasons.isNotEmpty()) put("ss", JSONArray().apply {
                    art.seasons.forEach { season ->
                        put(JSONObject().apply {
                            put("n", season.seasonNumber)
                            season.name?.let { put("nm", it) }
                            season.posterPath?.let { put("p", it) }
                            season.episodeCount?.let { put("e", it) }
                            season.year?.let { put("y", it) }
                        })
                    }
                })
                put("a", art.attemptedAt)
            })
        }
        runCatching {
            file.parentFile?.mkdirs()
            val partial = File(file.parentFile, "${file.name}.part")
            partial.writeText(root.toString())
            if (!partial.renameTo(file)) {
                partial.copyTo(file, overwrite = true)
                partial.delete()
            }
        }
    }

    private companion object {
        private const val SCHEMA_KEY = "schema"

        /** Bumped whenever a saved entry can no longer be trusted; older files are dropped whole. */
        private const val SCHEMA = 2

        /** [CinemaKind] as the wall cache writes it. */
        private const val KIND_SERIES = "series"
        private const val KIND_MOVIE = "movie"
    }
}
