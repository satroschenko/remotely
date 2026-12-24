package app.remotely.data.archive

import java.time.Instant
import java.util.Locale

/**
 * One track of a programme (a quality or a sound), gathered from the server's playlists. Zala's playlist of a
 * programme on air slides: its beginning goes away as the clock moves on. The tape keeps every segment it has
 * seen, so a programme can be watched from its start for as long as it takes.
 */
class ArchiveTape(private val fromMs: Long, private val toMs: Long) {
    /** By broadcast moment. [source] tells answers apart: their inner clocks may differ. */
    private data class Piece(val segment: HlsSegment, val source: Int)

    private val pieces = sortedMapOf<Long, Piece>()

    val isEmpty: Boolean get() = pieces.isEmpty()
    val startMs: Long get() = pieces.values.firstOrNull()?.segment?.startMs ?: fromMs
    val endMs: Long get() = pieces.values.lastOrNull()?.segment?.endMs ?: fromMs
    /** The programme is here to its end. */
    val isComplete: Boolean get() = endMs >= toMs

    /** Whether [segments] go on from the very end of the tape. */
    fun isContinuedBy(segments: List<HlsSegment>): Boolean = segments.any { it.endMs >= endMs - SLACK_MS && it.startMs <= endMs + SLACK_MS }

    /**
     * Adds what is new after the end of the tape, up to the first hole: a hole would stall the player. On an empty
     * tape the first segment is the one that holds the programme's start.
     */
    fun add(segments: List<HlsSegment>, source: Int) {
        for (s in segments.sortedBy { it.startMs }) {
            if (s.endMs <= fromMs + SLACK_MS || s.startMs >= toMs) continue
            if (!isEmpty) {
                if (s.startMs < endMs - SLACK_MS) continue
                if (s.startMs > endMs + HOLE_MS) return
            }
            pieces[s.startMs] = Piece(s, source)
        }
    }

    /** A playlist that ends when the programme is [closed], and is asked for again while it is not. */
    fun playlist(closed: Boolean): String = buildString {
        val longest = pieces.values.maxOfOrNull { it.segment.durationMs } ?: 0
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:3")
        appendLine("#EXT-X-PLAYLIST-TYPE:${if (closed) "VOD" else "EVENT"}")
        appendLine("#EXT-X-TARGETDURATION:${(longest + 999) / 1000}")
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        var source: Int? = null
        for ((segment, from) in pieces.values) {
            if (source != null && source != from) appendLine("#EXT-X-DISCONTINUITY")
            source = from
            appendLine("#EXT-X-PROGRAM-DATE-TIME:${Instant.ofEpochMilli(segment.startMs)}")
            appendLine("#EXTINF:%d.%03d,".format(Locale.ROOT, segment.durationMs / 1000, segment.durationMs % 1000))
            appendLine(segment.url)
        }
        if (closed) appendLine("#EXT-X-ENDLIST")
    }

    private companion object {
        /** Neighbouring segments may miss or overlap each other by this much. */
        const val SLACK_MS = 500L
        /** What the server lacks is passed over when it is no longer than this. */
        const val HOLE_MS = 15_000L
    }
}
