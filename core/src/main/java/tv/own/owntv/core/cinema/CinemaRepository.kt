package tv.own.owntv.core.cinema

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
 * user asks; scraping talks to the network once per card and is cached by [CinemaStore], so the wall
 * fills in over the first minutes and is instant from then on. Both run off the caller's thread and
 * publish into [state], which is the only thing the screen reads.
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
    private val detailsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val detailsPending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    init {
        scope.launch {
            // Last time's wall and artwork are the first thing the screen sees: the scan that
            // follows is a background check for what changed, not what the page waits for.
            val art = store.all()
            val cards = store.cards()
            _state.update { it.copy(cards = cards, art = art, loaded = true) }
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
     * Reads every saved server again. A scan already running is replaced, not queued behind.
     *
     * [force] leaves out the retry window and asks about every card that has no poster. That is what
     * the screen's own refresh button passes: pressing it is the moment the user says "now", and it
     * is also how a key or a language changed in Settings reaches the whole wall at once instead of
     * an hour later. Scans the app starts by itself leave it false — a cache asked again on every
     * visit is exactly what the window exists to prevent.
     */
    fun refresh(force: Boolean = false) {
        scanning?.cancel()
        scanning = scope.launch { scan(force) }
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
            loadDetails(id)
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
            _state.update { it.copy(scanning = false, cards = emptyList()) }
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
        // A server that could not be reached leaves the wall it had on screen instead of blanking
        // it: a share that is off this evening must not throw away what was browsed this morning.
        val cached = _state.value.cards
        val shown = if (cards.isEmpty() && failure != null) cached else cards
        _state.update { it.copy(scanning = false, cards = shown, failure = failure) }
        if (cards.isNotEmpty() || failure == null) store.putCards(cards)
        val now = System.currentTimeMillis()
        val todo = cards.filter { card ->
            val art = known[card.id]
            art == null || (!art.hasPoster && (force || now - art.attemptedAt > RETRY_AFTER_MS))
        }
        if (todo.isEmpty()) return
        _state.update { it.copy(pending = todo.size) }
        val gate = Semaphore(MAX_PARALLEL_SCRAPES)
        todo.map { card ->
            scope.async {
                gate.withPermit { scrapeOne(card) }
                _state.update { it.copy(pending = (it.pending - 1).coerceAtLeast(0)) }
            }
        }.awaitAll()
    }

    /**
     * Asks the sources about one card and records the answer. [previous] is the record as it stood
     * before, for a caller that has just forgotten it ([rescrape]): a sidecar picture and the user's
     * own name are facts the sources were never asked for, so they come across either way.
     */
    private suspend fun scrapeOne(card: CinemaCard, previous: CinemaArt? = null) {
        val now = System.currentTimeMillis()
        // What is already known, so a source that has nothing to say this time cannot take a poster
        // away: the answer replaces the record, and "no answer" used to replace it with an empty one.
        val before = previous ?: knownArt()[card.id]
        sidecar(card, profiles.byId(card.serverId))?.let { path ->
            publish(card.id, (before ?: CinemaArt()).copy(posterPath = path, source = SOURCE_SIDECAR, attemptedAt = now))
            return
        }
        // A miss is recorded too, so an unmatchable file is not asked about on every single scan.
        publish(
            card.id,
            scraper.scrape(card)?.let { it.copy(attemptedAt = now, customTitle = before?.customTitle) }
                ?: (before ?: CinemaArt()).copy(attemptedAt = now),
        )
    }

    /**
     * Fetches the full TMDB details for [id] once, the first time its title page is opened: backdrop,
     * genres, running time, cast. Not part of the wall's scan — hundreds of cards would cost hundreds
     * of requests for pages nobody opened.
     */
    fun loadDetails(id: String) {
        scope.launch {
            val card = _state.value.cards.firstOrNull { it.id == id } ?: return@launch
            val art = knownArt()[id] ?: return@launch
            // tmdbId may still be missing on records scraped before it was kept: the scraper
            // matches the title again itself before asking for the details.
            if (art.detailsAt > 0L) return@launch
            if (!detailsInFlight.add(id)) {
                // A fetch for an earlier record is still running; that one drops its answer when
                // it sees the card changed, so this one asks again once it has finished.
                detailsPending.add(id)
                return@launch
            }
            try {
                val enriched = scraper.details(card, art) ?: return@launch
                val current = knownArt()[id]
                // The user matched or refreshed the card while the request ran: never write the
                // old title's facts over the new record.
                if (current == null || current.tmdbId != art.tmdbId || current.attemptedAt != art.attemptedAt) return@launch
                // The poster may have arrived, or the name been typed, while the details were on
                // their way: carry both across instead of restoring the copy this call started from.
                publish(
                    id,
                    enriched.copy(
                        posterPath = current.posterPath ?: enriched.posterPath,
                        customTitle = current.customTitle,
                        detailsAt = System.currentTimeMillis(),
                    ),
                )
            } finally {
                detailsInFlight.remove(id)
                if (detailsPending.remove(id)) loadDetails(id)
            }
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
         * the wall has to catch up once the key is there, without waiting for tomorrow. [refresh]'s
         * `force` skips it, so a user who asks now never has to wait out the hour.
         */
        const val RETRY_AFTER_MS = 60L * 60 * 1000
        const val MAX_PARALLEL_SCRAPES = 3
        const val MAX_POSTER_BYTES = 8L * 1024 * 1024
        const val SOURCE_SIDECAR = "sidecar"
    }
}
