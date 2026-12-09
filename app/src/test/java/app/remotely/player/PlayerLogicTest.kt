package app.remotely.player

import app.remotely.core.ZalaTime
import app.remotely.data.api.Programme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogTest {
    @Test fun bufferingTooLong() {
        val w = Watchdog(12_000)
        assertFalse(w.tick(0, EngineState.BUFFERING, true, 0))
        assertFalse(w.tick(12_000, EngineState.BUFFERING, true, 0))
        assertTrue(w.tick(12_001, EngineState.BUFFERING, true, 0))
    }

    @Test fun frozenWhileReady() {
        val w = Watchdog(12_000)
        assertFalse(w.tick(0, EngineState.READY, true, 5))
        assertFalse(w.tick(10_000, EngineState.READY, true, 6))
        assertFalse(w.tick(22_000, EngineState.READY, true, 6))
        assertTrue(w.tick(22_001, EngineState.READY, true, 6))
    }

    @Test fun pausedNeverStalls() {
        val w = Watchdog(12_000)
        assertFalse(w.tick(0, EngineState.READY, false, 1))
        assertFalse(w.tick(60_000, EngineState.READY, false, 1))
    }
}

class SeekAccumulatorTest {
    @Test fun tapsAccumulateAndSettle() {
        val s = SeekAccumulator()
        s.press(+1, big = false, isRepeat = false, now = 0)
        s.press(+1, big = false, isRepeat = false, now = 300)
        s.press(-1, big = true, isRepeat = false, now = 500)
        assertEquals(20_000L - 300_000L, s.pendingMs)
        assertNull(s.takeIfSettled(1_000))
        assertEquals(-280_000L, s.takeIfSettled(1_300))
        assertNull(s.takeIfSettled(5_000))
    }

    @Test fun holdAccelerates() {
        val s = SeekAccumulator()
        s.press(+1, false, false, 0) // 10s: a single press is a small step
        s.press(+1, false, true, 100) // throttled
        s.press(+1, false, true, 300) // 30s (held < 2s)
        s.press(+1, false, true, 2_500) // 60s
        s.press(+1, false, true, 4_500) // 5min
        assertEquals(10_000L + 30_000 + 60_000 + 300_000, s.pendingMs)
    }
}

class ArchiveTimelineTest {
    private fun t(s: String) = ZalaTime.parseMinsk("2026.10.$s")!!
    private fun p(code: String, a: String, b: String) = Programme(code, "c", code, "", "", t(a), t(b), true)

    private val a = p("A", "15 18:00:00", "15 19:00:00")
    private val b = p("B", "15 19:00:00", "15 20:00:00")
    private val c = p("C", "15 20:30:00", "15 21:00:00") // gap 20:00-20:30
    private val d = p("D", "15 21:00:00", "15 23:00:00") // on air at 22:00
    private val now = t("15 22:00:00")
    private val tl = ArchiveTimeline(listOf(d, b, a, c), now, 48 * 3600_000L)

    @Test fun goingOnAfterAPauseLandsInsideTheProgramme() =
        assertEquals(TimelinePoint.InProgramme(d, 50 * 60_000L), tl.playableFrom(t("15 21:50:00")))

    @Test fun goingOnFromAProgrammeWhoseStartTheArchiveLostTakesTheNextOne() {
        // The archive keeps 90 minutes: back to 20:30; B (19:00) lost its start, C from 20:30 is whole.
        val short = ArchiveTimeline(listOf(a, b, c, d), now, 90 * 60_000L)
        assertEquals(TimelinePoint.InProgramme(c, 0), short.playableFrom(t("15 19:50:00")))
        val shorter = ArchiveTimeline(listOf(a, b, c, d), now, 80 * 60_000L)
        // Back to 20:40: C lost its start, D from 21:00.
        assertEquals(TimelinePoint.InProgramme(d, 0), shorter.playableFrom(t("15 20:45:00")))
    }

    @Test fun resolvesInsideProgramme() =
        assertEquals(TimelinePoint.InProgramme(b, 47 * 60_000L), tl.resolve(t("15 19:47:00")))

    @Test fun crossesBackIntoPrevious() {
        // At B+2min, seek back 5 min → A at 57 min.
        val target = b.startMs + 2 * 60_000 - 5 * 60_000
        assertEquals(TimelinePoint.InProgramme(a, 57 * 60_000L), tl.resolve(target))
    }

    @Test fun gapJumpsToNextStart() = assertEquals(TimelinePoint.InProgramme(c, 0), tl.resolve(t("15 20:10:00")))

    @Test fun stepsToTheNeighbouringProgrammes() {
        assertEquals(a, tl.previous(b))
        assertEquals(b, tl.previous(c)) // across the gap
        assertEquals(c, tl.next(b))
        assertEquals(d, tl.next(c)) // on air: plays from its start
    }

    @Test fun nextFollowsAcrossASmallOverlapInTheGuide() {
        val x = p("X", "15 18:00:00", "15 19:00:30")
        val y = p("Y", "15 19:00:00", "15 20:00:00")
        assertEquals(y, ArchiveTimeline(listOf(x, y), now, 48 * 3600_000L).next(x))
    }

    @Test fun noStepPastTheEnds() {
        assertEquals(null, tl.previous(a))
        assertEquals(null, tl.next(d))
        // Older than the archive keeps: no previous.
        val shallow = ArchiveTimeline(listOf(a, b), now, 3 * 3600_000L + 30 * 60_000L)
        assertEquals(null, shallow.previous(b))
    }

    @Test fun nearNowIsLive() {
        assertEquals(TimelinePoint.Live, tl.resolve(now - 10_000))
        assertEquals(TimelinePoint.Live, tl.resolve(now + 3600_000))
    }

    @Test fun clampsToArchiveWindow() {
        val r = ArchiveTimeline(listOf(p("OLD", "13 21:00:00", "13 23:00:00")), now, 48 * 3600_000L).resolve(t("13 19:00:00"))
        assertEquals(TimelinePoint.InProgramme(p("OLD", "13 21:00:00", "13 23:00:00"), 60 * 60_000L), r)
    }

    @Test fun endedGoesToNextOrContinuesStartOver() {
        assertEquals(TimelinePoint.InProgramme(b, 0), tl.onEnded(a, 3600_000, a.endMs))
        // Start-over of D opened at 21:40 ran to its end → reload D at same position.
        assertEquals(TimelinePoint.InProgramme(d, 40 * 60_000L), tl.onEnded(d, 40 * 60_000L, t("15 21:40:00")))
        // Caught up with now → live.
        assertEquals(TimelinePoint.Live, tl.onEnded(d, 59 * 60_000L + 50_000, now))
    }

    @Test fun startOverThatBrokeOffGoesLiveInsteadOfLooping() {
        // Recording of D stops at 21:09:40 on the server. Opened at 21:10 it ran out at the end of what there was: reload.
        val cut = 9 * 60_000L + 40_000
        assertEquals(TimelinePoint.InProgramme(d, cut), tl.onEnded(d, cut, t("15 21:10:00")))
        // The reload made at 22:00 still ends at 21:09:40: broken, go live.
        assertEquals(TimelinePoint.Live, tl.onEnded(d, cut, now))
    }

    /** Watched 20 min behind: the server's edge lagged 90 s behind the moment the recording was asked for. */
    @Test fun laggingEdgeOfAnOldRecordingReloadsInsteadOfGoingLive() {
        val openedAt = t("15 21:30:00")
        val played = 28 * 60_000L + 30_000 // ends at 21:28:30
        assertTrue(tl.ranOut(d, played, openedAt))
        assertEquals(TimelinePoint.InProgramme(d, played), tl.onEnded(d, played, openedAt))
        // Asked for just now and still that short: broken, live.
        assertFalse(tl.ranOut(d, played, now - 30_000))
    }

    /** «Поле чудес» 19:10–20:30 opened «С начала» at 20:03, watched from the start: at 20:03 in it the programme is over. */
    @Test fun startOverOutlivingTheProgrammeReloadsInsteadOfCallingItACut() {
        val show = p("S", "15 19:10:00", "15 20:30:00")
        val later = p("N", "15 20:30:00", "15 21:00:00")
        val clock = t("15 20:56:00")
        val tl = ArchiveTimeline(listOf(show, later), clock, 48 * 3600_000L)
        val played = 53 * 60_000L
        val openedAt = t("15 20:03:00")
        assertTrue(tl.ranOut(show, played, openedAt))
        assertEquals(TimelinePoint.InProgramme(show, played), tl.onEnded(show, played, openedAt))
        // Opened after the end: the whole programme was asked for, so ending at 66 % is a real break.
        assertFalse(tl.ranOut(show, played, show.endMs))
        assertEquals(TimelinePoint.InProgramme(later, 0), tl.onEnded(show, played, show.endMs))
    }
}
