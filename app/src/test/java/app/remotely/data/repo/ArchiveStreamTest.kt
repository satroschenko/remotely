package app.remotely.data.repo

import app.remotely.core.Clock
import app.remotely.core.EventLog
import app.remotely.data.api.ArchiveUnavailableException
import app.remotely.data.api.Channel
import app.remotely.data.api.Fixtures
import app.remotely.data.api.MemoryCookieJar
import app.remotely.data.api.Programme
import app.remotely.data.api.Session
import app.remotely.data.api.ZalaApi
import app.remotely.data.api.zalaHttpClient
import app.remotely.data.archive.TimeshiftAddress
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/** Where a programme from the archive comes from. */
class ArchiveStreamTest {
    private val server = MockWebServer()
    private val start = Instant.parse("2026-10-31T11:55:00Z").toEpochMilli()
    private val end = start + 30 * 60_000L
    private var nowMs = end + 3_600_000L
    /** How much later than asked each timeshift answer begins; the last one repeats. Empty: no answer. */
    private var lateMs = listOf(12_000L)
    private var authorised = true
    private var timeshifts = 0

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val ok = { body: String -> MockResponse().setBody(body) }
                return when (url.pathSegments.last()) {
                    "get_authTvodresult.jsp" -> ok(if (authorised) Fixtures.TVOD_AUTH_OK else Fixtures.TVOD_AUTH_LOCKED)
                    "channel_tvod_play.jsp" -> ok("""<script>var tvodPlayUrl = "${server.url("/tvod/manifest.mpd")}";</script>""")
                    "sdk_getbatchtvplayurl.jsp" -> {
                        val live = server.url("/ch/manifest.mpd?virtualDomain=x.live_hls.zte.com")
                        ok("""{"errormsg":"","returncode":"0","data":[{"playurl":"$live","httpsplayurl":"$live"}]}""")
                    }
                    "index.m3u8" -> {
                        assertEquals("20261031115430-", url.queryParameter("playseek"))
                        if (lateMs.isEmpty()) return MockResponse().setResponseCode(404)
                        val late = lateMs[minOf(timeshifts++, lateMs.size - 1)]
                        ok("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360\nq.m3u8?late=$late\n")
                    }
                    "q.m3u8" -> ok(buildString {
                        appendLine("#EXTM3U")
                        for (t in start - 30_000 + url.queryParameter("late")!!.toLong() until start + 100 * 60_000L step 6_000)
                            appendLine("#EXT-X-PROGRAM-DATE-TIME:${Instant.ofEpochMilli(t)}\n#EXTINF:6.000,\ns$t.ts")
                    })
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
        val base = server.url("/").toString().trimEnd('/')
        val credentials = object : CredentialsSource {
            override suspend fun load() = Credentials("u", "p")
            override suspend fun save(c: Credentials) = Unit
            override suspend fun clear() = Unit
        }
        val session = SessionManager({ _, _ -> Session(base, "$base/frame", "T", Long.MAX_VALUE) }, credentials, clock, log)
        PlaybackRepository(session, ZalaApi(zalaHttpClient(jar), jar), clock, log)
            .archive(Channel("c1", "ОНТ", 2, "3", "0803", "1", null, true), Programme("P", "c1", "T", "", "", start, end, true))
    }

    private fun ArchiveStream.timeshift() = (link as StreamLink.Archive).archive

    @Test fun pastProgrammeIsTheTimeshift() {
        val s = open()
        assertFalse(s.grows)
        assertEquals(end - start, s.timeshift().heldMs)
        assertEquals(1, timeshifts)
    }

    @Test fun programmeOnAirGrows() {
        nowMs = start + 10 * 60_000L
        assertTrue(open().grows)
    }

    @Test fun answerWithoutTheStartIsAskedForAgain() {
        lateMs = listOf(400_000L, 12_000L)
        assertEquals(0L, open().timeshift().missingStartMs)
        assertEquals(2, timeshifts)
    }

    @Test fun recordingIsPlayedWhenTheTimeshiftDoesNotAnswer() {
        lateMs = emptyList()
        assertTrue((open().link as StreamLink.Dash).url.endsWith("/tvod/manifest.mpd"))
    }

    @Test fun refusalIsReportedWhenNothingPlays() {
        lateMs = emptyList()
        authorised = false
        assertEquals("98", assertThrows(ArchiveUnavailableException::class.java) { open() }.code)
    }

    @Test fun addressLikeTheOfficialClients() {
        val a = TimeshiftAddress.of("https://itv1:6430/x/manifest.mpd?A=1&virtualDomain=x.live_hls.zte.com&B=2")!!
        assertEquals("https://itv1:6430/x/index.m3u8?A=1&virtualDomain=x.tstv_hls.zte.com&B=2&playseek=20261031115500-", a.hlsFrom(start))
        assertNull(TimeshiftAddress.of("https://other/manifest.mpd"))
    }
}
