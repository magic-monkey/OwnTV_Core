package tv.own.owntv.core.live

import android.os.SystemClock
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.own.owntv.core.network.HttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** What one probe of a channel's stream URL learned. */
sealed interface ChannelLatency {

    /** Asked, answer not in yet. */
    data object Pending : ChannelLatency

    /** Milliseconds from the request leaving to the first byte of the body. */
    data class Measured(val ms: Long) : ChannelLatency

    /** The provider refused, timed out, or sent nothing at all. */
    data object Unreachable : ChannelLatency
}

/**
 * How long a channel's stream takes to answer, measured by opening it and reading one byte.
 *
 * **What is measured.** The clock starts when the request leaves and stops at the first byte of the
 * response body — so it carries DNS, TCP, TLS, any redirect the provider answers with, and the
 * provider's own thinking time. That is the number a viewer feels as "this channel is slow to
 * start", which is why a plain ICMP ping to the host would say nothing useful here: the host is
 * usually a local relay or a CDN edge that answers instantly and then has to go and fetch.
 *
 * **What it costs.** One byte. The response is closed the moment that byte arrives, so a direct
 * MPEG-TS stream is not pulled down even a single segment's worth — a probe must never cost the
 * provider what watching costs it. The client is derived from the app-wide one, so it keeps the
 * proxy, custom DNS and trust anchors; only the timeouts are shortened, because a list of channels
 * cannot wait fifteen seconds per dead entry to learn that it is dead.
 */
class ChannelLatencyProbe(base: OkHttpClient) {

    private val client: OkHttpClient = base.newBuilder()
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** Milliseconds to the first byte, or null when the stream could not be reached at all. */
    suspend fun measure(url: String, headers: Map<String, String>, userAgent: String?): Long? {
        val request = runCatching {
            Request.Builder()
                .url(url)
                .header(USER_AGENT, userAgent?.takeIf { it.isNotBlank() } ?: HttpClient.DEFAULT_USER_AGENT)
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()
        }.getOrNull() ?: return null

        val startedAt = SystemClock.elapsedRealtime()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val ms = response.use { r ->
                        if (!r.isSuccessful) null else runCatching {
                            val input = r.body?.byteStream() ?: return@runCatching null
                            // One byte is the measurement; the stream is closed straight after.
                            if (input.read(ByteArray(1)) <= 0) null
                            else SystemClock.elapsedRealtime() - startedAt
                        }.getOrNull()
                    }
                    if (continuation.isActive) continuation.resume(ms)
                }
            })
        }
    }

    private companion object {
        const val USER_AGENT = "User-Agent"
        const val TIMEOUT_SECONDS = 4L
        const val CALL_TIMEOUT_SECONDS = 6L
    }
}
