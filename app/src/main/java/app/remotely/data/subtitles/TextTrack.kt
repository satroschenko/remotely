package app.remotely.data.subtitles

import app.remotely.data.xml.Xml
import app.remotely.data.xml.elements
import org.w3c.dom.Element
import java.net.URI
import java.time.Instant

/** A piece of a subtitle track, broadcast time in epoch ms. */
data class TextSegment(val startMs: Long, val endMs: Long, val url: String)

/** The subtitle track of a DASH manifest. [zeroMs]: the broadcast moment its cues are counted from. */
class TextTrack private constructor(val zeroMs: Long, private val segments: List<TextSegment>) {
    val startMs: Long get() = segments.firstOrNull()?.startMs ?: zeroMs
    val endMs: Long get() = segments.lastOrNull()?.endMs ?: zeroMs

    fun segmentAt(ms: Long): TextSegment? = segments.firstOrNull { ms >= it.startMs && ms < it.endMs }

    companion object {
        /** Null when the manifest has no subtitles or is not one. [url]: where it came from. */
        fun of(mpd: String, url: String): TextTrack? = runCatching {
            val root = Xml.parse(mpd) ?: return null
            val sets = root.elements("AdaptationSet").filter { it.getAttribute("contentType") == "text" }
            val set = sets.getOrNull(SubtitleChoice.pick(sets.map { it.getAttribute("lang").ifEmpty { null } }) ?: return null) ?: return null
            val template = set.elements("SegmentTemplate").first()
            val scale = template.getAttribute("timescale").toLongOrNull() ?: 1L
            val zeroMs = Instant.parse(root.getAttribute("availabilityStartTime")).toEpochMilli()
            val media = template.getAttribute("media").replace("\$RepresentationID\$", set.elements("Representation").first().getAttribute("id"))
            TextTrack(zeroMs, runs(template).map { (time, duration) ->
                TextSegment(
                    startMs = zeroMs + time * 1000 / scale,
                    endMs = zeroMs + (time + duration) * 1000 / scale,
                    url = URI(url).resolve(media.replace("\$Time\$", time.toString())).toString(),
                )
            })
        }.getOrNull()

        /** `<S t d r>` runs written out: the start and the duration of each segment. */
        private fun runs(template: Element): List<Pair<Long, Long>> = buildList {
            var time = 0L
            for (s in template.elements("S")) {
                val duration = s.getAttribute("d").toLong()
                time = s.getAttribute("t").toLongOrNull() ?: time
                repeat((s.getAttribute("r").toIntOrNull() ?: 0).coerceIn(0, MAX_REPEAT) + 1) {
                    add(time to duration)
                    time += duration
                }
            }
        }

        private const val MAX_REPEAT = 10_000
    }
}
