package app.remotely.data.repo

import app.remotely.core.Clock
import app.remotely.core.EventLog
import app.remotely.data.api.ArchiveUnavailableException
import app.remotely.data.api.Channel
import app.remotely.data.api.Programme
import app.remotely.data.api.Session
import app.remotely.data.api.ZalaApi
import app.remotely.data.session.SessionManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.IOException

/** Where past programmes are played from; switched here in code, not in the settings. */
enum class ArchiveSource {
    /**
     * Zala's recording of the programme; the timeshift stream only when the recording is cut short or missing.
     * The timeshift stream repeats some 6 s of sound at one-minute borders (ОНТ, checked 23.12.2026: up to eight times
     * in seven minutes, in other places on other servers); the recording of the same programme has no repeats.
     */
    RECORDING_FIRST,
    /** The channel's timeshift stream («отложенный просмотр»), as the official client plays it; the recording only when that fails. */
    TIMESHIFT,
}

/** Source of fresh (single-use) stream URLs. */
/**
 * A programme's stream. [growing]: the channel's timeshift stream itself, for a programme on air — the player
 * refreshes it and it goes on to the live moment without ending; otherwise a fixed manifest that ends.
 */
data class ArchiveStream(val url: String, val growing: Boolean = false)

interface StreamSource {
    suspend fun liveUrl(ch: Channel): String
    suspend fun archiveUrl(ch: Channel, p: Programme): ArchiveStream
}

class PlaybackRepository(
    private val session: SessionManager,
    private val api: ZalaApi,
    private val clock: Clock = Clock.System,
    private val log: EventLog? = null,
    private val source: ArchiveSource = ARCHIVE_SOURCE,
) : StreamSource {
    override suspend fun liveUrl(ch: Channel): String = session.withSession { api.liveUrl(it, ch) }

    /**
     * A past programme from [source] (see [ArchiveManifest]). The manifest is already downloaded here,
     * so the player gets it as a data: URI and does not ask the server again.
     */
    override suspend fun archiveUrl(ch: Channel, p: Programme): ArchiveStream = session.withSession { s ->
        val toMs = minOf(p.endMs, clock.nowMs())
        val growingStream = if (growing(p, clock.nowMs())) growing(s, ch, p) else null
        growingStream ?: ArchiveStream(
            when (source) {
                ArchiveSource.TIMESHIFT -> fromTimeshiftFirst(s, ch, p, toMs)
                ArchiveSource.RECORDING_FIRST -> recordingFirst(s, ch, p, toMs)
            },
        )
    }

    /**
     * A programme on air as the channel's timeshift stream from its start, played as it comes: it grows on to
     * the live moment, so playing behind the air never runs into the end of what was there when it was opened.
     * Null when the answer lacks the start (then the usual way, with its second try and the recording).
     */
    private suspend fun growing(s: Session, ch: Channel, p: Programme): ArchiveStream? {
        val live = try { api.liveUrl(s, ch) } catch (e: IOException) { return null }
        val url = ArchiveManifest.timeshiftUrl(live, p.startMs) ?: return null
        val (finalUrl, mpd) = try { api.manifest(url) } catch (e: IOException) { return null }
        val gapMs = ArchiveManifest.startGapMs(ArchiveManifest.Window(finalUrl, mpd), p.startMs)
        if (gapMs > START_GAP_MS) return null
        log?.add("Отложенный просмотр «${p.title}»: идёт потоком, без обрывов")
        return ArchiveStream(finalUrl, growing = true)
    }

    /**
     * The timeshift stream; the recording when it gives nothing. Now and then a server answers with its latest
     * stretch instead of the one asked for, and the programme lacks its start (seen on the forum: «Поле чудес»
     * two hours after it began had no first 6–7 minutes, more with every try). Then the stream is asked once
     * more (another server may answer), and the recording is taken when it has more of the programme.
     */
    private suspend fun fromTimeshiftFirst(s: Session, ch: Channel, p: Programme, toMs: Long): String {
        var shifted = timeshift(s, ch, p.startMs, toMs)
            ?: return recording(s, ch, p).also { log?.add("Отложенный просмотр не ответил — беру запись «${p.title}»") }
        if (shifted.gapMs <= START_GAP_MS) return ArchiveManifest.dataUri(shifted.mpd)

        log?.add("Отложенный просмотр без начала: нет первых ${mmss(shifted.gapMs)} — пробую ещё раз и запись")
        timeshift(s, ch, p.startMs, toMs)?.let { again -> if (again.gapMs < shifted.gapMs) shifted = again }
        if (shifted.gapMs <= START_GAP_MS) return ArchiveManifest.dataUri(shifted.mpd)

        val tvod = tvod(s, ch, p)
        return if (tvod != null && ArchiveManifest.recordingCoversMore(tvod.second, toMs - p.startMs, shifted.gapMs)) {
            log?.add("Беру запись «${p.title}»: ${mmss(tvod.second)}")
            ArchiveManifest.dataUri(tvod.first)
        } else {
            log?.add("Записи с началом нет — передача пойдёт без первых ${mmss(shifted.gapMs)}")
            ArchiveManifest.dataUri(shifted.mpd)
        }
    }

    /** Zala's recording of the programme with its length, null when there is none. */
    private suspend fun tvod(s: Session, ch: Channel, p: Programme): Pair<String, Long>? = try {
        val (url, mpd) = api.manifest(api.archiveUrl(s, ch, p.code))
        ArchiveManifest.withBase(mpd, url)?.let { it to (ArchiveManifest.durationMs(mpd) ?: 0L) }
    } catch (e: IOException) {
        null
    } catch (e: ArchiveUnavailableException) {
        null
    }

    /**
     * The recording when it is whole. A short one is asked for once more, as another server may have all of it;
     * then whichever has more of the programme, the timeshift stream or the longest recording.
     */
    private suspend fun recordingFirst(s: Session, ch: Channel, p: Programme, toMs: Long): String {
        val wantMs = toMs - p.startMs
        var best = tvod(s, ch, p)
        if (best != null && best.second < wantMs - SHORT_MS) {
            tvod(s, ch, p)?.let { again -> if (again.second > best.second) best = again }
        }
        val recordedMs = best?.second ?: 0L
        best?.let { (mpd, ms) ->
            if (ms < wantMs - SHORT_MS) return@let
            log?.add("Беру запись «${p.title}»: ${mmss(ms)} из ${mmss(wantMs)}")
            return ArchiveManifest.dataUri(mpd)
        }

        log?.add("Запись «${p.title}» неполная (${mmss(recordedMs)} из ${mmss(wantMs)}) — беру отложенный просмотр")
        var shifted = timeshift(s, ch, p.startMs, toMs)
        if (shifted != null && shifted.gapMs > START_GAP_MS) {
            timeshift(s, ch, p.startMs, toMs)?.let { again -> if (again.gapMs < shifted.gapMs) shifted = again }
        }
        shifted?.let { if (it.gotMs > recordedMs) return ArchiveManifest.dataUri(it.mpd) }
        return best?.let { ArchiveManifest.dataUri(it.first) } ?: recording(s, ch, p)
    }

    /** The recording as it is; the portal's refusal goes to the caller. */
    private suspend fun recording(s: Session, ch: Channel, p: Programme): String {
        val url = api.archiveUrl(s, ch, p.code)
        val tvod = try { api.manifest(url) } catch (e: IOException) { return url }
        return ArchiveManifest.withBase(tvod.second, tvod.first)?.let(ArchiveManifest::dataUri) ?: url
    }

    /**
     * [fromMs]..[toMs] of the channel's timeshift stream. All windows are asked for at once, a little apart so
     * they overlap (the overlap is dropped when they are put together); null when the stream gives nothing.
     */
    private suspend fun timeshift(s: Session, ch: Channel, fromMs: Long, toMs: Long): Shifted? = coroutineScope {
        val live = try { api.liveUrl(s, ch) } catch (e: IOException) { return@coroutineScope null }
        val count = ((toMs - fromMs + WINDOW_STEP_MS - 1) / WINDOW_STEP_MS).toInt().coerceIn(1, MAX_WINDOWS)
        val answers = (0 until count).map { i ->
            async {
                val url = ArchiveManifest.timeshiftUrl(live, fromMs + i * WINDOW_STEP_MS) ?: return@async null
                try { api.manifest(url).let { (finalUrl, mpd) -> ArchiveManifest.Window(finalUrl, mpd) } } catch (e: IOException) { null }
            }
        }.awaitAll()
        // Up to the first window that failed: a gap in the middle would stall the player.
        val windows = answers.takeWhile { it != null }.filterNotNull()
        val mpd = ArchiveManifest.fromTimeshift(windows, fromMs, toMs)
        val gapMs = windows.firstOrNull()?.let { ArchiveManifest.startGapMs(it, fromMs) } ?: 0L
        // For the event log: when Zala answers short, this shows it. The length counts from the programme start,
        // so a missing start is taken off it.
        val gotMs = ((mpd?.let { ArchiveManifest.durationMs(it) } ?: 0L) - gapMs).coerceAtLeast(0)
        log?.add("Отложенный просмотр: окон ${windows.size} из $count, ${mmss(gotMs)} из ${mmss(toMs - fromMs)}")
        mpd?.let { Shifted(it, gapMs, gotMs) }
    }

    /** A programme from the timeshift stream; [gapMs]: how much of its start the server did not give, [gotMs]: how much it did. */
    private class Shifted(val mpd: String, val gapMs: Long, val gotMs: Long)

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

    companion object {
        /** A programme on air whose start one timeshift answer still holds: it is played as a growing stream. */
        fun growing(p: Programme, nowMs: Long): Boolean = p.endMs > nowMs && nowMs - p.startMs < WINDOW_STEP_MS

        /** A recording this much shorter than the programme counts as complete (Zala's edges are not exact). */
        const val SHORT_MS = 60_000L
        /** A timeshift window begins within some seconds of the moment asked for; later than this, the start is missing. */
        const val START_GAP_MS = 30_000L
        /** A timeshift answer covers about 100 minutes; asking every 95 leaves an overlap. Six are ten hours. */
        const val WINDOW_STEP_MS = 95 * 60_000L
        const val MAX_WINDOWS = 6
        /** TIMESHIFT up to 1.38: whole programmes, but with repeated sound. */
        val ARCHIVE_SOURCE = ArchiveSource.RECORDING_FIRST
    }
}
