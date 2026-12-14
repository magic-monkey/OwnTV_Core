package tv.own.owntv.core.cinema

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
) {
    val hasPoster: Boolean get() = !posterPath.isNullOrBlank()

    /** What the wall draws: the user's own name first, then the source's. */
    val displayTitle: String? get() = customTitle?.takeIf { it.isNotBlank() } ?: title?.takeIf { it.isNotBlank() }
}

/** Everything the 影视 screen draws, in one snapshot. */
data class CinemaState(
    val scanning: Boolean = false,
    val cards: List<CinemaCard> = emptyList(),
    val art: Map<String, CinemaArt> = emptyMap(),
    /** How many cards are still waiting for a scraper answer. */
    val pending: Int = 0,
    /** The last failure worth showing, already reduced to a message; null when the last run was clean. */
    val failure: String? = null,
) {
    val servers: Set<String> get() = cards.map { it.serverId }.toSet()
}
