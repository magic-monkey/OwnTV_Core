package tv.own.owntv.core.cinema

import tv.own.owntv.core.metadata.CastMember
import tv.own.owntv.core.metadata.MetadataSearchResult

/**
 * One playable file on a WebDAV server, as the poster wall needs to know it.
 *
 * [folder] is the path inside the server (segments, top first), so a file is always addressable as
 * `server + folder + name` without keeping the whole listing around.
 */
data class CinemaFile(
    val name: String,
    val folder: List<String>,
    val sizeBytes: Long? = null,
    val modifiedAt: Long? = null,
)

/** What a card on the wall is: one film, or one show with its episodes. */
enum class CinemaKind { MOVIE, SERIES }

/**
 * A card on the poster wall.
 *
 * [id] is stable for as long as the file stays where it is (`server + folder + name`, or the folder
 * alone for a show), so scraped artwork survives a rescan instead of being fetched again.
 */
data class CinemaCard(
    val id: String,
    val serverId: String,
    val serverTitle: String,
    val kind: CinemaKind,
    /** The name as the files give it, cleaned of release tags — what the wall shows with no artwork. */
    val title: String,
    /** The year read out of the folder or file name; null when there is none. */
    val year: Int?,
    val folder: List<String>,
    val files: List<CinemaFile>,
    /**
     * An image already sitting beside the files (poster.jpg, folder.jpg, or the film's own name with
     * a picture extension). Nothing has to be fetched for it, so it wins over any scraped poster.
     */
    val sidecar: String? = null,
) {
    /** The single file of a film; the first episode of a show. */
    val primary: CinemaFile get() = files.first()
}

/**
 * What a scraper found for a card. Kept apart from [CinemaCard] because it is fetched lazily and
 * cached: a rescan rebuilds the cards, the artwork stays.
 */
data class CinemaArt(
    val title: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val rating: String? = null,
    /** A poster already copied onto this device, so the wall never depends on a hotlink. */
    val posterPath: String? = null,
    /** Which source answered ("tmdb", "sidecar"), for the UI's line and for logs. */
    val source: String? = null,
    /** When this card was last asked for, hit or miss — a miss is retried only after an hour. */
    val attemptedAt: Long = 0L,
    /**
     * The name the user typed for this card, when it differs from what the source answered — a file
     * called `S01E01.2160p` still has to read as the film it is. Kept beside [title] rather than over
     * it, so a later scrape (the source correcting itself, a language change) does not eat the edit.
     */
    val customTitle: String? = null,
    /** TMDB id the search matched, or the user picked by hand, so the title page can ask for its full details later. */
    val tmdbId: Int? = null,
    /**
     * True once the user picked this TMDB record in "match another title".
     *
     * A manual pick is an instruction, not a guess: the automatic scraper (a scan, the periodic
     * check, the metadata queue, a refresh) must never replace it with its own search result. Only
     * another pick by the user changes it; a refresh merely fetches details for [tmdbId] again.
     * Persisted in the store, or it would last only until the next launch re-scraped the card.
     */
    val manualMatch: Boolean = false,
    /** A backdrop already copied onto this device, like [posterPath]; the original size, for the title page. */
    val backdropPath: String? = null,
    /** The poster at its original size, for the title page when TMDB has no backdrop; wall keeps [posterPath]. */
    val posterLargePath: String? = null,
    val genres: List<String> = emptyList(),
    /** Running time in minutes, from TMDB details; null until the title page fetched them. */
    val runtimeMinutes: Int? = null,
    /** Top-billed cast with photo paths, from TMDB credits; filled by the same details fetch. */
    val cast: List<CastMember> = emptyList(),
    /** When the full details were last fetched; 0 means never, so background enrichment picks it up. */
    val detailsAt: Long = 0L,
    /** When the details were last attempted, hit or miss; a failure waits out a retry window. */
    val detailsAttemptedAt: Long = 0L,
    /** Layout of the detail record; records written by an older build enrich again. */
    val detailsVersion: Int = 0,
    /** TMDB collection this film belongs to; films with the same id share one collection card on the wall. */
    val collectionId: Int? = null,
    /** Localized collection name, used as the title of its wall card. */
    val collectionName: String? = null,
    val collectionOverview: String? = null,
    /** Local copies of the collection's own poster and backdrop. */
    val collectionPosterPath: String? = null,
    val collectionBackdropPath: String? = null,
    /** A show's season summaries with their local posters, for the season wall of a show. */
    val seasons: List<CinemaSeasonArt> = emptyList(),
) {
    val hasPoster: Boolean get() = !posterPath.isNullOrBlank()

    /** What the wall draws: the user's own name first, then the source's. */
    val displayTitle: String? get() = customTitle?.takeIf { it.isNotBlank() } ?: title?.takeIf { it.isNotBlank() }
}

/** One season of a show as TMDB describes it, with its poster copied onto this device. */
data class CinemaSeasonArt(
    val seasonNumber: Int,
    val name: String? = null,
    val posterPath: String? = null,
    val episodeCount: Int? = null,
    val year: Int? = null,
)

/**
 * One card's "match another title" list: the TMDB hits the card's own names and year could mean,
 * best first. [loading] while the searches run; [failed] when every request failed to get an
 * answer (a real "no matches" is [items] empty with [failed] false).
 */
data class CinemaMatches(
    val loading: Boolean = false,
    val items: List<MetadataSearchResult> = emptyList(),
    val failed: Boolean = false,
)

/** Everything the 影视 screen draws, in one snapshot. */
data class CinemaState(
    /** The saved wall has been read: until then the screen waits rather than claiming "no servers". */
    val loaded: Boolean = false,
    val scanning: Boolean = false,
    val cards: List<CinemaCard> = emptyList(),
    val art: Map<String, CinemaArt> = emptyMap(),
    /** How many cards are still waiting for a scraper answer. */
    val pending: Int = 0,
    /** The last failure worth showing, already reduced to a message; null when the last run was clean. */
    val failure: String? = null,
    /** The "match another title" searches that are open or just answered, by card id. */
    val matches: Map<String, CinemaMatches> = emptyMap(),
) {
    val servers: Set<String> get() = cards.map { it.serverId }.toSet()
}
