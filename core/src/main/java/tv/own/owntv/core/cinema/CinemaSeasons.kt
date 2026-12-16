package tv.own.owntv.core.cinema

/**
 * One season (or a bonus folder such as "黑狼番外篇") of a show: the episodes that belong together,
 * as the second-level poster wall of a show draws them.
 *
 * [key] is stable for as long as the folder does, so the wall can key focus and remember which
 * season the cursor was on. [seasonNumber] is null for a bonus folder; [title] is the localized
 * TMDB season name when the details were fetched, else the folder's own label, else null (the UI
 * then names it "Season N").
 */
data class CinemaSeason(
    val key: String,
    val seasonNumber: Int?,
    val title: String?,
    val files: List<CinemaFile>,
    val posterPath: String? = null,
    val episodeCount: Int = files.size,
)

/**
 * Groups a show card's files into its seasons and bonus folders.
 *
 * Libraries lay shows out in every way there is: season sub-folders (`第一季`, `Season 2`, `S02`),
 * all episodes flat in the show folder (`S01E02`, `1x02`), or the same show split across folders
 * named after its seasons (`光环 第一季`, `光环 第二季`) — [CinemaLibrary] merges those before this
 * runs. A sub-folder that is not a season (`黑狼番外篇`) is kept as a bonus part of the same show
 * rather than dropped, and files with no season marker at all become one first season.
 */
object CinemaSeasons {

    /** A season marker at the end of a folder or file name: `Season 2`, `S02`, `第一季`, `第 2 季`. */
    private val TRAILING_SEASON = Regex(
        "(?i)(?:^|[\\s\\-_.:：·])(?:season\\s*(\\d{1,2})|s(\\d{1,2})|第\\s*([0-9一二三四五六七八九十百零两]+)\\s*季)\\s*$",
    )

    /** The season an episode's own file name carries: `S01E02`, `1x02`, `第1季第2集`. */
    private val FILE_SEASON = Regex(
        "(?i)(?:^|[^a-z0-9])s(\\d{1,2})\\s*e\\d{1,4}|(?:^|[^0-9])(\\d{1,2})x(\\d{2,3})(?![0-9])|第\\s*([0-9一二三四五六七八九十百零两]+)\\s*季",
    )

    private val CHINESE_DIGITS = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
    )

    /**
     * The seasons of [card] in order: numbered seasons first, bonus folders after, their local
     * [CinemaArt.seasons] artwork/title used when TMDB knew the number. A show with one season
     * returns one entry; the title page only turns it into a season wall when there is more than one.
     */
    fun seasons(card: CinemaCard, art: CinemaArt?): List<CinemaSeason> {
        if (card.kind != CinemaKind.SERIES || card.files.isEmpty()) return emptyList()
        data class Bucket(val key: String, val number: Int?, val label: String?, val files: MutableList<CinemaFile>)

        val buckets = LinkedHashMap<String, Bucket>()
        for (file in card.files) {
            val rel = relativeFolders(card.folder, file.folder)
            val dir = rel.lastOrNull()?.takeIf { it.isNotBlank() }
            val fromDir = dir?.let(::seasonInName)
            val key: String
            val number: Int?
            val label: String?
            when {
                // A show sub-folder that is not a season is a bonus part of the same show ("黑狼番外篇").
                dir != null && fromDir == null -> {
                    key = "x:$dir"
                    number = null
                    label = dir
                }
                fromDir != null -> {
                    key = "s:${fromDir.first}"
                    number = fromDir.first
                    label = fromDir.second
                }
                else -> {
                    val n = seasonFromFile(file.name) ?: 1
                    key = "s:$n"
                    number = n
                    label = null
                }
            }
            buckets.getOrPut(key) { Bucket(key, number, label, mutableListOf()) }.files += file
        }

        return buckets.values.map { bucket ->
            val known = bucket.number?.let { n -> art?.seasons?.firstOrNull { it.seasonNumber == n } }
            CinemaSeason(
                key = bucket.key,
                seasonNumber = bucket.number,
                title = known?.name?.takeIf { it.isNotBlank() } ?: bucket.label,
                files = bucket.files,
                posterPath = if (bucket.number != null) known?.posterPath?.takeIf { it.isNotBlank() } else null,
                episodeCount = bucket.files.size,
            )
        }.sortedWith(
            compareBy<CinemaSeason> { it.seasonNumber ?: Int.MAX_VALUE }.thenBy { it.title.orEmpty() },
        )
    }

    /** `"第二季"` → 2, `"Season 2"` / `"S02"` → 2 with the label that was matched; null when none. */
    internal fun seasonInName(name: String): Pair<Int, String>? {
        val match = TRAILING_SEASON.find(name.trim()) ?: return null
        val raw = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
        val number = parseNumber(raw) ?: return null
        val label = match.value.trimStart(' ', '-', '_', '.', ':', '：', '·').trim()
        return number to label.ifBlank { name.trim() }
    }

    /** The season an episode file name carries, or null when it has no marker. */
    internal fun seasonFromFile(name: String): Int? {
        val stem = name.substringBeforeLast('.')
        val match = FILE_SEASON.find(stem) ?: return null
        val raw = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
        return parseNumber(raw)
    }

    private fun parseNumber(raw: String): Int? {
        raw.toIntOrNull()?.let { return it.takeIf { n -> n >= 0 } }
        val digits = raw.map { CHINESE_DIGITS[it] ?: return null }
        // Chinese numerals used here are at most two digits ("十", "十一", "二十", "二十三").
        return when {
            digits.size == 1 -> digits[0]
            digits.size == 2 && digits[0] == 1 && digits[1] == 0 -> 10
            digits.size == 2 -> digits[0] * 10 + digits[1]
            else -> null
        }
    }

    /** The folder segments of [folder] below [base], or empty when it does not sit under [base]. */
    private fun relativeFolders(base: List<String>, folder: List<String>): List<String> =
        if (folder.size > base.size && folder.subList(0, base.size) == base) folder.drop(base.size) else emptyList()
}
