package app.remotely.data.repo

import app.remotely.data.api.Programme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrowingStreamTest {
    private val min = 60_000L
    private fun p(startMin: Long, endMin: Long) = Programme("P", "c1", "T", "", "", startMin * min, endMin * min, true)

    @Test fun programmeOnAirThatBeganLatelyGrows() {
        assertTrue(PlaybackRepository.growing(p(0, 60), nowMs = 20 * min))
        assertTrue(PlaybackRepository.growing(p(0, 180), nowMs = 94 * min))
    }

    @Test fun programmeOverDoesNotGrow() {
        assertFalse(PlaybackRepository.growing(p(0, 60), nowMs = 60 * min))
    }

    @Test fun programmeOnAirTooLongForOneAnswerIsPutTogether() {
        // One timeshift answer holds about 100 minutes from the moment asked for.
        assertFalse(PlaybackRepository.growing(p(0, 180), nowMs = 95 * min))
    }
}
