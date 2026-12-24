package app.remotely.data.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Answers measured on 24.12.2026. */
class TimeshiftRulesTest {
    private val min = 60_000L
    private val asked = 1_000 * min
    private fun whole(minutes: Double, startS: Long = 0, agoMin: Long = 300) =
        TimeshiftRules.isWhole(asked, asked + startS * 1000, asked + (minutes * min).toLong(), asked + agoMin * min)

    @Test fun wholeAnswers() {
        assertTrue(whole(100.0))
        assertTrue(whole(99.9, startS = 10))
        assertTrue("a channel of 90 minutes", whole(89.9))
        assertTrue("on air, up to the edge", whole(59.0, agoMin = 60))
    }

    @Test fun answersOfServersThatLostSomething() {
        for (m in listOf(7.7, 35.9, 58.2, 67.6, 97.8, 98.5)) assertFalse("$m", whole(m))
        assertFalse("began in the gap", whole(100.0, startS = 177))
        assertFalse("on air, behind the edge", whole(30.7, agoMin = 60))
    }

    @Test fun aMomentItWouldNotBeginAtIsAskedForEarlier() {
        val now = 5_000 * min
        for (ago in 95L..121L) assertEquals("$ago", now - 122 * min, TimeshiftRules.askFor(now - ago * min, now))
        for (ago in listOf(10L, 94L, 122L, 300L)) assertEquals("$ago", now - ago * min - 30_000, TimeshiftRules.askFor(now - ago * min, now))
    }
}
