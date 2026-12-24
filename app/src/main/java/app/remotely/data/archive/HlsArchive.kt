package app.remotely.data.archive

import app.remotely.core.Clock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** Downloads a text: the address it finally came from and the text itself. */
fun interface TextLoader {
    suspend fun load(url: String): Pair<String, String>
}

/**
 * A programme from the channel's HLS timeshift, given to the player as playlists of our own: [MASTER] names a
 * playlist for each quality and sound, and each of those is a tape ([ArchiveTape]) gathered from the server's.
 * One server answer holds 90 to 100 minutes, so a long programme is asked for as several windows; while the
 * programme is on air the last window is asked again and the tape grows. Some servers have only a part of what they
 * should: where the tape stops short, another answer is asked for from its end.
 */
class HlsArchive private constructor(
    private val fromMs: Long,
    private val toMs: Long,
    private val windows: List<HlsMaster>,
    private val server: Server,
) {
    /** The channel's timeshift. Each address from [address] may lead to another group of servers, and one of them only to its own. */
    private class Server(val clock: Clock, val loader: TextLoader, val address: suspend () -> TimeshiftAddress) {
        /** An answer that has [ms] in it. */
        suspend fun window(ms: Long): HlsMaster = ask(address(), reaching(ms))

        /** Answers that hold [fromMs]..[toMs] together, up to the first one that fails; the very first must not. */
        suspend fun windows(fromMs: Long, toMs: Long): List<HlsMaster> = coroutineScope {
            val untilMs = minOf(toMs, clock.nowMs())
            val address = address()
            val moments = generateSequence(reaching(fromMs)) { reaching(it + WINDOW_STEP_MS) }
                .takeWhile { it < untilMs }.take(MAX_WINDOWS).toList().ifEmpty { listOf(reaching(fromMs)) }
            moments.mapIndexed { i, ms ->
                async {
                    try {
                        ask(address, ms)
                    } catch (e: IOException) {
                        if (i == 0) throw e else null
                    }
                }
            }.awaitAll().takeWhile { it != null }.filterNotNull()
        }

        private fun reaching(ms: Long) = TimeshiftAddress.reaching(ms - LEAD_MS, clock.nowMs())

        private suspend fun ask(address: TimeshiftAddress, ms: Long): HlsMaster {
            val (url, text) = loader.load(address.hlsFrom(ms))
            return HlsPlaylist.master(text, url) ?: throw IOException("not an HLS playlist")
        }

        suspend fun segments(url: String): List<HlsSegment> =
            loader.load(url).let { (from, text) -> HlsPlaylist.segments(text, from) }
    }

    /** [entry] finds the track in a window. */
    private inner class Track(val entry: (HlsMaster) -> HlsEntry?) {
        val lock = Mutex()
        val tape = ArchiveTape(fromMs, toMs)
        /** The playlist the tape grows from, and how many there have been. */
        var url = ""
        var sources = 0
    }

    private val tracks: Map<String, Track> = buildMap {
        windows.first().variants.indices.forEach { i -> put("quality$i.m3u8", Track { it.variants.getOrNull(i) }) }
        windows.first().sounds.indices.forEach { i -> put("sound$i.m3u8", Track { it.sounds.getOrNull(i) }) }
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

    suspend fun playlist(name: String): String =
        if (name == MASTER) master() else media(tracks[name] ?: throw IOException("no playlist $name"))

    private fun master(): String = buildString {
        val first = windows.first()
        appendLine("#EXTM3U")
        first.sounds.forEachIndexed { i, sound -> appendLine(HlsPlaylist.rename(sound, "sound$i.m3u8")) }
        first.variants.forEachIndexed { i, variant ->
            appendLine(variant.tag)
            appendLine("quality$i.m3u8")
        }
    }

    private suspend fun media(track: Track): String = track.lock.withLock {
        // Asked for anew: the windows of the opening may have slid on by the time another quality is wanted.
        if (track.tape.isEmpty) fill(track, server.windows(fromMs, toMs)) else if (!isClosed(track.tape)) refresh(track)
        track.tape.playlist(closed = isClosed(track.tape))
    }

    private suspend fun fill(track: Track, windows: List<HlsMaster>) = coroutineScope {
        val urls = windows.map(track.entry).takeWhile { it != null }.map { it!!.url }
        val answers = urls.map { async { server.segments(it) } }.awaitAll()
        answers.forEachIndexed { i, segments -> track.tape.add(segments, i) }
        track.url = urls.lastOrNull().orEmpty()
        track.sources = urls.size
        var asks = 0
        while (isShort(track.tape) && asks++ < MAX_ASKS) {
            try {
                askOn(track)
            } catch (e: IOException) {
                continue // What there is plays; another server may answer.
            }
            // What came after the gap is wanted now.
            answers.forEachIndexed { i, segments -> track.tape.add(segments, i) }
        }
        if (track.tape.isEmpty) throw IOException("the archive has nothing of the programme")
    }

    /**
     * A failed refresh is the player's to repeat: what is on the tape stays. The server's playlist may not meet the
     * end of the tape: after a long time without the network it has slid past it, and one asked for from the very
     * edge of the archive stays empty. Or it has stopped growing.
     */
    private suspend fun refresh(track: Track) {
        val segments = server.segments(track.url)
        val meets = track.tape.isContinuedBy(segments)
        track.tape.add(segments, track.sources - 1)
        if (!meets || isShort(track.tape)) askOn(track)
    }

    /** Goes on from the end of the tape with a new answer, most likely another server's. */
    private suspend fun askOn(track: Track) {
        track.url = track.entry(server.window(track.tape.endMs))?.url ?: return
        track.tape.add(server.segments(track.url), track.sources++)
    }

    /** Lacks what the archive must have by now. */
    private fun isShort(tape: ArchiveTape) = tape.endMs < minOf(toMs, server.clock.nowMs() - EDGE_MS)

    /** Whole, or over for so long that nothing more will come. */
    private fun isClosed(tape: ArchiveTape) = tape.isComplete || server.clock.nowMs() > toMs + LATE_MS

    private suspend fun prepare(): HlsArchive {
        val first = tracks.values.first()
        first.lock.withLock { fill(first, windows) }
        startMs = first.tape.startMs
        heldMs = minOf(first.tape.endMs, toMs) - maxOf(startMs, fromMs)
        return this
    }

    companion object {
        const val MASTER = "master.m3u8"
        /** The archive's edge is up to 67 s behind the clock (24.12.2026): a tape further behind lacks something. */
        private const val EDGE_MS = 90_000L
        /** Half of the servers may lack the same stretch (24.12.2026): so many more are tried. */
        private const val MAX_ASKS = 5
        /** Later than this the end is not coming. */
        private const val LATE_MS = 2 * 60_000L
        /** An answer begins up to 12 s later than asked (measured 23.12.2026), and slides while it is on its way. */
        private const val LEAD_MS = 30_000L
        /** An answer holds 100 minutes, on some channels 90: asked every 80 they overlap. Seven are over nine hours. */
        private const val WINDOW_STEP_MS = 80 * 60_000L
        private const val MAX_WINDOWS = 7

        /**
         * The programme [fromMs]..[toMs]; [address] gives a fresh address of the channel's timeshift.
         * Throws when the server gives nothing of it.
         */
        suspend fun open(fromMs: Long, toMs: Long, clock: Clock, loader: TextLoader, address: suspend () -> TimeshiftAddress): HlsArchive {
            val server = Server(clock, loader, address)
            return HlsArchive(fromMs, toMs, server.windows(fromMs, toMs), server).prepare()
        }
    }
}
