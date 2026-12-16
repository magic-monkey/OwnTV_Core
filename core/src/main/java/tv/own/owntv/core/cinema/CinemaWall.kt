package tv.own.owntv.core.cinema

/** What a card on the first-level wall is: a film, a show, or a film series (TMDB collection). */
enum class CinemaWallKind { MOVIE, SERIES, COLLECTION }

/**
 * One card of the wall as the screen draws it.
 *
 * A film or show is one card of its own ([cards] holds that single card). A film series is two or
 * more films sharing a TMDB collection, folded into one card — its [art] is the collection's own
 * poster/overview when TMDB has them, falling back to the first member's — and [cards] holds the
 * members that the collection detail page (the second-level poster wall) lists.
 */
data class CinemaWallItem(
    val id: String,
    val kind: CinemaWallKind,
    val title: String,
    val year: Int?,
    val art: CinemaArt?,
    val cards: List<CinemaCard>,
    val addedAt: Long,
) {
    val primary: CinemaCard get() = cards.first()
    val isCollection: Boolean get() = kind == CinemaWallKind.COLLECTION
}

/**
 * Folds the flat per-file cards of [CinemaCard] into the cards of the first-level wall.
 *
 * Films matched to the same TMDB collection (`CinemaArt.collectionId`) become one collection card,
 * but only when they really are at least two distinct films — a single film of a collection stays a
 * normal film card, and the same film found on two servers (same TMDB id) does not become a series of
 * one. Shows are never folded here: split-season shows are already merged by [CinemaLibrary], and a
 * single show is one wall card. The screen sorts the items; the order of this function is stable.
 */
object CinemaWall {

    fun build(cards: List<CinemaCard>, art: Map<String, CinemaArt>): List<CinemaWallItem> {
        val out = ArrayList<CinemaWallItem>(cards.size)
        val collections = LinkedHashMap<Int, MutableList<CinemaCard>>()
        for (card in cards) {
            val collectionId = if (card.kind == CinemaKind.MOVIE) art[card.id]?.collectionId else null
            if (collectionId != null) {
                collections.getOrPut(collectionId) { mutableListOf() } += card
            } else {
                out += single(card, art[card.id])
            }
        }
        for ((collectionId, members) in collections) {
            val distinct = members.map { art[it.id]?.tmdbId ?: it.id }.toSet()
            if (distinct.size < 2) {
                members.forEach { out += single(it, art[it.id]) }
                continue
            }
            val sorted = members.sortedWith(
                compareBy<CinemaCard> { it.year ?: Int.MAX_VALUE }.thenBy { it.title }.thenBy { it.id },
            )
            val arts = sorted.mapNotNull { art[it.id] }
            val collectionName = arts.firstNotNullOfOrNull { it.collectionName?.takeIf(String::isNotBlank) }
            val collectionOverview = arts.firstNotNullOfOrNull { it.collectionOverview?.takeIf(String::isNotBlank) }
            val collectionPoster = arts.firstNotNullOfOrNull { it.collectionPosterPath?.takeIf(String::isNotBlank) }
            val collectionBackdrop = arts.firstNotNullOfOrNull { it.collectionBackdropPath?.takeIf(String::isNotBlank) }
            val firstPoster = arts.firstNotNullOfOrNull { it.posterPath?.takeIf(String::isNotBlank) }
            val firstBackdrop = arts.firstNotNullOfOrNull { it.backdropPath?.takeIf(String::isNotBlank) }
            val year = sorted.mapNotNull { it.year ?: art[it.id]?.year }.minOrNull()
            val base = arts.firstOrNull() ?: CinemaArt()
            val mergedArt = base.copy(
                title = collectionName ?: base.title ?: sorted.first().title,
                year = year,
                overview = collectionOverview ?: base.overview,
                posterPath = collectionPoster ?: firstPoster,
                posterLargePath = collectionPoster ?: base.posterLargePath ?: firstPoster,
                backdropPath = collectionBackdrop ?: firstBackdrop,
                rating = null,
                runtimeMinutes = null,
                cast = emptyList(),
                genres = emptyList(),
                customTitle = null,
                tmdbId = null,
            )
            out += CinemaWallItem(
                id = "collection:$collectionId",
                kind = CinemaWallKind.COLLECTION,
                title = mergedArt.displayTitle ?: sorted.first().title,
                year = year,
                art = mergedArt,
                cards = sorted,
                addedAt = addedAt(sorted),
            )
        }
        return out
    }

    private fun single(card: CinemaCard, art: CinemaArt?): CinemaWallItem = CinemaWallItem(
        id = card.id,
        kind = if (card.kind == CinemaKind.SERIES) CinemaWallKind.SERIES else CinemaWallKind.MOVIE,
        title = art?.displayTitle ?: card.title,
        year = art?.year ?: card.year,
        art = art,
        cards = listOf(card),
        addedAt = addedAt(listOf(card)),
    )

    private fun addedAt(cards: List<CinemaCard>): Long =
        cards.maxOfOrNull { card -> card.files.maxOfOrNull { it.modifiedAt ?: 0L } ?: 0L } ?: 0L
}
