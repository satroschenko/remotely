package app.remotely.data.subtitles

import app.remotely.data.xml.Xml
import app.remotely.data.xml.elements
import org.w3c.dom.Node
import java.nio.ByteBuffer

/** A line of subtitles with its time, ms from the zero of the stream it came with. */
data class Cue(val startMs: Long, val endMs: Long, val text: String)

/** Zala's subtitle segments: TTML documents inside fragmented MP4. */
object Ttml {
    private val CLOCK_TIME = Regex("""(\d+):(\d\d):(\d\d)(?:\.(\d{1,3})\d*)?""")
    private val SPACES = Regex("""\s+""")

    fun cues(segment: ByteArray): List<Cue> = documents(segment).flatMap(::document)

    private fun document(text: String): List<Cue> {
        val root = Xml.parse(text) ?: return emptyList()
        return root.elements("p").mapNotNull { p ->
            val start = timeMs(p.getAttribute("begin")) ?: return@mapNotNull null
            val end = timeMs(p.getAttribute("end")) ?: return@mapNotNull null
            val lines = lines(p).split('\n').map { it.replace(SPACES, " ").trim() }.filter(String::isNotEmpty)
            if (end <= start || lines.isEmpty()) null else Cue(start, end, lines.joinToString("\n"))
        }
    }

    /** The text of a paragraph, `<br/>` as a line break; breaks in the source itself are only spaces. */
    private fun lines(node: Node): String = buildString {
        for (i in 0 until node.childNodes.length) {
            val child = node.childNodes.item(i)
            when {
                child.nodeType == Node.TEXT_NODE -> append(child.nodeValue.replace(SPACES, " "))
                child.nodeName.substringAfter(':') == "br" -> append('\n')
                else -> append(lines(child))
            }
        }
    }

    /** Hours are counted from 2017, so they take more than two digits. */
    private fun timeMs(text: String): Long? = CLOCK_TIME.matchEntire(text)?.destructured?.let { (h, m, s, fraction) ->
        ((h.toLong() * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + fraction.padEnd(3, '0').toLong()
    }

    /** The contents of the `mdat` boxes. */
    private fun documents(mp4: ByteArray): List<String> {
        val out = mutableListOf<String>()
        val bytes = ByteBuffer.wrap(mp4)
        var at = 0
        while (at + HEADER <= mp4.size) {
            val size = bytes.getInt(at)
            if (size < HEADER || size > mp4.size - at) break
            if (String(mp4, at + 4, 4, Charsets.ISO_8859_1) == "mdat") out += String(mp4, at + HEADER, size - HEADER, Charsets.UTF_8)
            at += size
        }
        return out
    }

    private const val HEADER = 8
}
