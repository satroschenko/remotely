package app.remotely.data.subtitles

import app.remotely.core.Clock
import app.remotely.data.archive.TimeshiftAddress
import app.remotely.player.SubtitleFollower
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Instant

/** Shaped like Zala's answers for ТВ 1000, 23.12.2026. */
@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveSubtitlesTest {
    private val zero = Instant.parse("2017-02-22T16:00:00Z").toEpochMilli()
    private val first = 310_253_385_000L // 86181:29:45 of the stream
    private val moment = zero + first

    private val document = """<tt xmlns="http://www.w3.org/ns/ttml" xml:lang="rus_888"><head><layout/></head><body><div>
        <p region="r0" begin="086181:29:45.473" end="086181:29:46.990">-Алло!<br/>-Алло, Дрисс!
            Что вы делаете?</p><p begin="086181:29:47.396" end="086181:29:47.470"></p>
        <p begin="086181:29:47.693" end="086181:29:49.136"><span>Не отрываю?</span></p></div></body></tt>"""

    private fun box(type: String, body: ByteArray) =
        ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
    private val segment = box("moof", ByteArray(20)) + box("mdat", document.toByteArray())

    private fun mpd(text: Boolean = true) = """<MPD availabilityStartTime="2017-02-22T16:00:00Z" type="dynamic"><Period>
        <AdaptationSet contentType="video"><SegmentTemplate timescale="1000" media="v-${'$'}Time${'$'}.m4s"><SegmentTimeline><S t="$first" d="10000"/></SegmentTimeline></SegmentTemplate><Representation id="f1-v1"/></AdaptationSet>
        ${if (text) """<AdaptationSet contentType="text" lang="ru"><SegmentTemplate timescale="1000" media="fragment-${'$'}Time${'$'}-${'$'}RepresentationID${'$'}.m4s?a=1&amp;b=2"><SegmentTimeline><S t="$first" d="10000" r="2"/></SegmentTimeline></SegmentTemplate><Representation id="f1-t1-x3" codecs="stpp"/></AdaptationSet>""" else ""}
        </Period></MPD>"""

    private var manifests = 0
    private val pieces = mutableListOf<String>()
    private fun subtitles(text: Boolean = true) = ArchiveSubtitles(
        { TimeshiftAddress.of("https://itv1:6430/ch/manifest.mpd?d=live_hls.zte.com")!! },
        Clock { moment + 60_000 },
        { url -> manifests++; url to mpd(text) },
        { url -> pieces += url; segment },
    )

    @Test fun readsTheDocument() {
        val cues = Ttml.cues(segment)
        assertEquals(listOf("-Алло!\n-Алло, Дрисс! Что вы делаете?", "Не отрываю?"), cues.map { it.text })
        assertEquals(first + 473, cues[0].startMs)
        assertEquals(first + 1_990, cues[0].endMs)
        assertTrue(Ttml.cues("junk".toByteArray()).isEmpty())
        assertTrue(Ttml.cues(box("mdat", "<tt".toByteArray())).isEmpty())
    }

    @Test fun findsTheSegmentOfAMoment() {
        val track = TextTrack.of(mpd(), "https://itv1:6430/ch/manifest.mpd?q")!!
        assertEquals("https://itv1:6430/ch/fragment-${first + 10_000}-f1-t1-x3.m4s?a=1&b=2", track.segmentAt(moment + 12_000)!!.url)
        assertNull(track.segmentAt(moment + 30_000))
        assertNull(TextTrack.of(mpd(text = false), "https://itv1/x"))
        assertNull(TextTrack.of("<html>", "https://itv1/x"))
    }

    @Test fun textFollowsTheBroadcastAndEachPieceIsAskedForOnce() = runTest {
        val s = subtitles()
        assertEquals("", s.textAt(moment + 100))
        assertEquals("-Алло!\n-Алло, Дрисс! Что вы делаете?", s.textAt(moment + 500))
        assertEquals("", s.textAt(moment + 2_100))
        assertEquals("Не отрываю?", s.textAt(moment + 3_000))
        assertEquals(1, manifests)
        assertEquals(1, pieces.size)
    }

    @Test fun aMomentWithoutTextIsNotAskedForAtEveryStep() = runTest {
        val s = subtitles()
        for (step in 0..50) assertEquals("", s.textAt(moment + 60_000 + step * 100))
        assertEquals(1, manifests)
    }

    @Test fun aServerThatLostAPartOfTheBroadcastIsNotRead() = runTest {
        var asked = 0
        val s = ArchiveSubtitles(
            { TimeshiftAddress.of("https://itv${asked++}/ch/manifest.mpd?d=live_hls.zte.com")!! },
            Clock { moment + 110_000 },
            { url -> url to if ("itv0" in url) mpd().replace("r=\"2\"", "r=\"0\"") else mpd() },
            { url -> pieces += url; segment },
        )
        s.textAt(moment + 500)
        assertTrue(pieces.single().startsWith("https://itv1/"))
    }

    @Test fun channelWithoutSubtitlesHasNone() = runTest { assertFalse(subtitles(text = false).exist(moment)) }

    @Test fun followerShowsThemWhenOnAndClearsWhenOff() = runTest {
        var picture: Long? = null
        var exist = false
        var text = ""
        val f = SubtitleFollower(backgroundScope, { picture }, { exist = true }, { text = it })
        f.follow(subtitles())
        advanceTimeBy(1_000)
        assertFalse(exist)
        picture = moment + 500
        advanceTimeBy(1_000)
        assertTrue("offered while off", exist)
        assertEquals("", text)
        f.enabled = true
        advanceTimeBy(1_000)
        assertEquals("-Алло!\n-Алло, Дрисс! Что вы делаете?", text)
        f.enabled = false
        assertEquals("", text)
    }

    @Test fun followerComesBackAfterTheNetworkDoes() = runTest {
        var down = true
        var text = ""
        val s = ArchiveSubtitles({ TimeshiftAddress.of("https://itv1/ch/manifest.mpd?d=live_hls.zte.com")!! },
        Clock { moment + 60_000 },
            { url -> if (down) throw IOException("net"); url to mpd() }, { segment })
        SubtitleFollower(backgroundScope, { moment + 500 }, {}, { text = it }).apply { enabled = true; follow(s) }
        advanceTimeBy(3_000)
        assertEquals("", text)
        down = false
        advanceTimeBy(6_000)
        assertTrue(text.startsWith("-Алло!"))
    }
}
