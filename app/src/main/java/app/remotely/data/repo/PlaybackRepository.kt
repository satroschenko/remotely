package app.remotely.data.repo

import app.remotely.core.Clock
import app.remotely.core.EventLog
import app.remotely.data.api.Channel
import app.remotely.data.api.Programme
import app.remotely.data.api.Session
import app.remotely.data.api.ZalaApi
import app.remotely.data.archive.HlsArchive
import app.remotely.data.archive.TimeshiftAddress
import app.remotely.data.session.SessionManager
import app.remotely.data.subtitles.ArchiveSubtitles
import java.io.IOException

/** What the player opens. */
sealed interface StreamLink {
    /** A DASH manifest: live TV, or Zala's recording of a programme. */
    data class Dash(val url: String) : StreamLink
    /** A programme from the channel's timeshift, with its subtitles apart. */
    data class Archive(val archive: HlsArchive, val subtitles: ArchiveSubtitles) : StreamLink
}

/** A programme's stream. [grows]: on air, more of it comes while it plays; otherwise it holds what there was when asked. */
data class ArchiveStream(val link: StreamLink, val grows: Boolean = false)

/** Source of fresh (single-use) streams. */
interface StreamSource {
    suspend fun live(ch: Channel): StreamLink
    suspend fun archive(ch: Channel, p: Programme): ArchiveStream
}

/**
 * Live TV is Zala's DASH. A programme from the archive is the channel's timeshift in HLS ([HlsArchive]): the same
 * timeshift in DASH plays some 6 s of sound twice (checked 23.12.2026), and Zala's recordings are sometimes cut
 * short, so a recording is taken only when the timeshift does not answer.
 */
class PlaybackRepository(
    private val session: SessionManager,
    private val api: ZalaApi,
    private val clock: Clock = Clock.System,
    private val log: EventLog? = null,
) : StreamSource {
    override suspend fun live(ch: Channel): StreamLink = session.withSession { StreamLink.Dash(api.liveUrl(it, ch)) }

    override suspend fun archive(ch: Channel, p: Programme): ArchiveStream = session.withSession { s ->
        val archive = timeshift(ch, p)
        if (archive != null) {
            ArchiveStream(archive, grows = p.endMs > clock.nowMs())
        } else {
            log?.add("Отложенный просмотр не ответил — беру запись «${p.title}»")
            ArchiveStream(recording(s, ch, p))
        }
    }

    /**
     * Some servers lack a stretch of the broadcast, and the programme its start: then it is asked for again, as
     * another server may answer. Null when there is no answer.
     */
    private suspend fun timeshift(ch: Channel, p: Programme): StreamLink.Archive? {
        var best: StreamLink.Archive? = null
        repeat(OPEN_TRIES) {
            val next = openTimeshift(ch, p) ?: return@repeat
            if (next.archive.missingStartMs <= START_GAP_MS) return next
            best = listOfNotNull(best, next).minBy { it.archive.missingStartMs }
        }
        return best
    }

    private suspend fun openTimeshift(ch: Channel, p: Programme): StreamLink.Archive? = try {
        val archive = HlsArchive.open(p.startMs, p.endMs, clock, api::text) { timeshiftAddress(ch) }
        log?.add("Архив «${p.title}»: ${mmss(archive.heldMs)} из ${mmss(minOf(p.endMs, clock.nowMs()) - p.startMs)}")
        StreamLink.Archive(archive, ArchiveSubtitles({ timeshiftAddress(ch) }, clock, api::text, api::bytes))
    } catch (e: IOException) {
        log?.add("Отложенный просмотр: ${e.javaClass.simpleName} ${e.message?.take(60)}")
        null
    }

    /** Asked for while the programme plays too, when the session may be another one. */
    private suspend fun timeshiftAddress(ch: Channel): TimeshiftAddress =
        TimeshiftAddress.of(session.withSession { api.liveUrl(it, ch) }) ?: throw IOException("no timeshift address")

    /** Zala's recording of the programme. */
    private suspend fun recording(s: Session, ch: Channel, p: Programme) = StreamLink.Dash(api.archiveUrl(s, ch, p.code))

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

    private companion object {
        /** A timeshift begins within some seconds of the moment asked for; later than this, the start is missing. */
        const val START_GAP_MS = 30_000L
        const val OPEN_TRIES = 3
    }
}
