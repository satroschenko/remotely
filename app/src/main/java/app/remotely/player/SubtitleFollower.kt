package app.remotely.player

import app.remotely.data.subtitles.ArchiveSubtitles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/** Keeps the subtitles of an archive programme in step with its picture. */
class SubtitleFollower(
    private val scope: CoroutineScope,
    /** The broadcast moment on screen; null while it is not known. */
    private val pictureMs: () -> Long?,
    private val onExist: () -> Unit,
    private val onText: (String) -> Unit,
) {
    private var subtitles: ArchiveSubtitles? = null
    private var job: Job? = null

    var enabled = false
        set(value) {
            field = value
            restart()
        }

    /** The programme on screen; null when it is not from the archive. */
    fun follow(subtitles: ArchiveSubtitles?) {
        this.subtitles = subtitles
        restart()
    }

    private fun restart() {
        job?.cancel()
        onText("")
        val source = subtitles ?: return
        job = scope.launch {
            // Told even when they are off: the viewer is offered to turn them on.
            if (!retrying { source.exist(awaitPicture()) }) return@launch
            onExist()
            while (isActive && enabled) {
                pictureMs()?.let { ms -> onText(retrying { source.textAt(ms) }) }
                delay(STEP_MS)
            }
        }
    }

    private suspend fun awaitPicture(): Long {
        while (true) pictureMs()?.let { return it } ?: delay(STEP_MS)
    }

    /** Subtitles never disturb the picture: with no network they are gone until it is back. */
    private suspend fun <T> retrying(ask: suspend () -> T): T {
        while (true) {
            try {
                return ask()
            } catch (e: IOException) {
                onText("")
                delay(RETRY_MS)
            }
        }
    }

    private companion object {
        const val STEP_MS = 100L
        const val RETRY_MS = 5_000L
    }
}
