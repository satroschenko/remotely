package app.remotely.data.archive

import app.remotely.core.Clock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** A server like Zala's: some 100 minutes from the moment asked, sliding on air, its edge 20 s behind the clock. */
private class FakeTimeshift(var nowMs: Long) : TextLoader {
    val asked = mutableListOf<String>()
    var late = 12_000L
    /** How much one answer holds: 100 minutes, on some channels 90. */
    var holds = 6_000_000L
    /** Each address leads to the next group of servers. A group may have lost what is between these moments. */
    var groups = 0
    var hole: (Int) -> LongRange? = { null }
    var broken: (Long) -> Boolean = { false }

    override suspend fun load(url: String): Pair<String, String> {
        asked += url
        val from = if ("playseek=" in url) playseek(url) else url.substringAfter("at=").substringBefore('&').toLong()
        val group = url.substringAfter("g=").substringBefore('&').toInt()
        if (broken(from)) throw IOException("HTTP 404")
        if ("index" in url) return url to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360\nq0.m3u8?at=$from&g=$group\n#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1280x720\nq1.m3u8?at=$from&g=$group\n"
        val slid = if (from + holds > nowMs) nowMs - firstAsked.getOrPut(from) { nowMs } else 0
        // Zala's own oddity: from a moment 100 to 120 minutes ago it gives the latest 100 minutes.
        val start = if (nowMs - from in 100 * 60_000L until 120 * 60_000L) nowMs - 100 * 60_000L else from + slid
        val first = Math.floorDiv(start + late, 6_000L) * 6_000
        val gap = hole(group)
        val last = minOf(start + holds, nowMs - 20_000)
        return url to buildString {
            appendLine("#EXTM3U")
            // What is left is closed up and dated as if nothing were missing; the names tell what is really there.
            (first until last - 6_000 step 6_000).filter { gap == null || it !in gap }.forEachIndexed { i, t ->
                appendLine("#EXT-X-PROGRAM-DATE-TIME:${Instant.ofEpochMilli(first + i * 6_000L)}\n#EXTINF:6.000,\nseg-$t.ts?w=$from")
            }
        }
    }

    private fun playseek(url: String) =
        LocalDateTime.parse(url.substringAfter("playseek=").removeSuffix("-"), DateTimeFormatter.ofPattern("yyyyMMddHHmmss")).toInstant(ZoneOffset.UTC).toEpochMilli()

    /** An answer slides from the moment it was first asked for. */
    private val firstAsked = mutableMapOf<Long, Long>()
}

class HlsArchiveTest {
    private val t0 = Instant.parse("2026-12-23T12:00:00Z").toEpochMilli()
    private val min = 60_000L
    private suspend fun open(s: FakeTimeshift, minutes: Long) =
        HlsArchive.open(t0, t0 + minutes * min, Clock { s.nowMs }, s) { TimeshiftAddress.of("https://itv1/ch/manifest.mpd?g=${s.groups++}&d=live_hls.zte.com")!! }
    private fun segments(p: String) = Regex("seg-(\\d+)").findAll(p).map { it.groupValues[1].toLong() }.toList()

    @Test fun pastProgrammeIsWholeFromItsStart() = runTest {
        val a = open(FakeTimeshift(t0 + 300 * min), 60)
        val p = a.playlist("quality1.m3u8")
        assertEquals(0L, a.missingStartMs)
        assertEquals(60 * min, a.heldMs)
        assertTrue("ENDLIST" in p)
        assertEquals(600, segments(p).size)
    }

    @Test fun masterNamesOurPlaylists() = runTest {
        val m = open(FakeTimeshift(t0 + 300 * min), 60).playlist(HlsArchive.MASTER)
        assertTrue("RESOLUTION=1280x720\nquality1.m3u8" in m)
        assertFalse("itv1" in m)
    }

    @Test fun longProgrammeIsPutTogetherWithoutRepeats() = runTest {
        val s = segments(open(FakeTimeshift(t0 + 600 * min), 250).playlist("quality0.m3u8"))
        assertEquals(2500, s.size)
        assertEquals(s.distinct().sorted(), s)
    }

    @Test fun longProgrammeIsWholeWhereAnAnswerHoldsLess() = runTest {
        val server = FakeTimeshift(t0 + 600 * min).apply { holds = 90 * min }
        assertEquals(120 * min, open(server, 120).heldMs)
    }

    @Test fun onAirItGoesOnAfterALongTimeWithoutNetwork() = runTest {
        val server = FakeTimeshift(t0 + 5 * min)
        val a = open(server, 60)
        val before = segments(a.playlist("quality0.m3u8")).size
        server.nowMs += 30 * min // the playlist asked for at the start has slid as far
        val s = segments(a.playlist("quality0.m3u8"))
        assertTrue(s.size > before + 250)
        assertEquals((s.first()..s.last() step 6_000).toList(), s)
    }

    @Test fun onAirItGrowsWhenOpenedWhereAWindowBegins() = runTest {
        val server = FakeTimeshift(t0 + 80 * min + 10_000)
        val a = open(server, 120)
        val before = segments(a.playlist("quality0.m3u8"))
        repeat(12) {
            server.nowMs += 10_000
            a.playlist("quality0.m3u8")
        }
        val after = segments(a.playlist("quality0.m3u8"))
        assertTrue("${before.size} -> ${after.size}", after.last() >= before.last() + 100_000)
        assertEquals((after.first()..after.last() step 6_000).toList(), after)
    }

    @Test fun onAirItGrowsKeepsItsStartAndEndsWithTheProgramme() = runTest {
        val server = FakeTimeshift(t0 + 20 * min)
        val a = open(server, 60)
        assertFalse("ENDLIST" in a.playlist("quality0.m3u8"))
        while (server.nowMs < t0 + 62 * min) {
            server.nowMs += min
            a.playlist("quality0.m3u8")
        }
        val p = a.playlist("quality0.m3u8")
        assertTrue("ENDLIST" in p)
        assertEquals(600, segments(p).size)
        val asked = server.asked.size
        a.playlist("quality0.m3u8")
        assertEquals("a whole programme is not asked again", asked, server.asked.size)
    }

    @Test fun programmeKeepsItsStartWhateverItsAge() = runTest {
        for (age in 90L..130L) {
            val a = open(FakeTimeshift(t0 + age * min), 180)
            assertEquals("$age min ago", 0L, a.missingStartMs)
            assertTrue("$age min ago", a.heldMs >= age * min - min)
        }
    }

    @Test fun pastProgrammeIsWholeWhateverItsAge() = runTest {
        for (age in 95L..320L step 5) assertEquals("$age min ago", 90 * min, open(FakeTimeshift(t0 + age * min), 90).heldMs)
        for (age in 205L..320L step 5) assertEquals("$age min ago", 200 * min, open(FakeTimeshift(t0 + age * min).apply { holds = 90 * min }, 200).heldMs)
    }

    @Test fun aServerThatLostAPartIsLeftForAnother() = runTest {
        val server = FakeTimeshift(t0 + 600 * min).apply { hole = { n -> if (n < 4) t0 + 30 * min..t0 + 33 * min else null } }
        val a = open(server, 120)
        assertEquals(120 * min, a.heldMs)
        assertTrue(a.rejectedAnswers > 0)
        val s = segments(a.playlist("quality0.m3u8"))
        assertEquals((s.first()..s.last() step 6_000).toList(), s)
    }

    @Test fun whatEveryServerLostIsNotAskedForWithoutEnd() = runTest {
        val server = FakeTimeshift(t0 + 600 * min).apply { hole = { t0 + 30 * min..t0 + 33 * min } }
        assertEquals(60 * min, open(server, 60).heldMs)
        assertEquals(2 * TimeshiftRules.TRIES, server.asked.size)
    }

    @Test fun onAirItLeavesAServerThatHasStopped() = runTest {
        val server = FakeTimeshift(t0 + 20 * min).apply { hole = { n -> if (n == 0) t0 + 25 * min..t0 + 900 * min else null } }
        val a = open(server, 60)
        while (server.nowMs < t0 + 40 * min) {
            server.nowMs += 10_000
            a.playlist("quality0.m3u8")
        }
        val s = segments(a.playlist("quality0.m3u8"))
        assertTrue(s.last() > t0 + 38 * min)
        assertEquals((s.first()..s.last() step 6_000).toList(), s)
    }

    @Test fun anotherQualityWantedLateHasTheSameStart() = runTest {
        val server = FakeTimeshift(t0 + 60 * min)
        val a = open(server, 180)
        while (server.nowMs < t0 + 110 * min) {
            server.nowMs += min
            a.playlist("quality0.m3u8")
        }
        assertEquals(segments(a.playlist("quality0.m3u8")).first(), segments(a.playlist("quality1.m3u8")).first())
    }

    @Test fun answerWithoutTheStartIsSeen() = runTest {
        val server = FakeTimeshift(t0 + 300 * min).apply { late = 7 * min }
        assertTrue(open(server, 60).missingStartMs in 6 * min..7 * min)
    }

    @Test fun aFailedLaterWindowEndsTheProgrammeEarly() = runTest {
        val server = FakeTimeshift(t0 + 600 * min).apply { broken = { it > t0 + 100 * min } }
        assertTrue(open(server, 250).heldMs < 200 * min)
    }

    @Test fun nothingAtAllIsAnError() {
        val server = FakeTimeshift(t0 + 300 * min).apply { broken = { true } }
        assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { open(server, 60) } }
    }
}
