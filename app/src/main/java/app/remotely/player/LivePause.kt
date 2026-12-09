package app.remotely.player

/** How live TV goes on after a pause. */
sealed interface LiveResume {
    /** The picture goes on from where it stood: the live stream still holds that moment. */
    data object FromBuffer : LiveResume
    /** The live stream still holds the moment: seek to [positionMs] in its window and go on from there. */
    data class InLive(val positionMs: Long) : LiveResume
    /** The programme goes on through the archive from [wallMs], wall clock of the picture. */
    data class FromArchive(val wallMs: Long) : LiveResume
    /** The channel keeps no archive: back on air. */
    data object Live : LiveResume
}

/**
 * Live TV on pause, from the remote or the phone's button. Times are those of the picture, which runs some
 * 40 s behind the clock on Zala. The live stream keeps its last minute or so: a moment still inside it (with
 * [marginMs] to spare, the window slides on while standing) goes on in the live stream itself, without the
 * archive and its reconnections; anything older goes through the archive. ◀ on pause steps [stepMs] further
 * back, never past the oldest moment the archive keeps.
 */
class LivePause(
    private val stepMs: Long = 30_000,
    private val marginMs: Long = 10_000,
    private val bufferMs: Long = 30_000,
) {
    /** The picture's moment when paused; null while it plays. */
    var pausedAtMs: Long? = null
        private set
    var rewindMs: Long = 0
        private set
    private var pausedClockMs = 0L
    /** Where the live stream's window began when paused, picture time; null when the stream does not tell. */
    private var windowStartMs: Long? = null

    /** [pictureMs]: the moment on screen, null when the stream does not tell; [windowPositionMs]: the player's place in the live window. */
    fun pause(nowMs: Long, pictureMs: Long?, windowPositionMs: Long) {
        pausedAtMs = pictureMs ?: nowMs
        windowStartMs = pictureMs?.let { it - windowPositionMs }
        pausedClockMs = nowMs
        rewindMs = 0
    }

    /** One step back. [oldestMs]: the earliest moment in the channel's archive, null when it keeps none. */
    fun rewind(oldestMs: Long?): Boolean {
        val at = pausedAtMs ?: return false
        if (oldestMs == null) return false
        rewindMs = (rewindMs + stepMs).coerceAtMost((at - oldestMs).coerceAtLeast(0))
        return true
    }

    fun resume(nowMs: Long, hasArchive: Boolean): LiveResume = preview(nowMs, hasArchive).also { reset() }

    /** Where going on now would land, the pause kept: to show that frame while still standing. */
    fun preview(nowMs: Long, hasArchive: Boolean = true): LiveResume {
        val at = pausedAtMs ?: return LiveResume.FromBuffer
        val back = rewindMs
        val start = windowStartMs
        val waited = nowMs - pausedClockMs
        val target = at - back
        if (start != null) {
            val inWindow = target - (start + waited)
            if (inWindow >= marginMs) return if (back == 0L) LiveResume.FromBuffer else LiveResume.InLive(inWindow)
        } else if (back == 0L && waited < bufferMs) {
            return LiveResume.FromBuffer
        }
        return if (hasArchive) LiveResume.FromArchive(target) else LiveResume.Live
    }

    fun reset() {
        pausedAtMs = null
        windowStartMs = null
        rewindMs = 0
    }
}
