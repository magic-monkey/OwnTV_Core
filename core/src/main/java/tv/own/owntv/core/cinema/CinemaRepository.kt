package tv.own.owntv.core.cinema

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfile
import tv.own.owntv.core.download.DownloadServerProfileStore
import tv.own.owntv.core.metadata.MetadataSearchResult

/**
 * The 影视 library: what the saved WebDAV servers hold, and the artwork found for it.
 *
 * Scanning and scraping are separate on purpose. A scan is cheap and can be repeated whenever the
 * user asks, or by the periodic server check; scraping talks to the network once per card and is
 * cached by [CinemaStore], so the wall fills in over the first minutes and is instant from then on.
 *
 * Metadata comes in two steps: the wall scan matches a title and saves its poster (rating included
 * from the search hit), then a background queue fetches the full details — original artwork, genres,
 * runtime, cast — for every card that still needs them. The queue is idempotent and persisted: every
 * card carries its [CinemaArt.detailsAt] / [CinemaArt.detailsVersion], so a kill or a later scan
 * simply picks up where it stopped, and a new film found on the server joins the queue on its own.
 * Both run off the caller's thread and publish into [state], which is the only thing the screen reads.
 */
class CinemaRepository(
    private val library: CinemaLibrary,
    private val scraper: CinemaScraper,
    private val store: CinemaStore,
    private val server: DownloadServer,
    private val profiles: DownloadServerProfileStore,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(CinemaState())
    val state = _state.asStateFlow()

    /** The saved servers, so the screen can offer to add one when there is none. */
    val servers = profiles.profiles

    private var scanning: Job? = null
    /** The saved wall is on screen only once the store has been read; scans wait for it. */
    private val cacheReady = CompletableDeferred<Unit>()
    private val detailsInFlight = ConcurrentHashMap.newKeySet<String>()
    /** Detail fetches requested while one for the same card is running: id → whether a full ask was pending. */
    private val detailsPending = ConcurrentHashMap<String, Boolean>()

    /** One background metadata job: [full] re-scrapes from the search first, [urgent] bypasses the retry window. */
    private data class MetadataTask(val full: Boolean, val urgent: Boolean)

    private val metadataLock = Any()
    private val metadataQueue = LinkedHashMap<String, MetadataTask>()
    private val metadataWake = Channel<Unit>(Channel.CONFLATED)

    init {
        launchMetadataWorker()
        scope.launch {
            // Last time's wall and artwork are the first thing the screen sees: the scan that
            // follows is a background check for what changed, not what the page waits for.
            val art = store.all()
            val cards = store.cards()
            _state.update { it.copy(cards = cards, art = art, loaded = true) }
            cacheReady.complete(Unit)
            // Cards saved before details were fetched in the background (or whose details failed)
            // catch up now, without the user opening each title page.
            enqueueMissingMetadata()
            enqueueUnscraped()
        }
        scope.launch {
            // The server is also checked on its own while the app runs: a film added to the share
            // shows up without anyone opening 影视 first. Screen entry asks immediately as well.
            while (true) {
                delay(SERVER_REFRESH_INTERVAL_MS)
                refresh()
            }
        }
    }

    /**
     * What the store already knows, read where a decision needs it rather than where it is drawn.
     *
     * [state] carries the same map, but only from whenever the launch above got to run. A scan that
     * beat it to the CPU saw an empty "known" and asked about every card again — and a scrape is not
     * always answered: one TMDB hiccup then wrote a whole wall of empty records over a good cache.
     */
    private suspend fun knownArt(): Map<String, CinemaArt> {
        val saved = store.all()
        val published = _state.value.art
        return if (published.isEmpty()) saved else saved + published
    }

    /**
     * Reads every saved server again. A scan already running is kept, not restarted, unless [force]
     * asks for a fresh one — an entry into 影视 must not cancel a scan that is still filling posters.
     *
     * [force] leaves out the retry window and asks about every card that has no poster. Scans the
     * app starts by itself leave it false — a cache asked again on every visit is exactly what the
     * window exists to prevent.
     */
    fun refresh(force: Boolean = false) {
        if (!force && scanning?.isActive == true) return
        scanning?.cancel()
        scanning = scope.launch {
            // A scan started from the first composition must not overtake the cache read: the wall
            // that was already there is what stays on screen until the fresh answer arrives.
            cacheReady.await()
            scan(force)
        }
    }

    /**
     * Refreshes metadata for the whole wall — the screen's refresh button. No server scan: cards,
     * folders and files stay as they are. Every card is matched again and its full details are
     * fetched in the background, one at a time, preserving what is already on screen until the new
     * answer replaces it. New films found by the automatic server check join the same queue.
     */
    fun refreshMetadata() {
        val cards = _state.value.cards
        for (card in cards) requestMetadata(card.id, full = true, urgent = true)
    }

    /**
     * Throws away what is known about [id] and asks the sources again.
     *
     * What the user typed as a name is not part of the answer, so it is carried across: a refresh is
     * meant to fix a wrong match, not to undo the rename that fixed it once already.
     */
    fun rescrape(id: String) {
        scope.launch {
            val card = _state.value.cards.firstOrNull { it.id == id } ?: return@launch
            val before = knownArt()[id]
            store.forget(id)
            _state.update { it.copy(art = it.art - id, pending = it.pending + 1, matches = it.matches - id) }
            scrapeOne(card, before)
            _state.update { it.copy(pending = (it.pending - 1).coerceAtLeast(0)) }
            // The detail page the refresh came from should show the refreshed facts, not wait for
            // a later visit; a card with no match is left alone.
            fetchDetails(id, force = true, urgent = true)
        }
    }

    /**
     * Searches TMDB for every plausible match of [id] — its wall title, the raw folder and file
     * names, a bilingual name split into its scripts, with and without the year — and puts the list
     * in [CinemaState.matches] for the title page's "match another title" popup.
     */
    fun searchMatches(id: String) {
        val card = _state.value.cards.firstOrNull { it.id == id } ?: return
        if (_state.value.matches[id]?.loading == true) return
        _state.update { it.copy(matches = it.matches + (id to CinemaMatches(loading = true))) }
        scope.launch {
            val hits = scraper.candidates(card)
            _state.update { current ->
                // The popup was closed while the searches ran: do not keep its answer alive.
                if (current.matches[id] == null) current
                else current.copy(
                    matches = current.matches + (id to CinemaMatches(items = hits.orEmpty(), failed = hits == null)),
                )
            }
        }
    }

    /** Applies the TMDB record the user picked in the match list: title now, poster and details right after. */
    fun pickMatch(id: String, hit: MetadataSearchResult) {
        scope.launch {
            val before = knownArt()[id]
            val now = System.currentTimeMillis()
            val art = scraper.fromMatch(hit).copy(
                attemptedAt = now,
                customTitle = before?.customTitle,
            )
            publish(id, art)
            _state.update { it.copy(matches = it.matches - id) }
            loadDetails(id)
            val poster = scraper.posterFor(hit)
            if (poster != null) {
                val current = knownArt()[id]
                // Only attach the poster to the record that was picked: a later pick or refresh
                // owns the card by now and must not be painted with this title's poster.
                if (current != null && current.tmdbId == hit.tmdbId && current.attemptedAt == now) {
                    publish(id, current.copy(posterPath = poster))
                }
            }
        }
    }

    /** Drops one card's match list (the popup was closed). */
    fun clearMatches(id: String) {
        _state.update { it.copy(matches = it.matches - id) }
    }

    /**
     * Sets the name the wall shows for [id]; a blank or null [title] goes back to the source's own.
     *
     * Nothing is fetched: this is a label, kept beside the scraped one so a later scrape cannot
     * overwrite it. A card that has no artwork yet gets a record all the same — the scan then asks
     * about it like any other, because a name alone is not a poster.
     */
    fun rename(id: String, title: String?) {
        val typed = title?.trim()?.takeIf { it.isNotEmpty() }
        scope.launch {
            val before = knownArt()[id] ?: CinemaArt()
            publish(id, before.copy(customTitle = typed))
        }
    }

    private suspend fun scan(force: Boolean = false) {
        _state.update { it.copy(scanning = true, failure = null) }
        val saved = profiles.profiles.value
        if (saved.isEmpty()) {
            _state.update { it.copy(scanning = false, cards = emptyList(), pending = 0) }
            return
        }
        val cards = mutableListOf<CinemaCard>()
        var failure: String? = null
        for (profile in saved) {
            try {
                cards += library.scan(profile)
            } catch (e: Exception) {
                // One unreachable server must not hide the others; its name goes into the message.
                failure = "${profile.title}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        val known = knownArt()
        // Keep the wall that was already on screen unless this scan actually found cards: a share
        // that is off, or an answer that came back empty while the cache has a library, must not
        // blank the wall and wait for the next scan to put it back. The new list replaces it in one
        // update once the scan has really answered.
        val cached = _state.value.cards
        val shown = if (cards.isEmpty()) cached else cards
        _state.update { it.copy(scanning = false, cards = shown, failure = failure) }
        if (cards.isNotEmpty() || cached.isEmpty()) store.putCards(cards)
        val now = System.currentTimeMillis()
        val todo = shown.filter { card ->
            val art = known[card.id]
            art == null || (!art.hasPoster && (force || now - art.attemptedAt > RETRY_AFTER_MS))
        }
        if (todo.isEmpty()) {
            _state.update { it.copy(pending = 0) }
        } else {
            _state.update { it.copy(pending = todo.size) }
            val gate = Semaphore(MAX_PARALLEL_SCRAPES)
            todo.map { card ->
                scope.async {
                    gate.withPermit { scrapeOne(card) }
                    _state.update { it.copy(pending = (it.pending - 1).coerceAtLeast(0)) }
                }
            }.awaitAll()
        }
        // After the wall is matched, fill in every card whose details are missing, old, or incomplete —
        // including films that just appeared on the server.
        enqueueMissingMetadata()
        enqueueUnscraped()
    }

    /**
     * Asks the sources about one card and records the answer. [previous] is the record as it stood
     * before, for a caller that has just forgotten it ([rescrape]): a sidecar picture and the user's
     * own name are facts the sources were never asked for, so they come across either way.
     *
     * A sidecar picture no longer ends the lookup: it wins as the poster, but TMDB is still asked for
     * the title, rating and details, which a sidecar-only record used to miss for ever.
     */
    private suspend fun scrapeOne(card: CinemaCard, previous: CinemaArt? = null) {
        val now = System.currentTimeMillis()
        // What is already known, so a source that has nothing to say this time cannot take a poster
        // away: the answer replaces the record, and "no answer" used to replace it with an empty one.
        val before = previous ?: knownArt()[card.id]
        val sidecarPath = sidecar(card, profiles.byId(card.serverId))
        val scraped = scraper.scrape(card)
        if (scraped != null) {
            // Same TMDB record as before: keep its backdrop and facts on screen until the details
            // fetch replaces them, so a refresh never blanks a title page while it works.
            val carried = before?.takeIf { it.tmdbId == scraped.tmdbId }
            publish(
                card.id,
                scraped.copy(
                    attemptedAt = now,
                    customTitle = before?.customTitle,
                    posterPath = sidecarPath ?: scraped.posterPath ?: before?.posterPath,
                    source = if (sidecarPath != null) SOURCE_SIDECAR else scraped.source,
                    rating = carried?.rating ?: scraped.rating,
                    backdropPath = carried?.backdropPath,
                    posterLargePath = carried?.posterLargePath,
                    genres = carried?.genres.orEmpty(),
                    runtimeMinutes = carried?.runtimeMinutes,
                    cast = carried?.cast.orEmpty(),
                    detailsAt = carried?.detailsAt ?: 0L,
                    detailsAttemptedAt = carried?.detailsAttemptedAt ?: 0L,
                    detailsVersion = carried?.detailsVersion ?: 0,
                    collectionId = carried?.collectionId,
                    collectionName = carried?.collectionName,
                    collectionOverview = carried?.collectionOverview,
                    collectionPosterPath = carried?.collectionPosterPath,
                    collectionBackdropPath = carried?.collectionBackdropPath,
                    seasons = carried?.seasons.orEmpty(),
                ),
            )
            return
        }
        if (sidecarPath != null) {
            publish(
                card.id,
                (before ?: CinemaArt()).copy(posterPath = sidecarPath, source = SOURCE_SIDECAR, attemptedAt = now),
            )
            return
        }
        // A miss is recorded too, so an unmatchable file is not asked about on every single scan.
        publish(card.id, (before ?: CinemaArt()).copy(attemptedAt = now))
    }

    /**
     * Fetches full TMDB details for [id] when the title page opens. Missing details are also filled
     * by the background queue, so opening a page usually finds them already there; this immediate
     * path keeps the page quick when it does not, and retries a failed fetch right away.
     */
    fun loadDetails(id: String) {
        scope.launch { fetchDetails(id, force = false, urgent = true) }
    }

    /** Requests one card's metadata from the background worker. */
    private fun requestMetadata(id: String, full: Boolean = false, urgent: Boolean = false) {
        synchronized(metadataLock) {
            val previous = metadataQueue[id]
            metadataQueue[id] = if (previous == null) MetadataTask(full, urgent)
            else MetadataTask(previous.full || full, previous.urgent || urgent)
        }
        metadataWake.trySend(Unit)
    }

    /** Cards with no record at all (a scan was interrupted before matching them) join the queue. */
    private fun enqueueUnscraped() {
        val snapshot = _state.value
        val art = snapshot.art
        for (card in snapshot.cards) {
            if (art[card.id] == null) requestMetadata(card.id, full = true, urgent = false)
        }
    }

    /** Every card whose details are absent, incomplete, stale, or from an older record layout. */
    private fun enqueueMissingMetadata() {
        val snapshot = _state.value
        val art = snapshot.art
        val now = System.currentTimeMillis()
        for (card in snapshot.cards) {
            val a = art[card.id] ?: continue
            if (needsDetails(a, now, force = false, urgent = false)) requestMetadata(card.id)
        }
    }

    /**
     * One worker drains the metadata queue, one card at a time with a short gap between them, so a
     * large library never fires hundreds of requests at once. Every answer is persisted as it lands;
     * the queue itself is derived from the store, so nothing needs saving when the app is killed.
     */
    private fun launchMetadataWorker() {
        scope.launch {
            for (ignored in metadataWake) {
                while (true) {
                    val next = synchronized(metadataLock) {
                        val iterator = metadataQueue.entries.iterator()
                        if (!iterator.hasNext()) return@synchronized null
                        val entry = iterator.next()
                        iterator.remove()
                        entry.key to entry.value
                    } ?: break
                    val (id, task) = next
                    try {
                        processMetadata(id, task)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // One card's failure must not stop the queue; the next trigger retries it.
                    }
                    delay(METADATA_GAP_MS)
                }
            }
        }
    }

    private suspend fun processMetadata(id: String, task: MetadataTask) {
        val card = _state.value.cards.firstOrNull { it.id == id } ?: return
        if (task.full) {
            scrapeOne(card)
            val art = knownArt()[id] ?: return
            if (art.tmdbId == null && art.title == null) return
            fetchDetails(id, force = true, urgent = true)
            return
        }
        var art = knownArt()[id] ?: return
        if (art.tmdbId == null) {
            // A record from an older build (or a sidecar-only one) with no saved TMDB id: match it
            // again with the current scorer before asking for details.
            scrapeOne(card)
            art = knownArt()[id] ?: return
        }
        fetchDetails(id, force = false, urgent = task.urgent)
    }

    /**
     * Whether [art] needs its TMDB details (re)fetched. Old records, failed attempts waiting out the
     * retry window, and records whose details are older than [DETAILS_STALE_MS] are handled here;
     * [force] comes from a user asking now, [urgent] from a title page being opened.
     */
    private fun needsDetails(art: CinemaArt, now: Long, force: Boolean, urgent: Boolean): Boolean {
        if (force) return true
        val incomplete = art.detailsVersion < CinemaScraper.DETAILS_VERSION || art.detailsAt == 0L
        val stale = art.detailsAt > 0L && now - art.detailsAt > DETAILS_STALE_MS
        if (!incomplete && !stale) return false
        val failedAt = art.detailsAttemptedAt
        // A failed attempt is remembered separately from the last success, so it is retried after
        // the window instead of on every scan or title-page open.
        if (!urgent && failedAt > 0L && failedAt >= art.detailsAt && now - failedAt < DETAILS_RETRY_AFTER_MS) return false
        return true
    }

    private suspend fun fetchDetails(id: String, force: Boolean, urgent: Boolean) {
        val card = _state.value.cards.firstOrNull { it.id == id } ?: return
        val art = knownArt()[id] ?: return
        if (!needsDetails(art, System.currentTimeMillis(), force, urgent)) return
        if (!detailsInFlight.add(id)) {
            detailsPending.merge(id, force) { a, b -> a || b }
            return
        }
        try {
            val enriched = scraper.details(card, art)
            val current = knownArt()[id]
            val finishedAt = System.currentTimeMillis()
            if (enriched == null) {
                // Remember the miss so it waits out the retry window instead of hammering TMDB.
                if (current != null && current.tmdbId == art.tmdbId && current.attemptedAt == art.attemptedAt) {
                    publish(id, current.copy(detailsAttemptedAt = finishedAt))
                }
                return
            }
            // The user matched or refreshed the card while the request ran: never write the
            // old title's facts over the new record.
            if (current == null || current.tmdbId != art.tmdbId || current.attemptedAt != art.attemptedAt) return
            // The poster may have arrived, or the name been typed, while the details were on
            // their way: carry both across instead of restoring the copy this call started from.
            publish(
                id,
                enriched.copy(
                    posterPath = current.posterPath ?: enriched.posterPath,
                    posterLargePath = enriched.posterLargePath ?: current.posterLargePath,
                    backdropPath = enriched.backdropPath ?: current.backdropPath,
                    rating = enriched.rating ?: current.rating,
                    customTitle = current.customTitle,
                    detailsAt = finishedAt,
                    detailsAttemptedAt = finishedAt,
                ),
            )
        } finally {
            detailsInFlight.remove(id)
            val pendingForce = detailsPending.remove(id)
            if (pendingForce != null) scope.launch { fetchDetails(id, force = pendingForce, urgent = true) }
        }
    }

    /** The picture already sitting beside the files, read with the server's own sign-in. */
    private suspend fun sidecar(card: CinemaCard, profile: DownloadServerProfile?): String? {
        val name = card.sidecar ?: return null
        val owner = profile ?: return null
        val url = server.fileUrl(owner, card.folder, name)
        val bytes = runCatching { server.read(owner, url, MAX_POSTER_BYTES) }.getOrNull() ?: return null
        return scraper.saveBytes(url, name, bytes)
    }

    private suspend fun publish(id: String, art: CinemaArt) {
        store.put(id, art)
        _state.update { it.copy(art = it.art + (id to art)) }
    }

    private companion object {
        /**
         * A card nothing was found for is asked again an hour later, never on every scan. An hour
         * rather than a day because "nothing" also covers a TMDB key that was not in Settings yet —
         * the wall has to catch up once the key is there, without waiting for tomorrow.
         */
        const val RETRY_AFTER_MS = 60L * 60 * 1000
        /** A failed detail fetch waits this long before the background queue retries it. */
        const val DETAILS_RETRY_AFTER_MS = 60L * 60 * 1000
        /** Details older than this are refreshed on a later scan; keeps ratings and artwork current. */
        const val DETAILS_STALE_MS = 30L * 24 * 60 * 60 * 1000
        /** How often the servers are re-read in the background while the app is running. */
        const val SERVER_REFRESH_INTERVAL_MS = 30L * 60 * 1000
        /** Gap between two cards in the metadata queue: keeps the background work quiet. */
        const val METADATA_GAP_MS = 150L
        const val MAX_PARALLEL_SCRAPES = 3
        const val MAX_POSTER_BYTES = 8L * 1024 * 1024
        const val SOURCE_SIDECAR = "sidecar"
    }
}
