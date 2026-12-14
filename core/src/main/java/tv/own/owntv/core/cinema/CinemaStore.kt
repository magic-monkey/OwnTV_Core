package tv.own.owntv.core.cinema

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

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
                    )
                }
            }
        }
        return map.also { loaded = it }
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
    }
}
