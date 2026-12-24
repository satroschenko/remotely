package app.remotely.data.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ArchiveTapeTest {
    private val t0 = Instant.parse("2026-12-23T18:00:00Z").toEpochMilli()
    private fun run(from: Int, to: Int, step: Int = 6, name: String = "a") =
        (from until to step step).map { HlsSegment(t0 + it * 1000L, step * 1000L, "https://itv1/$name$it.ts") }
    private fun tape(minutes: Int = 10) = ArchiveTape(t0, t0 + minutes * 60_000L)
    private fun urls(p: String) = p.lines().filter { it.startsWith("http") }

    @Test fun beginsWithTheSegmentThatHoldsTheStart() {
        val tape = tape().apply { add(run(-15, 60), 0) }
        assertEquals(t0 - 3_000, tape.startMs)
    }

    @Test fun keepsTheBeginningWhenTheServersPlaylistSlides() {
        val tape = tape().apply { add(run(0, 60), 0); add(run(30, 90), 0) }
        assertEquals(t0, tape.startMs)
        assertEquals(t0 + 90_000, tape.endMs)
        assertEquals(15, urls(tape.playlist(closed = false)).size)
    }

    @Test fun answersOverlapWithoutRepeatsAndTheSeamIsMarked() {
        val p = tape().apply { add(run(0, 60), 0); add(run(30, 90, name = "b"), 1) }.playlist(closed = true)
        assertEquals(15, urls(p).size)
        assertEquals(1, Regex("#EXT-X-DISCONTINUITY").findAll(p).count())
        assertTrue(p.indexOf("DISCONTINUITY") in p.indexOf("a54.ts")..p.indexOf("b60.ts"))
    }

    @Test fun stopsAtAHoleAndAtTheProgrammeEnd() {
        assertEquals(t0 + 60_000, tape().apply { add(run(0, 60) + run(120, 180), 0) }.endMs)
        val whole = tape(minutes = 1).apply { add(run(0, 600), 0) }
        assertEquals(t0 + 60_000, whole.endMs)
        assertTrue(whole.isComplete)
    }

    @Test fun onlyAClosedPlaylistEnds() {
        val tape = tape().apply { add(run(0, 60), 0) }
        assertFalse(tape.isComplete)
        assertFalse("ENDLIST" in tape.playlist(closed = false))
        assertTrue("ENDLIST" in tape.playlist(closed = true))
    }

    @Test fun readsZalasPlaylists() {
        val media = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-MEDIA-SEQUENCE:75841
            #EXT-X-PROGRAM-DATE-TIME:2026-12-23T18:02:53.765Z
            #EXTINF:6.000,
            seg-1-f1-v1-a1.ts?a=1&b=2
            #EXTINF:5.999,
            seg-2-f1-v1-a1.ts?a=1
        """.trimIndent()
        val s = HlsPlaylist.segments(media, "https://itv1:6430/x/ch1/sec-f1.m3u8?t=1")
        assertEquals(HlsSegment(t0 + 173_765, 6_000, "https://itv1:6430/x/ch1/seg-1-f1-v1-a1.ts?a=1&b=2"), s[0])
        assertEquals(t0 + 179_765, s[1].startMs)
        val master = HlsPlaylist.master(
            "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",LANGUAGE=\"en\",URI=\"snd.m3u8?x\"\n#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"a\"\nsec-f1.m3u8?t\n",
            "https://itv1:6430/x/ch1/index.m3u8?q",
        )!!
        assertEquals("https://itv1:6430/x/ch1/sec-f1.m3u8?t", master.variants.single().url)
        assertTrue(HlsPlaylist.rename(master.sounds.single(), "s0.m3u8").endsWith("URI=\"s0.m3u8\""))
        assertNull(HlsPlaylist.master("<html/>", "https://itv1/x"))
    }
}
