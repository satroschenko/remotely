package app.remotely.data.repo

import app.remotely.core.Clock
import app.remotely.core.EventLog
import app.remotely.data.api.Channel
import app.remotely.data.api.Fixtures
import app.remotely.data.api.MemoryCookieJar
import app.remotely.data.api.Programme
import app.remotely.data.api.Session
import app.remotely.data.api.ArchiveUnavailableException
import app.remotely.data.api.ZalaApi
import app.remotely.data.api.zalaHttpClient
import app.remotely.data.session.SessionManager
import app.remotely.data.store.Credentials
import app.remotely.data.store.CredentialsSource
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64

/**
 * Zala's timeshift stream plays some 6 s of sound twice (ОНТ, checked 23.12.2026), its recording of the same
 * programme does not: the recording is played whenever it is whole.
 */
class ArchiveSourceTest {
    private val server = MockWebServer()
    private val start = Instant.parse("2026-10-31T11:55:00Z").toEpochMilli()
    private val end = Instant.parse("2026-10-31T14:00:00Z").toEpochMilli()
    private var nowMs = end + 3_600_000L
    /** Lengths the servers give for the recording, one per question; the last one repeats. */
    private var recordings = listOf("PT7500.000S")
    private var authorised = true
    private var timeshiftWorks = true
    private val asked = AtomicInteger()
    private val shiftedAsked = AtomicInteger()

    private fun res(name: String) = javaClass.getResource("/archive/$name")!!.readText()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val ok = { body: String -> MockResponse().setBody(body) }
                return when {
                    url.encodedPath.endsWith("/get_authTvodresult.jsp") -> ok(if (authorised) Fixtures.TVOD_AUTH_OK else Fixtures.TVOD_AUTH_LOCKED)
                    url.encodedPath.endsWith("/channel_tvod_play.jsp") -> ok("""<script>var tvodPlayUrl = "${server.url("/tvod/manifest.mpd")}";</script>""")
                    url.encodedPath.endsWith("/sdk_getbatchtvplayurl.jsp") -> {
                        val live = server.url("/live/manifest.mpd?virtualDomain=x.live_hls.zte.com")
                        ok("""{"errormsg":"","returncode":"0","data":[{"playurl":"$live","httpsplayurl":"$live"}]}""")
                    }
                    url.encodedPath == "/tvod/manifest.mpd" -> {
                        val length = recordings[minOf(asked.getAndIncrement(), recordings.size - 1)]
                        ok(res("tvod_short.mpd").replace("PT702.000S", length))
                    }
                    url.encodedPath == "/live/manifest.mpd" && timeshiftWorks -> {
                        shiftedAsked.incrementAndGet()
                        ok(res(if (url.queryParameter("playseek") == "20261031115500-") "tstv1.mpd" else "tstv2_overlap.mpd"))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun open(): ArchiveStream = runBlocking {
        val clock = Clock { nowMs }
        val log = EventLog(clock)
        val jar = MemoryCookieJar()
        val api = ZalaApi(zalaHttpClient(jar), jar)
        val base = server.url("/").toString().trimEnd('/')
        val session = SessionManager(
            { _, _ -> Session(base, "$base/frame", "T", Long.MAX_VALUE) },
            object : CredentialsSource {
                override suspend fun load() = Credentials("u", "p")
                override suspend fun save(c: Credentials) = Unit
                override suspend fun clear() = Unit
            },
            clock, log,
        )
        val channel = Channel("c1", "ОНТ", 2, "3", "0803", "1", null, true)
        PlaybackRepository(session, api, clock, log).archiveUrl(channel, Programme("P", "c1", "T", "", "", start, end, true))
    }

    private fun manifest(s: ArchiveStream) = String(Base64.decode(s.url.substringAfter(',')), Charsets.UTF_8)

    @Test fun wholeRecordingIsPlayedAndTimeshiftIsNotAsked() {
        assertTrue(manifest(open()).contains("/tvod/</BaseURL>"))
        assertEquals(1, asked.get())
        assertEquals(0, shiftedAsked.get())
    }

    @Test fun cutRecordingIsAskedForAgain() {
        recordings = listOf("PT702.000S", "PT7500.000S")
        assertTrue(manifest(open()).contains("/tvod/</BaseURL>"))
        assertEquals(2, asked.get())
        assertEquals(0, shiftedAsked.get())
    }

    @Test fun recordingCutEverywhereGivesWayToTimeshift() {
        recordings = listOf("PT702.000S")
        val mpd = manifest(open())
        assertTrue(mpd.contains("/live/</BaseURL>"))
        assertEquals(end - start, ArchiveManifest.durationMs(mpd))
    }

    @Test fun longestCutRecordingIsPlayedWhenTimeshiftFails() {
        recordings = listOf("PT1416.000S", "PT702.000S")
        timeshiftWorks = false
        assertEquals(1_416_000L, ArchiveManifest.durationMs(manifest(open())))
    }

    @Test fun refusedRecordingStillTriesTimeshift() {
        authorised = false
        assertTrue(manifest(open()).contains("/live/</BaseURL>"))
    }

    @Test fun refusalIsReportedWhenNothingPlays() {
        authorised = false
        timeshiftWorks = false
        assertEquals("98", assertThrows(ArchiveUnavailableException::class.java) { open() }.code)
    }

    @Test fun programmeOnAirStillGrows() {
        nowMs = start + 20 * 60_000L
        assertTrue(open().growing)
    }
}
