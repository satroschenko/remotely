package app.remotely.data.archive

import app.remotely.core.Clock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Downloads a text: the address it finally came from and the text itself. */
fun interface TextLoader {
    suspend fun load(url: String): Pair<String, String>
}

/**
 * A programme from the channel's HLS timeshift, given to the player as playlists of our own: [MASTER] names a
 * playlist for each quality and sound, and each of those is a tape ([ArchiveTape]) gathered from the server's.
 * One server answer holds 90 to 100 minutes, so a long programme is asked for as several windows; while the
 * programme is on air the last window is asked again and the tape grows.
 */
class HlsArchive private constructor(
    private val fromMs: Long,
    private val toMs: Long,
    private val master: HlsMaster,
    private val server: Server,
) {
    /** Finds a track in a window. */
    private fun interface TrackIn {
        fun entry(window: HlsMaster): HlsEntry?
    }

    /** One track of a window: [url] is its playlist. */
    private class Window(val master: HlsMaster, val url: String, val segments: List<HlsSegment>)

    /** The channel's timeshift; [address] gives a fresh address each time. */
    private class Server(val clock: Clock, val loader: TextLoader, val address: suspend () -> TimeshiftAddress) {
        /** How many answers were not whole. */
        val rejected = AtomicInteger()
        /** The address that gave a whole answer last: it leads to the same servers again. */
        @Volatile private var proven: TimeshiftAddress? = null

        /** Windows that hold [fromMs]..[toMs] together, up to the first one that fails; the very first must not. */
        suspend fun windows(fromMs: Long, toMs: Long, track: TrackIn): List<Window> = coroutineScope {
            val untilMs = minOf(toMs, clock.nowMs())
            generateSequence(askFor(fromMs)) { askFor(it + WINDOW_STEP_MS) }
                .takeWhile { it < untilMs }.take(MAX_WINDOWS).toList()
                .mapIndexed { i, ms ->
                    async {
                        try {
                            bestWindow(ms, track)
                        } catch (e: IOException) {
                            if (i == 0) throw e else null
                        }
                    }
                }.awaitAll().takeWhile { it != null }.filterNotNull()
        }

        /** With no whole answer the longest one is better than none. */
        private suspend fun bestWindow(ms: Long, track: TrackIn): Window {
            var best: Window? = null
            var failure: IOException? = null
            repeat(TimeshiftRules.TRIES) {
                try {
                    val (window, whole) = window(ms, track)
                    if (whole) return window
                    best = listOfNotNull(best, window).maxBy { it.segments.lastOrNull()?.endMs ?: 0 }
                } catch (e: IOException) {
                    failure = e
                }
            }
            return best ?: throw failure ?: IOException("no answer")
        }

        /** A window that goes on from [ms]; null when it is not whole. */
        suspend fun windowOn(ms: Long, track: TrackIn): Window? =
            window(askFor(ms), track).let { (window, whole) -> window.takeIf { whole } }

        suspend fun segments(url: String): List<HlsSegment> =
            loader.load(url).let { (from, text) -> HlsPlaylist.segments(text, from) }

        /** The answer to [ms] and whether it is whole. */
        private suspend fun window(ms: Long, track: TrackIn): Pair<Window, Boolean> {
            val address = proven ?: address()
            proven = null
            val window = load(address.hlsFrom(ms), track)
            val whole = isWhole(ms, window)
            if (whole) proven = address else rejected.incrementAndGet()
            return window to whole
        }

        private suspend fun load(url: String, track: TrackIn): Window {
            val (from, text) = loader.load(url)
            val master = HlsPlaylist.master(text, from) ?: throw IOException("not an HLS playlist")
            val playlist = track.entry(master)?.url ?: throw IOException("the window lacks the track")
            return Window(master, playlist, segments(playlist))
        }

        private fun askFor(ms: Long) = TimeshiftRules.askFor(ms, clock.nowMs())

        private fun isWhole(ms: Long, window: Window): Boolean {
            val segments = window.segments
            return segments.isNotEmpty() && TimeshiftRules.isWhole(ms, segments.first().startMs, segments.last().endMs, clock.nowMs())
        }
    }

    private inner class Track(val place: TrackIn) {
        val lock = Mutex()
        val tape = ArchiveTape(fromMs, toMs)
        /** The playlist the tape grows from, and its number among those there have been. */
        var url = ""
        var source = 0
    }

    private val tracks: Map<String, Track> = buildMap {
        master.variants.indices.forEach { i -> put("quality$i.m3u8", Track(quality(i))) }
        master.sounds.indices.forEach { i -> put("sound$i.m3u8", Track { it.sounds.getOrNull(i) }) }
    }

    /** The broadcast moment of position 0. */
    var startMs: Long = fromMs
        private set
    /** How much of the programme is here so far. */
    var heldMs: Long = 0
        private set
    /** How long before the programme position 0 is. */
    val leadMs: Long get() = fromMs - startMs
    /** How much of the programme's start the server did not give. */
    val missingStartMs: Long get() = (startMs - fromMs).coerceAtLeast(0)
    /** How many answers were thrown away because the server had lost a part of the broadcast. */
    val rejectedAnswers: Int get() = server.rejected.get()

    suspend fun playlist(name: String): String =
        if (name == MASTER) masterPlaylist() else media(tracks[name] ?: throw IOException("no playlist $name"))

    private fun masterPlaylist(): String = buildString {
        appendLine("#EXTM3U")
        master.sounds.forEachIndexed { i, sound -> appendLine(HlsPlaylist.rename(sound, "sound$i.m3u8")) }
        master.variants.forEachIndexed { i, variant ->
            appendLine(variant.tag)
            appendLine("quality$i.m3u8")
        }
    }

    private suspend fun media(track: Track): String = track.lock.withLock {
        // Asked for anew: the windows of the opening may have slid on by the time another quality is wanted.
        if (track.tape.isEmpty) fill(track, server.windows(fromMs, toMs, track.place)) else if (!isClosed(track.tape)) refresh(track)
        track.tape.playlist(closed = isClosed(track.tape))
    }

    private fun fill(track: Track, windows: List<Window>) {
        windows.forEachIndexed { i, window -> track.tape.add(window.segments, i) }
        if (track.tape.isEmpty) throw IOException("the archive has nothing of the programme")
        track.url = windows.last().url
        track.source = windows.lastIndex
    }

    /**
     * A failed refresh is the player's to repeat: what is on the tape stays. The server's playlist may not meet the
     * end of the tape: after a long time without the network it has slid past it, and one asked for from the very
     * edge of the archive stays empty. Or the server has stopped recording. Then another goes on.
     */
    private suspend fun refresh(track: Track) {
        val segments = server.segments(track.url)
        val meets = track.tape.isContinuedBy(segments)
        track.tape.add(segments, track.source)
        if (meets && track.tape.endMs >= minOf(toMs, server.clock.nowMs() - TimeshiftRules.EDGE_MS)) return
        val next = server.windowOn(track.tape.endMs, track.place) ?: return
        track.url = next.url
        track.tape.add(next.segments, ++track.source)
    }

    /** Whole, or over for so long that nothing more will come. */
    private fun isClosed(tape: ArchiveTape) = tape.isComplete || server.clock.nowMs() > toMs + LATE_MS

    companion object {
        const val MASTER = "master.m3u8"
        /** Later than this the end is not coming. */
        private const val LATE_MS = 2 * 60_000L
        /** Windows asked for every 80 minutes overlap. Seven are over nine hours. */
        private const val WINDOW_STEP_MS = 80 * 60_000L
        private const val MAX_WINDOWS = 7

        private fun quality(i: Int) = TrackIn { it.variants.getOrNull(i) }

        /**
         * The programme [fromMs]..[toMs]; [address] gives a fresh address of the channel's timeshift.
         * Throws when the server gives nothing of it.
         */
        suspend fun open(fromMs: Long, toMs: Long, clock: Clock, loader: TextLoader, address: suspend () -> TimeshiftAddress): HlsArchive {
            val server = Server(clock, loader, address)
            val windows = server.windows(fromMs, toMs, quality(0))
            val master = windows.firstOrNull()?.master ?: throw IOException("the programme has not begun")
            return HlsArchive(fromMs, toMs, master, server).apply {
                val first = tracks.values.first()
                fill(first, windows)
                startMs = first.tape.startMs
                heldMs = minOf(first.tape.endMs, toMs) - maxOf(startMs, fromMs)
            }
        }
    }
}
