package tv.own.owntv.core.files

/**
 * The media formats the playback path actually opens, in one place so Files and the 影视 library
 * agree on what a video and a subtitle are.
 *
 * [VIDEO] is what the player streams and decodes: mpv (FFmpeg's demuxers) for direct playback and
 * ExoPlayer for image-subtitle handoff. [SUBTITLE] is the sidecar text formats those engines load
 * beside a video. Anything else (an `.iso`, a raw disc folder, an image-only `.sup` next to a
 * film) is not a playable file here.
 *
 * The 影视 library is stricter still: it imports self-contained film files, so the disc-stream
 * containers in [DISC_STREAMS] — the streams inside a `BDMV` or `VIDEO_TS` rip — are left out of
 * [LIBRARY_VIDEO], and folders in [DISC_FOLDERS] are never entered or turned into cards.
 */
object MediaFormats {
    /** Containers the player opens: mpv direct playback, ExoPlayer for image subtitles. */
    val VIDEO = setOf(
        "3gp", "avi", "flv", "m2ts", "m4v", "mkv", "mov", "mp4", "mpeg", "mpg", "mts", "ogv", "ts", "vob", "webm", "wmv",
    )

    /** Stream containers that belong to a Blu-ray / DVD rip rather than a self-contained film file. */
    val DISC_STREAMS = setOf("m2ts", "mts", "ts", "vob")

    /** Video formats the 影视 library imports: the player's supported videos minus disc streams. */
    val LIBRARY_VIDEO = VIDEO - DISC_STREAMS

    /** Text subtitle sidecars the player loads: srt, ass, ssa, sub, vtt and webvtt. */
    val SUBTITLE = setOf("srt", "ass", "ssa", "sub", "vtt", "webvtt")

    /** Folder names that make up a disc rip's structure; the library never imports their contents. */
    val DISC_FOLDERS = setOf("bdmv", "video_ts", "certificate")

    fun isVideo(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in VIDEO

    fun isSubtitle(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in SUBTITLE

    fun isLibraryVideo(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in LIBRARY_VIDEO

    fun isDiscFolder(name: String): Boolean = name.trim().lowercase() in DISC_FOLDERS
}
