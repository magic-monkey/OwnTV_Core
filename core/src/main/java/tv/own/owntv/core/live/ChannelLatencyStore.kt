package tv.own.owntv.core.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.network.StreamHeaders

/**
 * What the channel list knows about each channel's latency, and the rules for finding out.
 *
 * **Only what is asked for.** Rows request themselves when they are composed, which in a lazy list
 * means the handful on screen and the handful being scrolled towards — never all 1,200 channels of a
 * playlist. Everything else is unknown until it is looked at.
 *
 * **Never behind the picture's back.** A probe opens a connection to the provider, and on a
 * one-connection account that is precisely the thing that cuts the channel off (see
 * [ConnectionProbe], which is careful about this for the same reason). So a channel whose playlist
 * has no spare connection is simply not probed: it stays unknown rather than costing the user the
 * programme they are watching, and it is asked again next time the row is composed. The answer is
 * cached for [TTL_MS], so scrolling back and forth does not re-open anything.
 *
 * Not persisted: a latency measured an hour ago describes an hour ago.
 */
class ChannelLatencyStore(
    private val probe: ChannelLatencyProbe,
    private val sources: SourceDao,
    private val streams: OpenStreamRegistry,
    private val scope: CoroutineScope,
) {

    private val _results = MutableStateFlow<Map<Long, ChannelLatency>>(emptyMap())

    /** Channel id → what is known. Absent = never asked, or asked and left alone. */
    val results: StateFlow<Map<Long, ChannelLatency>> = _results.asStateFlow()

    private val measuredAt = HashMap<Long, Long>()
    private val inFlight = HashSet<Long>()

    /** Three at a time while nothing is playing, one at a time while this playlist is streaming. */
    private val gate = Semaphore(MAX_CONCURRENT)
    private val quietGate = Semaphore(1)

    /** Ask for [channel]'s latency unless it is already known, fresh, in flight, or unsafe to probe. */
    fun request(channel: ChannelEntity) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (channel.id in inFlight) return
            val at = measuredAt[channel.id]
            if (at != null && now - at < TTL_MS) return
            inFlight += channel.id
        }
        _results.value = _results.value + (channel.id to ChannelLatency.Pending)
        scope.launch {
            try {
                // While this playlist is streaming, one probe at a time: a provider that allows a
                // handful of connections and is already serving the preview pane has no room for three
                // more, and the picture is worth more than the number beside a row.
                val streaming = streams.openOn(channel.sourceId).total > 0
                val answer = if (streaming) quietGate.withPermit { measure(channel) }
                else gate.withPermit { measure(channel) }
                if (answer != null) {
                    _results.value = _results.value + (channel.id to answer)
                    synchronized(this) { measuredAt[channel.id] = System.currentTimeMillis() }
                } else {
                    // Not measured: drop the pending marker rather than claim the channel is dead.
                    _results.value = _results.value - channel.id
                }
            } finally {
                synchronized(this) { inFlight -= channel.id }
            }
        }
    }

    /** Forget everything, so the next request measures again (a manual refresh, a network change). */
    fun invalidate() {
        synchronized(this) { measuredAt.clear() }
        _results.value = emptyMap()
    }

    /** Null = deliberately not measured (no spare connection on this playlist). */
    private suspend fun measure(channel: ChannelEntity): ChannelLatency? {
        val source = runCatching { sources.getById(channel.sourceId) }.getOrNull()
        // A playlist that says how many streams it allows, and has none spare, is left alone.
        val max = source?.takeIf { !it.ignoreConnectionLimit }?.maxConnections ?: 0
        if (max > 0 && streams.openOn(channel.sourceId).total >= max) return null
        val ms = probe.measure(
            url = channel.streamUrl,
            headers = StreamHeaders.decode(channel.httpHeaders),
            userAgent = source?.userAgent,
        )
        return ms?.let(ChannelLatency::Measured) ?: ChannelLatency.Unreachable
    }

    private companion object {
        const val MAX_CONCURRENT = 3
        const val TTL_MS = 5 * 60_000L
    }
}
