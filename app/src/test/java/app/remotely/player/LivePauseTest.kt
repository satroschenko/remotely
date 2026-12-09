package app.remotely.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePauseTest {
    @Test fun shortPauseResumesFromBuffer() {
        val p = LivePause()
        p.pause(0)
        assertEquals(LiveResume.FromBuffer, p.resume(29_999, hasArchive = true))
    }

    @Test fun longPauseResumesFromArchive() {
        val p = LivePause()
        p.pause(0)
        assertEquals(LiveResume.FromArchive(0), p.resume(30_000, hasArchive = true))
    }

    @Test fun rewindAddsThirtySeconds() {
        val p = LivePause()
        p.pause(100_000)
        assertTrue(p.rewind(0))
        assertTrue(p.rewind(0))
        assertEquals(60_000, p.rewindMs)
        assertEquals(LiveResume.FromArchive(40_000), p.resume(100_001, hasArchive = true))
    }

    @Test fun rewindAlwaysGoesToArchive() {
        val p = LivePause()
        p.pause(100_000)
        p.rewind(0)
        assertEquals(LiveResume.FromArchive(70_000), p.resume(100_001, hasArchive = true))
    }

    @Test fun noArchiveGoesLive() {
        val p = LivePause()
        p.pause(0)
        assertFalse(p.rewind(null))
        assertEquals(0, p.rewindMs)
        assertEquals(LiveResume.Live, p.resume(60_000, hasArchive = false))
    }

    @Test fun rewindStopsAtArchiveDepth() {
        val p = LivePause()
        p.pause(100_000)
        repeat(3) { p.rewind(80_000) }
        assertEquals(20_000, p.rewindMs)
        assertEquals(LiveResume.FromArchive(80_000), p.resume(100_001, hasArchive = true))
    }

    @Test fun resetForgetsEverything() {
        val p = LivePause()
        p.pause(100_000)
        p.rewind(0)
        p.reset()
        assertNull(p.pausedAtMs)
        assertEquals(0, p.rewindMs)
    }

    @Test fun resumeForgetsThePause() {
        val p = LivePause()
        p.pause(0)
        p.resume(1, hasArchive = true)
        assertNull(p.pausedAtMs)
    }

    @Test fun rewindWithoutPauseDoesNothing() {
        assertFalse(LivePause().rewind(0))
    }
}
