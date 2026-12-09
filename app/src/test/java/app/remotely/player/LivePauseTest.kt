package app.remotely.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Picture times as on Zala: the picture runs ~40 s behind the clock, the live stream keeps the last 60 s,
 * the player stands ~55 s into that window.
 */
class LivePauseTest {
    private val now = 1_000_000L
    private val picture = now - 40_000
    private val windowPos = 55_000L

    private fun paused() = LivePause().apply { pause(now, picture, windowPos) }

    @Test fun shortPauseResumesFromBuffer() {
        assertEquals(LiveResume.FromBuffer, paused().resume(now + 20_000, hasArchive = true))
    }

    @Test fun pauseLongerThanTheWindowGoesToArchiveAtThePicture() {
        // The window slides on while standing: after 50 s only 5 s of it are left before the picture, under the margin.
        assertEquals(LiveResume.FromArchive(picture), paused().resume(now + 50_000, hasArchive = true))
    }

    @Test fun rewindInsideTheWindowSeeksInTheLiveStream() {
        val p = paused()
        assertTrue(p.rewind(0))
        assertEquals(30_000, p.rewindMs)
        assertEquals(LiveResume.InLive(25_000), p.resume(now, hasArchive = true))
    }

    @Test fun rewindInsideTheWindowAccountsForTheWait() {
        val p = paused()
        p.rewind(0)
        // 10 s later the window has moved 10 s on: the same moment is 10 s nearer its start.
        assertEquals(LiveResume.InLive(15_000), p.resume(now + 10_000, hasArchive = true))
    }

    @Test fun rewindPastTheWindowGoesToArchive() {
        val p = paused()
        p.rewind(0)
        p.rewind(0)
        assertEquals(LiveResume.FromArchive(picture - 60_000), p.resume(now, hasArchive = true))
    }

    @Test fun unknownPictureTimeFallsBackToTheClock() {
        val p = LivePause().apply { pause(now, null, 0) }
        assertEquals(LiveResume.FromBuffer, p.resume(now + 29_999, hasArchive = true))
        val q = LivePause().apply { pause(now, null, 0) }
        assertEquals(LiveResume.FromArchive(now), q.resume(now + 30_000, hasArchive = true))
    }

    @Test fun noArchiveGoesLive() {
        val p = paused()
        assertFalse(p.rewind(null))
        assertEquals(0, p.rewindMs)
        assertEquals(LiveResume.Live, p.resume(now + 120_000, hasArchive = false))
    }

    @Test fun rewindStopsAtArchiveDepth() {
        val p = paused()
        repeat(3) { p.rewind(picture - 50_000) }
        assertEquals(50_000, p.rewindMs)
        assertEquals(LiveResume.FromArchive(picture - 50_000), p.resume(now, hasArchive = true))
    }

    @Test fun resetForgetsEverything() {
        val p = paused()
        p.rewind(0)
        p.reset()
        assertNull(p.pausedAtMs)
        assertEquals(0, p.rewindMs)
    }

    @Test fun resumeForgetsThePause() {
        val p = paused()
        p.resume(now + 1, hasArchive = true)
        assertNull(p.pausedAtMs)
    }

    @Test fun rewindWithoutPauseDoesNothing() {
        assertFalse(LivePause().rewind(0))
    }

    @Test fun previewTellsWhereGoingOnWouldLandAndKeepsThePause() {
        val p = paused()
        p.rewind(0)
        assertEquals(LiveResume.InLive(25_000), p.preview(now))
        p.rewind(0)
        assertEquals(LiveResume.FromArchive(picture - 60_000), p.preview(now))
        assertEquals(picture, p.pausedAtMs)
        assertEquals(60_000, p.rewindMs)
    }

    @Test fun previewWithoutRewindStaysInTheBuffer() {
        assertEquals(LiveResume.FromBuffer, paused().preview(now))
    }
}
