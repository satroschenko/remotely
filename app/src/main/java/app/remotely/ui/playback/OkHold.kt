package app.remotely.ui.playback

enum class OkAction { SHORT, HOLD }

/**
 * OK on the remote: a short press acts on release, a held one (the remote repeats the key) acts once while held
 * and its release does nothing. A release without a press seen here — say the press closed a dialog — is ignored.
 */
class OkHold {
    private var pressed = false
    private var held = false

    fun down(repeat: Boolean): OkAction? {
        if (!repeat) {
            pressed = true
            held = false
            return null
        }
        if (!pressed || held) return null
        held = true
        return OkAction.HOLD
    }

    fun up(): OkAction? {
        val short = pressed && !held
        pressed = false
        held = false
        return if (short) OkAction.SHORT else null
    }
}
