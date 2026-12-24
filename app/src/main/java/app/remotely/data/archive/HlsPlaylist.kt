package app.remotely.data.archive

import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime

/** One piece of a stream: [startMs] is its broadcast moment, epoch ms. */
data class HlsSegment(val startMs: Long, val durationMs: Long, val url: String) {
    val endMs: Long get() = startMs + durationMs
}

/** A tag line of the master playlist that names another playlist; [tag] is kept as the server wrote it. */
data class HlsEntry(val tag: String, val url: String)

/** The qualities of a stream and its separate sound tracks, in the server's order. */
data class HlsMaster(val variants: List<HlsEntry>, val sounds: List<HlsEntry>)

/** Reads the two kinds of HLS playlist as Zala writes them. */
object HlsPlaylist {
    private const val VARIANT = "#EXT-X-STREAM-INF:"
    private const val MEDIA = "#EXT-X-MEDIA:"
    private const val DATE = "#EXT-X-PROGRAM-DATE-TIME:"
    private const val DURATION = "#EXTINF:"
    private val URI_ATTRIBUTE = Regex("""\bURI="([^"]*)"""")

    /** [url] is where the playlist came from: the addresses in it are relative to that. Null when it is not a master playlist. */
    fun master(text: String, url: String): HlsMaster? {
        val variants = mutableListOf<HlsEntry>()
        val sounds = mutableListOf<HlsEntry>()
        var pending: String? = null
        for (line in text.lineSequence().map(String::trim)) when {
            line.startsWith(VARIANT) -> pending = line
            line.startsWith(MEDIA) && "TYPE=AUDIO" in line ->
                URI_ATTRIBUTE.find(line)?.let { sounds += HlsEntry(line, resolve(url, it.groupValues[1])) }
            line.isNotEmpty() && !line.startsWith("#") -> pending?.let {
                variants += HlsEntry(it, resolve(url, line))
                pending = null
            }
        }
        return if (variants.isEmpty()) null else HlsMaster(variants, sounds)
    }

    /** The dated segments of a media playlist; one without a date follows the segment before it. */
    fun segments(text: String, url: String): List<HlsSegment> {
        val out = mutableListOf<HlsSegment>()
        var startMs: Long? = null
        var durationMs = 0L
        for (line in text.lineSequence().map(String::trim)) when {
            line.startsWith(DATE) -> startMs = epochMs(line.removePrefix(DATE))
            line.startsWith(DURATION) -> durationMs = seconds(line)
            line.isNotEmpty() && !line.startsWith("#") -> startMs?.let {
                if (durationMs > 0) out += HlsSegment(it, durationMs, resolve(url, line))
                startMs = it + durationMs
            }
        }
        return out
    }

    /** The master entry with its address replaced: an attribute of a sound track, the next line of a quality. */
    fun rename(sound: HlsEntry, name: String): String = sound.tag.replace(URI_ATTRIBUTE, "URI=\"$name\"")

    private fun seconds(line: String): Long =
        ((line.removePrefix(DURATION).substringBefore(',').toDoubleOrNull() ?: 0.0) * 1000).let(Math::round)

    private fun epochMs(text: String): Long? =
        runCatching { Instant.parse(text) }.recoverCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()?.toEpochMilli()

    private fun resolve(base: String, address: String): String = URI(base).resolve(address).toString()
}
