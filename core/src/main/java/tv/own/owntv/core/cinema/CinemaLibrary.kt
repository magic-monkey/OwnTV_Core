package tv.own.owntv.core.cinema

import java.text.Collator
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfile
import tv.own.owntv.core.files.MediaFormats
import tv.own.owntv.core.metadata.TitleNormalizer

/**
 * Reads a WebDAV server into the cards the poster wall draws.
 *
 * The server is walked folder by folder (one `PROPFIND` each, which is all [DownloadServer] offers)
 * and every folder is turned into either one show — its episodes, or the episodes of its season
 * folders — or one card per film. The rules are deliberately shape-based rather than name-based,
 * because nobody names their folders the same way:
 *
 * - a folder whose files carry `S01E02` / `第1季第2集` / `1x02` marks is a **show**;
 * - a folder whose files are one name plus a running number (`寻秦记1.mp4` … `寻秦记40.mp4`) is a
 *   **show** as well — plenty of Chinese libraries number their episodes and nothing else;
 * - a folder with no files of its own whose subfolders are all season folders (`Season 1`, `S1`,
 *   `第一季`) is a **show** made of those folders' files;
 * - anything else is a **film** per file, and a film alone in its own folder is named after the
 *   folder, which is where the year usually is;
 * - only the player's own video formats are imported ([MediaFormats.LIBRARY_VIDEO]); a Blu-ray /
 *   DVD disc rip (`BDMV`, `VIDEO_TS`, `CERTIFICATE`) is never entered and its disc streams
 *   (`m2ts`, `mts`, `ts`, `vob`) never become films of their own. The player cannot show those
 *   rips' image subtitles, so they stay off the wall. Sidecar subtitles are recognized in the
 *   player's formats ([MediaFormats.SUBTITLE]) when a card is opened, not as cards of their own.
 *
 * A folder that cannot be listed is skipped rather than failing the whole scan — one unreadable
 * branch of a share must not hide the rest of it. The server's own root is different: if that
 * cannot be listed the scan fails, because there is nothing to show and the user needs to know why.
 */
class CinemaLibrary internal constructor(
    private val list: suspend (DownloadServerProfile, List<String>) -> List<DownloadServer.Entry>,
) {
    constructor(server: DownloadServer) : this(server::entries)

    /**
     * Every card on [profile], films and shows, sorted by name.
     *
     * @throws DownloadServer.Failure when the server's root cannot be listed.
     */
    suspend fun scan(profile: DownloadServerProfile): List<CinemaCard> {
        val cards = LinkedHashMap<String, CinemaCard>()
        val queue = ArrayDeque<Folder>()
        queue += Folder(emptyList(), 0)
        var listed = 0
        while (queue.isNotEmpty() && listed < MAX_FOLDERS && cards.size < MAX_CARDS) {
            val folder = queue.removeFirst()
            val entries = try {
                list(profile, folder.segments)
            } catch (e: DownloadServer.Failure) {
                // The root is the one listing whose failure the caller has to hear about.
                if (folder.segments.isEmpty()) throw e
                continue
            }
            listed++
            val videos = entries.filter { !it.folder && isVideo(it.name) }
                .map { CinemaFile(it.name, folder.segments, it.sizeBytes, it.modifiedAt) }
                .sortedBy { it.name }
            val subfolders = entries.filter { it.folder }.map { it.name }.filterNot { it.startsWith(".") }
            val seasons = subfolders.filter(::isSeasonFolder)
            val sidecar = sidecar(entries.map { it.name }.filter(::isImage), videos)
            val numbered = numberedEpisodes(videos)

            when {
                // A show laid out as season folders: gather one level down and stop there. A
                // sub-folder that is not a season (e.g. "黑狼番外篇") is kept as a bonus part of the
                // same show, so it shows up on the show's season wall instead of disappearing.
                videos.isEmpty() && seasons.isNotEmpty() && folder.depth < MAX_DEPTH -> {
                    val parts = (seasons + subfolders.filterNot { isSeasonFolder(it) || isDiscFolder(it) }).distinct()
                    val episodes = parts.flatMap { part ->
                        runCatching { list(profile, folder.segments + part) }.getOrNull()
                            ?.filter { !it.folder && isVideo(it.name) }
                            ?.map { CinemaFile(it.name, folder.segments + part, it.sizeBytes, it.modifiedAt) }
                            .orEmpty()
                    }.sortedWith(compareBy({ it.folder.lastOrNull().orEmpty() }, { it.name }))
                    if (episodes.isEmpty()) parts.forEach { queue += Folder(folder.segments + it, folder.depth + 1) }
                    else cards.putIfAbsentCard(series(profile, folder.segments, episodes, sidecar))
                }

                videos.size >= 2 && videos.any { isEpisode(it.name) } ->
                    cards.putIfAbsentCard(series(profile, folder.segments, videos, sidecar))

                // A show whose episodes are nothing but a number after the title.
                numbered != null -> cards.putIfAbsentCard(series(profile, folder.segments, numbered, sidecar))

                else -> {
                    videos.forEach { file ->
                        cards.putIfAbsentCard(film(profile, folder.segments, file, videos.size == 1, sidecar))
                    }
                    subfolders.filterNot { isSeasonFolder(it) || isDiscFolder(it) }
                        .forEach { queue += Folder(folder.segments + it, folder.depth + 1) }
                }
            }
        }
        val merged = mergeSplitSeries(cards.values)
        val collator = Collator.getInstance().apply { strength = Collator.PRIMARY }
        return merged.sortedWith(
            Comparator<CinemaCard> { a, b -> collator.compare(a.title, b.title) }
                .thenBy { it.year ?: Int.MAX_VALUE }
                .thenBy { it.id },
        )
    }

    /**
     * Folds the same show's season folders together: `光环 第一季` and `光环 第二季` living as two
     * sibling folders become one show with both seasons' episodes. The season folders are told apart
     * from unrelated shows only by the season tail the title carries (`第一季`, `Season 2`, `S02`),
     * and only a run of two or more such folders is folded — a lone `堡垒 第一季` stays as it was.
     */
    private fun mergeSplitSeries(cards: Collection<CinemaCard>): List<CinemaCard> {
        val out = ArrayList<CinemaCard>(cards.size)
        val groups = LinkedHashMap<String, MutableList<CinemaCard>>()
        for (card in cards) {
            if (card.kind != CinemaKind.SERIES) {
                out += card
                continue
            }
            val base = seriesBase(card.title)
            if (base == null) {
                out += card
                continue
            }
            groups.getOrPut("${card.serverId}|${base.lowercase()}") { mutableListOf() } += card
        }
        for ((_, group) in groups) {
            if (group.size < 2) {
                out += group
                continue
            }
            val base = seriesBase(group.first().title) ?: group.first().title
            val folder = group.map { it.folder }.reduce { acc, next -> commonPrefix(acc, next) }
            out += CinemaCard(
                id = "${group.first().serverId}|show:${base.lowercase()}",
                serverId = group.first().serverId,
                serverTitle = group.first().serverTitle,
                kind = CinemaKind.SERIES,
                title = base,
                year = group.mapNotNull { it.year }.minOrNull(),
                folder = folder,
                files = group.flatMap { it.files },
                sidecar = group.firstNotNullOfOrNull { it.sidecar },
            )
        }
        return out
    }

    private fun commonPrefix(a: List<String>, b: List<String>): List<String> {
        var size = minOf(a.size, b.size)
        var i = 0
        while (i < size && a[i] == b[i]) i++
        return a.take(i)
    }

    private fun LinkedHashMap<String, CinemaCard>.putIfAbsentCard(card: CinemaCard) {
        if (!containsKey(card.id)) put(card.id, card)
    }

    private data class Folder(val segments: List<String>, val depth: Int)

    private fun film(
        profile: DownloadServerProfile, folder: List<String>, file: CinemaFile, alone: Boolean, sidecar: String?,
    ): CinemaCard {
        // A film alone in its own folder is named after the folder — that is where the year lives, and
        // the file itself is often just "video.mkv" or a release name.
        val named = folder.lastOrNull()?.takeIf { alone && !isGenericFolder(it) } ?: file.name.substringBeforeLast('.')
        val normalized = TitleNormalizer.normalize(named)
        return CinemaCard(
            id = "${profile.id}|${folder.joinToString("/")}/${file.name}",
            serverId = profile.id, serverTitle = profile.title, kind = CinemaKind.MOVIE,
            title = normalized.query.ifBlank { named }, year = normalized.year,
            folder = folder, files = listOf(file), sidecar = sidecar,
        )
    }

    private fun series(
        profile: DownloadServerProfile, folder: List<String>, files: List<CinemaFile>, sidecar: String?,
    ): CinemaCard {
        val named = folder.lastOrNull().orEmpty().ifBlank { files.first().name.substringBeforeLast('.') }
        val normalized = TitleNormalizer.normalize(named)
        return CinemaCard(
            id = "${profile.id}|${folder.joinToString("/")}",
            serverId = profile.id, serverTitle = profile.title, kind = CinemaKind.SERIES,
            title = normalized.query.ifBlank { named }, year = normalized.year,
            folder = folder, files = files, sidecar = sidecar,
        )
    }

    internal companion object {
        /** How deep a share is walked. Deeper than any sane media layout; a guard against a looping server. */
        const val MAX_DEPTH = 5
        const val MAX_FOLDERS = 600
        const val MAX_CARDS = 4_000

        val IMAGE = setOf("jpg", "jpeg", "png", "webp")
        val POSTER_NAMES = setOf("poster", "folder", "cover", "fanart", "movie", "thumb")

        fun isVideo(name: String): Boolean = MediaFormats.isLibraryVideo(name)
        fun isImage(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in IMAGE

        private val SEASON_FOLDER = Regex(
            "(?i)^(?:season|series|staffel|saison|temporada)\\s*\\d{1,2}$|^s\\d{1,2}$|^第\\s*[一二三四五六七八九十百零两0-9]+\\s*季$",
        )
        /** The season tail a show folder name can end with; [seriesBase] strips it to find a show's name. */
        private val SERIES_SEASON_TAIL = Regex(
            "(?i)^(.+?)[\\s\\-_:：·]*(?:season\\s*\\d{1,2}|s\\d{1,2}|第\\s*[0-9一二三四五六七八九十百零两]+\\s*季)$",
        )

        /** `光环 第二季` → `光环`; `Break Bad Season 2` → `Break Bad`; null when the name has no season tail. */
        fun seriesBase(title: String): String? {
            val match = SERIES_SEASON_TAIL.matchEntire(title.trim()) ?: return null
            return match.groupValues[1].trim().trim(' ', '-', '_', ':', '：', '·').takeIf { it.isNotBlank() }
        }
        private val EPISODE = Regex(
            "(?i)s\\d{1,2}\\s*[.\\-_ ]?e\\d{1,3}|\\b\\d{1,2}x\\d{2,3}\\b|EP?\\d{1,3}\\b|第[一二三四五六七八九十百0-9]+季\\s*第[一二三四五六七八九十百0-9]+集",
        )
        private val GENERIC_FOLDER = setOf(
            "movie", "movies", "film", "films", "video", "videos", "media", "tv", "series", "show", "shows",
            "电影", "影视", "剧集", "电视剧", "动画", "综艺", "纪录片", "media", "download", "downloads",
        )

        fun isSeasonFolder(name: String): Boolean = SEASON_FOLDER.matches(name.trim())
        fun isEpisode(name: String): Boolean = EPISODE.containsMatchIn(name.substringBeforeLast('.'))

        /** A name that ends in its running number, e.g. `寻秦记12.mp4`. */
        private val NUMBERED = Regex("^(.*?)(?<!\\d)(\\d{1,3})$")

        /** `寻秦记12.mp4` → `"寻秦记"` and `12`; null when the name does not end in a number. */
        fun numberedMark(name: String): Pair<String, Int>? {
            val match = NUMBERED.matchEntire(name.substringBeforeLast('.').trim()) ?: return null
            val base = match.groupValues[1].trim().trim('.', '-', '_', ' ').lowercase()
            val number = match.groupValues[2].toIntOrNull() ?: return null
            return base to number
        }

        /**
         * The episodes of a folder whose files are one name plus a running number, in running order;
         * null when they are not such a run, which leaves them films. A folder of unrelated films
         * never matches, because every file has to share the one name.
         */
        fun numberedEpisodes(files: List<CinemaFile>): List<CinemaFile>? {
            if (files.size < 2) return null
            val marks = files.map { numberedMark(it.name) ?: return null }
            if (marks.map { it.first }.toSet().size != 1) return null
            if (marks.map { it.second }.toSet().size != files.size) return null
            return files.sortedWith(compareBy({ numberedMark(it.name)?.second ?: 0 }, { it.name }))
        }

        /** A disc rip's own folder: its contents are streams of one film and never imported. */
        fun isDiscFolder(name: String): Boolean = MediaFormats.isDiscFolder(name)
        fun isGenericFolder(name: String): Boolean = name.trim().lowercase() in GENERIC_FOLDER

        /**
         * The picture that already describes this folder: the film's own name with a picture
         * extension first, then the conventional names, then the only picture there is.
         */
        fun sidecar(images: List<String>, videos: List<CinemaFile>): String? {
            if (images.isEmpty()) return null
            val byName = images.associateBy { it.substringBeforeLast('.').lowercase() }
            videos.firstOrNull()?.name?.substringBeforeLast('.')?.lowercase()?.let { byName[it] }?.let { return it }
            POSTER_NAMES.firstNotNullOfOrNull { byName[it] }?.let { return it }
            return images.singleOrNull()
        }
    }
}
