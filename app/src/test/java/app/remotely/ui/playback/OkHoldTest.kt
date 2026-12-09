package app.remotely.ui.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OkHoldTest {
    @Test fun shortPressIsShort() {
        val k = OkHold()
        assertNull(k.down(repeat = false))
        assertEquals(OkAction.SHORT, k.up())
    }

    @Test fun holdFiresOnce() {
        val k = OkHold()
        assertNull(k.down(repeat = false))
        assertEquals(OkAction.HOLD, k.down(repeat = true))
        assertNull(k.down(repeat = true))
    }

    @Test fun holdThenReleaseDoesNothing() {
        val k = OkHold()
        k.down(repeat = false)
        k.down(repeat = true)
        assertNull(k.up())
    }

    @Test fun upWithoutDownIgnored() {
        assertNull(OkHold().up())
    }

    @Test fun nextPressAfterHoldIsShortAgain() {
        val k = OkHold()
        k.down(repeat = false)
        k.down(repeat = true)
        k.up()
        k.down(repeat = false)
        assertEquals(OkAction.SHORT, k.up())
    }
}
