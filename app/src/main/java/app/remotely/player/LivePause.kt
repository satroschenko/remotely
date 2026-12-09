package app.remotely.player

/** How live TV goes on after a pause. */
sealed interface LiveResume {
    /** The picture goes on from what was loaded before the pause. */
    data object FromBuffer : LiveResume
    /** The programme goes on through the archive from [wallMs], wall clock. */
    data class FromArchive(val wallMs: Long) : LiveResume
    /** The channel keeps no archive: back on air. */
    data object Live : LiveResume
}

/**
 * Live TV on pause, from the remote or the phone's button. ◀ on pause steps [stepMs] further back, never past
 * the oldest moment the archive keeps. A short pause without a rewind goes on from the buffer; anything else
 * through the archive.
 */
class LivePause(private val stepMs: Long = 30_000, private val bufferMs: Long = 30_000) {
    var pausedAtMs: Long? = null
        private set
    var rewindMs: Long = 0
        private set

    fun pause(nowMs: Long) {
        pausedAtMs = nowMs
        rewindMs = 0
    }

    /** One step back. [oldestMs]: the earliest moment in the channel's archive, null when it keeps none. */
    fun rewind(oldestMs: Long?): Boolean {
        val at = pausedAtMs ?: return false
        if (oldestMs == null) return false
        rewindMs = (rewindMs + stepMs).coerceAtMost((at - oldestMs).coerceAtLeast(0))
        return true
    }

    fun resume(nowMs: Long, hasArchive: Boolean): LiveResume {
        val at = pausedAtMs ?: return LiveResume.FromBuffer
        val back = rewindMs
        reset()
        return when {
            back == 0L && nowMs - at < bufferMs -> LiveResume.FromBuffer
            hasArchive -> LiveResume.FromArchive(at - back)
            else -> LiveResume.Live
        }
    }

    fun reset() {
        pausedAtMs = null
        rewindMs = 0
    }
}
