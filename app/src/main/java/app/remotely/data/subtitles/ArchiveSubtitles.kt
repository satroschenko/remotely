package app.remotely.data.subtitles

import app.remotely.core.Clock
import app.remotely.data.archive.TextLoader
import app.remotely.data.archive.TimeshiftAddress
import app.remotely.data.archive.TimeshiftRules

/**
 * Subtitles of the channel's timeshift. Zala's HLS, which the archive plays, carries none, and its DASH of the same
 * moment does: only the text is taken from there. Not thread-safe: one follower reads it.
 */
class ArchiveSubtitles(
    /** A fresh address each time: it may lead to other servers. */
    private val address: suspend () -> TimeshiftAddress,
    private val clock: Clock,
    private val texts: TextLoader,
    private val bytes: suspend (String) -> ByteArray,
) {
    /** The cues of a stretch of the broadcast. */
    private class Piece(val startMs: Long, val endMs: Long, val cues: List<Cue>) {
        operator fun contains(ms: Long) = ms in startMs until endMs
    }

    private var track: TextTrack? = null
    private var piece: Piece? = null

    /** Whether the channel has subtitles at [ms]. */
    suspend fun exist(ms: Long): Boolean = trackAt(ms) != null

    /** What is said at [ms], broadcast time; empty when nothing is. Asks the server only when [ms] leaves the piece it has. */
    suspend fun textAt(ms: Long): String {
        val current = piece?.takeIf { ms in it } ?: load(ms).also { piece = it }
        return current.cues.filter { ms >= it.startMs && ms < it.endMs }.map { it.text }.distinct().joinToString("\n")
    }

    private suspend fun load(ms: Long): Piece {
        val track = trackAt(ms)
        // Nothing for this moment: silence for a while rather than a question at every step.
        val segment = track?.segmentAt(ms) ?: return Piece(ms, ms + SILENCE_MS, emptyList())
        val cues = Ttml.cues(bytes(segment.url)).map { Cue(it.startMs + track.zeroMs, it.endMs + track.zeroMs, it.text) }
        return Piece(segment.startMs, segment.endMs, cues)
    }

    /** One manifest holds about 100 minutes; a moment outside it takes another. */
    private suspend fun trackAt(ms: Long): TextTrack? {
        track?.let { if (it.segmentAt(ms) != null) return it }
        return ask(ms).also { track = it }
    }

    /** A server that has lost a part of the broadcast has the wrong text under its dates: another is tried. */
    private suspend fun ask(ms: Long): TextTrack? {
        val asked = TimeshiftRules.askFor(ms, clock.nowMs())
        var last: TextTrack? = null
        repeat(TimeshiftRules.TRIES) {
            val (url, mpd) = texts.load(address().dashFrom(asked))
            val track = TextTrack.of(mpd, url) ?: return null
            if (TimeshiftRules.isWhole(asked, track.startMs, track.endMs, clock.nowMs())) return track
            last = track
        }
        return last
    }

    private companion object {
        const val SILENCE_MS = 10_000L
    }
}
