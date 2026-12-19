package tv.own.owntv.core.cinema

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which cards a scan may ask TMDB about again — and which it must leave alone. */
class CinemaScrapePolicyTest {

    private val hour = 60L * 60 * 1000
    private val now = 10 * hour

    @Test
    fun `a card with no record is scraped`() {
        assertTrue(CinemaRepository.shouldScrape(null, force = false, now = now))
    }

    @Test
    fun `a card without a poster is retried after the window`() {
        val art = CinemaArt(attemptedAt = now - 2 * hour)
        assertTrue(CinemaRepository.shouldScrape(art, force = false, now = now))
    }

    @Test
    fun `a card without a poster inside the window waits`() {
        val art = CinemaArt(attemptedAt = now - hour / 2)
        assertFalse(CinemaRepository.shouldScrape(art, force = false, now = now))
    }

    @Test
    fun `a card with a poster is not scraped over, even on a forced scan`() {
        val art = CinemaArt(posterPath = "/p.jpg", attemptedAt = 0L)
        assertFalse(CinemaRepository.shouldScrape(art, force = false, now = now))
        assertFalse(CinemaRepository.shouldScrape(art, force = true, now = now))
    }

    @Test
    fun `a card the user matched by hand is never scraped over`() {
        val art = CinemaArt(tmdbId = 42, manualMatch = true, attemptedAt = 0L)
        assertFalse(CinemaRepository.shouldScrape(art, force = false, now = now))
        assertFalse(CinemaRepository.shouldScrape(art, force = true, now = now))
    }
}
