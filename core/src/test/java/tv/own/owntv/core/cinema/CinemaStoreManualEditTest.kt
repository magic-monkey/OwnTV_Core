package tv.own.owntv.core.cinema

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A manual match and a typed name are the two things the user changed by hand; both must survive a
 * restart, or the next launch re-scrapes the card back to the wrong title it came from.
 */
class CinemaStoreManualEditTest {

    private val dir = File(System.getProperty("java.io.tmpdir"), "cinema-store-test-${System.nanoTime()}")

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun `a manual match and a typed name survive a restart`() = runBlocking {
        val file = File(dir, "cinema_art.json")
        val art = CinemaArt(
            title = "The Right Film",
            tmdbId = 4242,
            manualMatch = true,
            customTitle = "我的片名",
            posterPath = "/posters/right.jpg",
            attemptedAt = 100L,
            detailsVersion = 3,
            detailsAt = 200L,
        )
        CinemaStore(file).put("s1|电影/film.mkv", art)

        // A brand-new store reads from disk, as the next launch does.
        val reopened = CinemaStore(file)
        val restored = reopened.all()["s1|电影/film.mkv"]

        assertEquals(art, restored)
        assertTrue(restored!!.manualMatch)
        assertEquals(4242, restored.tmdbId)
        assertEquals("我的片名", restored.customTitle)
        assertEquals("我的片名", restored.displayTitle)
    }

    @Test
    fun `an automatic record reads back as not manually matched`() = runBlocking {
        val file = File(dir, "cinema_art.json")
        CinemaStore(file).put("s1|电影/a.mkv", CinemaArt(title = "Auto", tmdbId = 7, posterPath = "/p.jpg"))

        val restored = CinemaStore(file).all()["s1|电影/a.mkv"]!!
        assertFalse(restored.manualMatch)
        assertEquals(7, restored.tmdbId)
        assertNull(restored.customTitle)
    }
}
