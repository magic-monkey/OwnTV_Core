package tv.own.owntv.player

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock

/**
 * Live download speed for the whole app process, in bits per second.
 *
 * **Why the process and not the player.** Neither engine reports its own throughput in a form the
 * HUD can read: ExoPlayer has [ThroughputTracker], but mpv downloads through its own FFmpeg
 * stack and exposes no byte counter at all. The kernel's per-UID counter covers both, because both
 * run inside this process — and during playback the stream is the only thing this app is
 * downloading, so the number is the stream's.
 *
 * **What it is not.** It is the app's receive rate, not a speed test: a paused stream reads 0, a
 * buffering one spikes, and a film whose buffer is already full reads 0 while it plays happily.
 * It answers "is data arriving, and how fast", which is the question a stalled picture raises.
 *
 * One reader at a time — a second reader would take the bytes the first was counting. Reads and
 * resets on every call, so call it on a fixed beat and use the delta.
 */
object NetworkThroughput {

    private var lastBytes = -1L
    private var lastAtMs = 0L

    /** Bits per second since the previous call; 0 on the first call, or when the device reports nothing. */
    @Synchronized
    fun bitsPerSecond(): Long {
        val now = SystemClock.elapsedRealtime()
        val bytes = TrafficStats.getUidRxBytes(Process.myUid())
        // UNSUPPORTED (-1) on devices without the counter; never let that read as a real speed.
        if (bytes < 0) return 0L
        val previousBytes = lastBytes
        val previousAt = lastAtMs
        lastBytes = bytes
        lastAtMs = now
        if (previousBytes < 0 || previousAt <= 0L) return 0L
        val elapsedMs = now - previousAt
        if (elapsedMs <= 0L) return 0L
        return ((bytes - previousBytes).coerceAtLeast(0L)) * 8_000L / elapsedMs
    }

    /** Start a fresh measurement, so the first reading after it is a real rate rather than a stale delta. */
    @Synchronized
    fun reset() {
        lastBytes = -1L
        lastAtMs = 0L
    }
}
