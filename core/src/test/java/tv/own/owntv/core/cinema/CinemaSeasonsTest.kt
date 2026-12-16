package tv.own.owntv.core.cinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaSeasonsTest {

    private fun file(name: String, folder: List<String>) = CinemaFile(name, folder)

    private fun seriesCard(folder: List<String>, files: List<CinemaFile>) = CinemaCard(
        id = "s1|${folder.joinToString("/")}",
        serverId = "s1",
        serverTitle = "Server",
        kind = CinemaKind.SERIES,
        title = folder.lastOrNull().orEmpty(),
        year = null,
        folder = folder,
        files = files,
    )

    @Test
    fun `a show with season folders and a bonus folder becomes seasons plus the bonus on the wall`() {
        val root = listOf("电视剧", "终极名单")
        val card = seriesCard(
            root,
            listOf(
                file("E01.mkv", root + "第一季"),
                file("E02.mkv", root + "第一季"),
                file("S02E01.mkv", root + "第二季"),
                file("Dark.Wolf.S01E01.mkv", root + "黑狼番外篇"),
            ),
        )
        val art = CinemaArt(
            seasons = listOf(
                CinemaSeasonArt(1, name = "第 1 季", posterPath = "/p/s1.jpg"),
                CinemaSeasonArt(2, name = "第 2 季", posterPath = "/p/s2.jpg"),
                CinemaSeasonArt(3, name = "第 3 季", posterPath = "/p/s3.jpg"),
            ),
        )
        val seasons = CinemaSeasons.seasons(card, art)
        assertEquals(listOf("s:1", "s:2", "x:黑狼番外篇"), seasons.map { it.key })
        assertEquals(listOf(1, 2, null), seasons.map { it.seasonNumber })
        assertEquals(listOf("第 1 季", "第 2 季", "黑狼番外篇"), seasons.map { it.title })
        assertEquals(listOf("/p/s1.jpg", "/p/s2.jpg", null), seasons.map { it.posterPath })
        assertEquals(listOf(2, 1, 1), seasons.map { it.episodeCount })
    }

    @Test
    fun `flat episodes split into seasons by their file names`() {
        val root = listOf("电视剧", "某剧")
        val card = seriesCard(
            root,
            listOf(
                file("Show.S01E01.mkv", root),
                file("Show.S01E02.mkv", root),
                file("Show.S02E01.mkv", root),
                file("Show.S02E02.mkv", root),
            ),
        )
        val seasons = CinemaSeasons.seasons(card, null)
        assertEquals(2, seasons.size)
        assertEquals(listOf(1, 2), seasons.map { it.seasonNumber })
        assertTrue(seasons.all { it.title == null && it.posterPath == null })
        assertEquals(listOf(2, 2), seasons.map { it.episodeCount })
    }

    @Test
    fun `a numbered show without season marks is one season`() {
        val root = listOf("电视剧", "寻秦记")
        val card = seriesCard(root, listOf(file("寻秦记1.mp4", root), file("寻秦记2.mp4", root)))
        val seasons = CinemaSeasons.seasons(card, null)
        assertEquals(1, seasons.size)
        assertEquals(1, seasons.single().seasonNumber)
        assertNull(seasons.single().title)
        assertEquals(2, seasons.single().files.size)
    }

    @Test
    fun `a show merged from season-named folders splits by the folder's season tail`() {
        val root = listOf("电视剧")
        val card = seriesCard(
            root,
            listOf(
                file("Halo.S02E01.mkv", root + "光环 第二季"),
                file("Halo.S02E02.mkv", root + "光环 第二季"),
                file("Halo.S01E01.mkv", root + "光环 第一季"),
            ),
        )
        val seasons = CinemaSeasons.seasons(card, null)
        assertEquals(listOf(1, 2), seasons.map { it.seasonNumber })
        assertEquals(listOf("第一季", "第二季"), seasons.map { it.title })
        assertEquals(listOf(1, 2), seasons.map { it.episodeCount })
    }

    @Test
    fun `a film has no seasons`() {
        val card = CinemaCard(
            id = "s1|电影/a.mkv", serverId = "s1", serverTitle = "Server", kind = CinemaKind.MOVIE,
            title = "a", year = null, folder = listOf("电影"), files = listOf(file("a.mkv", listOf("电影"))),
        )
        assertTrue(CinemaSeasons.seasons(card, null).isEmpty())
    }
}
