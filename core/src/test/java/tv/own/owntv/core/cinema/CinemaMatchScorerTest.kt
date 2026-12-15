package tv.own.owntv.core.cinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaMatchScorerTest {

    @Test
    fun exactTitleScoresOne() {
        assertEquals(1.0, CinemaMatchScorer.score("Inception", null, "Inception", null, 2010), 0.0001)
    }

    @Test
    fun punctuationAndSpacingDoNotSplitTheTitle() {
        assertTrue(CinemaMatchScorer.similarity("Spider-Man: No Way Home", "spider man no way home") > 0.9)
        assertTrue(CinemaMatchScorer.similarity("流浪地球 2", "流浪地球2") > 0.9)
    }

    @Test
    fun originalTitleAlsoCounts() {
        val score = CinemaMatchScorer.score("流浪地球", null, "The Wandering Earth", "流浪地球", 2019)
        assertEquals(1.0, score, 0.0001)
    }

    @Test
    fun sequelNumberStaysCloseEnoughToCount() {
        // A search for "流浪地球" that only returns the sequel should still be offered, not dropped.
        assertTrue(CinemaMatchScorer.similarity("流浪地球", "流浪地球2") >= 0.6)
    }

    @Test
    fun unrelatedTitlesScoreLow() {
        assertTrue(CinemaMatchScorer.similarity("The Wandering Earth", "Kung Fu Panda") < 0.3)
    }

    @Test
    fun matchingYearRanksAboveAWrongYear() {
        val same = CinemaMatchScorer.score("The Lion King", 2019, "The Lion King", null, 2019)
        val old = CinemaMatchScorer.score("The Lion King", 2019, "The Lion King", null, 1994)
        assertTrue(old >= 0.6) // the user can still pick it from the list
        assertTrue(same > old)
    }
}
