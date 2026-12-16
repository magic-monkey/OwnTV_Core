package tv.own.owntv.player

import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.own.owntv.core.network.StreamHeaders

/**
 * Language tags for the embedded subtitle streams of a Blu-ray (BDMV) rip, read from the disc's
 * own Clip Info (`BDMV/CLIPINF/` clip info files).
 *
 * Many disc rips keep their language tags only in the Blu-ray playlist / clip metadata and not in
 * the MPEG-TS program map, so mpv reports no `lang` for any of the file's numerous PGS tracks and
 * the HUD can only show "Subtitle 1…N". The clip info beside the playing `BDMV/STREAM/` streams lists
 * the PG subtitle streams in stream order with their ISO 639 language codes; those become the
 * fallback language of tracks whose container carries none.
 */
internal object BdmvTrackLanguages {

    /** ISO 639 codes in stream order; empty when [url] is not a BDMV stream or has no clip info. */
    data class StreamLanguages(val subtitles: List<String> = emptyList())

    private const val MAX_CLPI_BYTES = 4L * 1024 * 1024
    private val BDMV_STREAM = Regex("(?i)/BDMV/STREAM/([^/?#]+\\.(?:m2ts|mts))")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    /**
     * The languages of the disc clip [url] points at, or null when it is not a `BDMV/STREAM`
     * stream or its clip info cannot be read. [httpHeaders] is the player's serialized header
     * block (the server sign-in); it is only ever sent to the same origin as [url].
     */
    suspend fun load(url: String, httpHeaders: String?): StreamLanguages? {
        val clpi = clpiUrlFor(url) ?: return null
        val bytes = readClpi(clpi, httpHeaders) ?: return null
        val subtitles = parseClpi(bytes) ?: return null
        return StreamLanguages(subtitles)
    }

    /** The `BDMV/CLIPINF/<stem>.clpi` beside a `BDMV/STREAM/<stem>.m2ts` [url]; null for anything else. */
    internal fun clpiUrlFor(url: String): String? {
        val end = url.indexOfFirst { it == '?' || it == '#' }.let { if (it < 0) url.length else it }
        val path = url.substring(0, end)
        val match = BDMV_STREAM.find(path) ?: return null
        val stem = match.groupValues[1].substringBeforeLast('.')
        val prefix = path.substring(0, match.range.first)
        return "$prefix/BDMV/CLIPINF/$stem.clpi"
    }

    private suspend fun readClpi(url: String, httpHeaders: String?): ByteArray? =
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
            fetch(url, httpHeaders)
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val file = when {
                        url.startsWith("file://", ignoreCase = true) -> File(URI(url))
                        url.startsWith("/") -> File(url)
                        else -> return@runCatching null
                    }
                    if (!file.isFile || file.length() > MAX_CLPI_BYTES) null else file.readBytes()
                }.getOrNull()
            }
        }

    private suspend fun fetch(url: String, httpHeaders: String?): ByteArray? = withContext(Dispatchers.IO) {
        val headers = StreamHeaders.decode(httpHeaders)
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) ->
                if (!name.equals("User-Agent", ignoreCase = true)) header(name, value)
            }
        }.build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                if (body.contentLength() > MAX_CLPI_BYTES) return@use null
                val source = body.source()
                if (source.request(MAX_CLPI_BYTES + 1)) return@use null
                source.readByteArray()
            }
        }.getOrNull()
    }

    /**
     * PG subtitle language codes in stream order from a Clip Info file (`HDMV0300…`). The clip's
     * ProgramInfo section carries the STN table; each PG entry is a 2-byte PID followed by
     * `15 90` and the 3-byte ISO 639 language code. Returns null when no PG entry is found.
     */
    internal fun parseClpi(bytes: ByteArray): List<String>? {
        if (bytes.size < 0x20) return null
        if (bytes[0] != 'H'.code.toByte() || bytes[1] != 'D'.code.toByte() ||
            bytes[2] != 'M'.code.toByte() || bytes[3] != 'V'.code.toByte()) return null
        val start = readInt(bytes, 12)
        if (start < 0x1c || start + 4 > bytes.size) return null
        val length = readInt(bytes, start)
        if (length < 0) return null
        val end = minOf(bytes.size.toLong(), start.toLong() + 4L + length).toInt()
        if (end <= start + 4) return null
        val out = ArrayList<String>()
        var i = start + 4 + 2
        while (i + 5 <= end) {
            if (bytes[i] == 0x15.toByte() && bytes[i + 1] == 0x90.toByte() && i >= start + 6) {
                val pid = ((bytes[i - 2].toInt() and 0xff) shl 8) or (bytes[i - 1].toInt() and 0xff)
                if (pid in 0x1000..0x1fff &&
                    isLowerAscii(bytes[i + 2]) && isLowerAscii(bytes[i + 3]) && isLowerAscii(bytes[i + 4])
                ) {
                    out += String(bytes, i + 2, 3, Charsets.US_ASCII)
                    i += 5
                    continue
                }
            }
            i++
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)

    private fun isLowerAscii(byte: Byte): Boolean = byte in 'a'.code.toByte()..'z'.code.toByte()
}
