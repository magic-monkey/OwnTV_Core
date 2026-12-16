package tv.own.owntv.core.cinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaWallTest {

    private fun movie(name: String, folder: List<String> = listOf("电影"), modified: Long = 1L) = CinemaCard(
        id = "s1|${folder.joinToString("/")}/$name",
        serverId = "s1", serverTitle = "Server", kind = CinemaKind.MOVIE,
        title = name.substringBeforeLast('.'), year = null, folder = folder,
        files = listOf(CinemaFile(name, folder, modifiedAt = modified)),
    )

    private fun series(name: String) = CinemaCard(
        id = "s1|电视剧/$name", serverId = "s1", serverTitle = "Server", kind = CinemaKind.SERIES,
        title = name, year = null, folder = listOf("电视剧", name),
        files = listOf(CinemaFile("$name.S01E01.mkv", listOf("电视剧", name), modifiedAt = 5L)),
    )

    @Test
    fun `films sharing a collection fold into one series card with the collection artwork`() {
        val a = movie("变形金刚：起源.mkv")
        val b = movie("变形金刚：超能勇士崛起.mkv")
        val art = mapOf(
            a.id to CinemaArt(
                tmdbId = 1, posterPath = "/p/a.jpg", collectionId = 10, collectionName = "变形金刚系列",
                collectionOverview = "collection overview", collectionPosterPath = "/p/coll.jpg",
                collectionBackdropPath = "/p/coll-bg.jpg",
            ),
            b.id to CinemaArt(tmdbId = 2, posterPath = "/p/b.jpg", collectionId = 10, collectionName = "变形金刚系列"),
        )
        val wall = CinemaWall.build(listOf(a, b, series("某剧")), art)
        val collection = wall.single { it.kind == CinemaWallKind.COLLECTION }
        assertEquals("collection:10", collection.id)
        assertEquals("变形金刚系列", collection.title)
        assertEquals(2, collection.cards.size)
        assertEquals("/p/coll.jpg", collection.art?.posterPath)
        assertEquals("/p/coll-bg.jpg", collection.art?.backdropPath)
        assertEquals("collection overview", collection.art?.overview)
        assertTrue(wall.any { it.kind == CinemaWallKind.SERIES })
    }

    @Test
    fun `a single film of a collection stays a normal film card`() {
        val a = movie("a.mkv")
        val art = mapOf(a.id to CinemaArt(tmdbId = 1, collectionId = 10, collectionName = "系列"))
        val wall = CinemaWall.build(listOf(a), art)
        assertEquals(1, wall.size)
        assertEquals(CinemaWallKind.MOVIE, wall.single().kind)
        assertEquals(a.id, wall.single().id)
    }

    @Test
    fun `the same film on two servers does not become a series of one`() {
        val a = movie("a.mkv")
        val b = movie("a.mkv").copy(id = "s2|a.mkv", serverId = "s2")
        val art = mapOf(
            a.id to CinemaArt(tmdbId = 1, collectionId = 10, collectionName = "系列"),
            b.id to CinemaArt(tmdbId = 1, collectionId = 10, collectionName = "系列"),
        )
        val wall = CinemaWall.build(listOf(a, b), art)
        assertEquals(2, wall.size)
        assertTrue(wall.all { it.kind == CinemaWallKind.MOVIE })
    }

    @Test
    fun `a collection without its own poster falls back to its first film poster`() {
        val a = movie("a.mkv")
        val b = movie("b.mkv")
        val art = mapOf(
            a.id to CinemaArt(tmdbId = 1, posterPath = "/p/a.jpg", collectionId = 10, collectionName = "系列"),
            b.id to CinemaArt(tmdbId = 2, posterPath = "/p/b.jpg", collectionId = 10, collectionName = "系列"),
        )
        val collection = CinemaWall.build(listOf(a, b), art).single()
        assertEquals("/p/a.jpg", collection.art?.posterPath)
        assertNull(collection.art?.rating)
    }
}
