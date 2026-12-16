package tv.own.owntv.core.cinema

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.DownloadServerProfile

class CinemaLibraryTest {
    private val profile = DownloadServerProfile("s1", "Server", "http://example.test", "")

    private fun dir(name: String) = DownloadServer.Entry(name, folder = true, sizeBytes = null, modifiedAt = null)
    private fun file(name: String, size: Long = 1_000) = DownloadServer.Entry(name, folder = false, sizeBytes = size, modifiedAt = 1L)

    /** A server whose folders are [tree], keyed by path segments joined with `/` (root is ""). */
    private fun server(tree: Map<String, List<DownloadServer.Entry>>, asked: MutableList<String>? = null) =
        CinemaLibrary { _, segments ->
            val path = segments.joinToString("/")
            asked?.add(path)
            tree[path].orEmpty()
        }

    @Test
    fun `a Blu-ray disc rip folder is not imported and its disc folders are never listed`() = runBlocking {
        val tree = mapOf(
            "" to listOf(dir("电影")),
            "电影" to listOf(dir("宇宙巨人：希曼崛起")),
            "电影/宇宙巨人：希曼崛起" to listOf(dir("BDMV"), dir("CERTIFICATE")),
            "电影/宇宙巨人：希曼崛起/BDMV" to listOf(dir("STREAM")),
            "电影/宇宙巨人：希曼崛起/BDMV/STREAM" to listOf(file("00589.m2ts", 50_000_000), file("00590.m2ts", 40_000_000)),
            "电影/宇宙巨人：希曼崛起/CERTIFICATE" to listOf(file("id.bin"), file("cert.dat")),
        )
        val asked = mutableListOf<String>()
        assertEquals(emptyList<CinemaCard>(), server(tree, asked).scan(profile))
        assertTrue(asked.none { it.contains("/BDMV") || it.contains("/CERTIFICATE") })
    }

    @Test
    fun `a film beside a disc rip keeps the playable film and ignores the disc rip`() = runBlocking {
        val tree = mapOf(
            "" to listOf(dir("电影")),
            "电影" to listOf(dir("双版本")),
            "电影/双版本" to listOf(file("正片.mkv"), dir("BDMV")),
            "电影/双版本/BDMV" to listOf(dir("STREAM")),
            "电影/双版本/BDMV/STREAM" to listOf(file("00001.m2ts")),
        )
        val cards = server(tree).scan(profile)
        assertEquals(1, cards.size)
        val card = cards.single()
        assertEquals(CinemaKind.MOVIE, card.kind)
        assertEquals("双版本", card.title)
        assertEquals(listOf("正片.mkv"), card.files.map { it.name })
    }

    @Test
    fun `only the player's video formats become films`() = runBlocking {
        val tree = mapOf(
            "" to listOf(dir("电影")),
            "电影" to listOf(dir("可播放"), dir("仅不支持格式")),
            "电影/可播放" to listOf(
                file("正片.mp4"), file("正片.rmvb"), file("正片.iso"), file("正片.ts"), file("正片.m2ts"), file("说明.txt"),
            ),
            "电影/仅不支持格式" to listOf(file("旧片.rmvb"), file("旧片.vob"), file("旧片.asf"), file("封面.jpg")),
        )
        val cards = server(tree).scan(profile)
        assertEquals(1, cards.size)
        assertEquals("可播放", cards.single().title)
        assertEquals(listOf("正片.mp4"), cards.single().files.map { it.name })
    }

    @Test
    fun `sidecar subtitles and artwork stay beside the film rather than becoming cards`() = runBlocking {
        val tree = mapOf(
            "" to listOf(dir("电影")),
            "电影" to listOf(dir("阿凡达")),
            "电影/阿凡达" to listOf(
                file("阿凡达.mkv", 20_000), file("阿凡达.ass"), file("阿凡达.srt"), file("阿凡达.webvtt"),
                file("poster.jpg"), file("movie.nfo"),
            ),
        )
        val cards = server(tree).scan(profile)
        assertEquals(1, cards.size)
        val card = cards.single()
        assertEquals(listOf("阿凡达.mkv"), card.files.map { it.name })
        assertEquals("poster.jpg", card.sidecar)
    }

    @Test
    fun `a show with season folders gathers only playable episodes`() = runBlocking {
        val tree = mapOf(
            "" to listOf(dir("电视剧")),
            "电视剧" to listOf(dir("某剧")),
            "电视剧/某剧" to listOf(dir("Season 1")),
            "电视剧/某剧/Season 1" to listOf(
                file("S01E01.mkv"), file("S01E02.mp4"), file("S01E02.ass"), file("S01E03.rmvb"),
            ),
        )
        val cards = server(tree).scan(profile)
        assertEquals(1, cards.size)
        val card = cards.single()
        assertEquals(CinemaKind.SERIES, card.kind)
        assertEquals("某剧", card.title)
        assertEquals(listOf("S01E01.mkv", "S01E02.mp4"), card.files.map { it.name })
    }

    @Test
    fun `a show split across season folders is folded into one show`() = runBlocking {
        val tree = mapOf(
            "" to listOf(dir("电视剧")),
            "电视剧" to listOf(dir("光环 第一季"), dir("光环 第二季")),
            "电视剧/光环 第一季" to listOf(file("Halo.S01E01.mkv"), file("Halo.S01E02.mkv")),
            "电视剧/光环 第二季" to listOf(file("Halo.S02E01.mkv"), file("Halo.S02E02.mkv")),
        )
        val cards = server(tree).scan(profile)
        assertEquals(1, cards.size)
        val card = cards.single()
        assertEquals(CinemaKind.SERIES, card.kind)
        assertEquals("光环", card.title)
        assertEquals(listOf("电视剧"), card.folder)
        assertEquals(
            listOf("Halo.S01E01.mkv", "Halo.S01E02.mkv", "Halo.S02E01.mkv", "Halo.S02E02.mkv"),
            card.files.map { it.name }.sorted(),
        )
    }

    @Test
    fun `a show's bonus subfolder stays with the show instead of disappearing`() = runBlocking {
        val tree = mapOf(
            "" to listOf(dir("电视剧")),
            "电视剧" to listOf(dir("终极名单")),
            "电视剧/终极名单" to listOf(dir("第一季"), dir("第二季"), dir("黑狼番外篇")),
            "电视剧/终极名单/第一季" to listOf(file("E01.mkv"), file("E02.mkv")),
            "电视剧/终极名单/第二季" to listOf(file("S02E01.mkv")),
            "电视剧/终极名单/黑狼番外篇" to listOf(file("Dark.Wolf.S01E01.mkv")),
        )
        val card = server(tree).scan(profile).single()
        assertEquals(CinemaKind.SERIES, card.kind)
        assertEquals("终极名单", card.title)
        assertEquals(
            setOf("E01.mkv", "E02.mkv", "S02E01.mkv", "Dark.Wolf.S01E01.mkv"),
            card.files.map { it.name }.toSet(),
        )
        assertTrue(card.files.any { it.folder.lastOrNull() == "黑狼番外篇" })
    }
}
