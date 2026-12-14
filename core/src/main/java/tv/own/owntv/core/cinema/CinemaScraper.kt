package tv.own.owntv.core.cinema

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.own.owntv.core.metadata.MetadataImages
import tv.own.owntv.core.metadata.MetadataProvider
import tv.own.owntv.core.metadata.TitleMatchScorer
import tv.own.owntv.core.network.HttpClient

/**
 * Finds a poster and a few facts for a card from TMDB, through the app's own [MetadataProvider].
 *
 * TMDB is the only source asked. It has the best data, it answers in Chinese when the app's metadata
 * language is Chinese — which is what a Chinese library is named in — and its pictures come from a
 * CDN that needs no `Referer`. It answers when the user has put their own TMDB key in Settings; a
 * build without one falls back to the shared Worker, which answers 403 to a fork it does not know —
 * that reads here as "no answer", exactly like being offline, so the wall simply shows no scraped
 * poster rather than a wrong one.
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
        val query = card.title.trim()
        if (query.isEmpty()) return null
        return tmdb(query, card.year, card.kind == CinemaKind.SERIES)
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
            posterPath = MetadataImages.poster(hit.posterPath, "w500")?.let { save(it) },
            source = SOURCE_TMDB,
        )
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

    private companion object {
        /** Below this the best hit is a guess, and a wrong poster is worse than none. */
        const val MIN_SCORE = 0.6
        const val MAX_POSTER_BYTES = 8L * 1024 * 1024

        const val SOURCE_TMDB = "tmdb"

        val BROWSER_UA = "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
