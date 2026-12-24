package app.remotely.data.archive

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** A channel's timeshift («отложенный просмотр»): its live address turned the way the official client does it. */
class TimeshiftAddress private constructor(private val dash: String) {
    /** The HLS master playlist from [ms] on. */
    fun hlsFrom(ms: Long): String = dashFrom(ms).replace("/manifest.mpd", "/index.m3u8")

    /** The DASH manifest from [ms] on. */
    fun dashFrom(ms: Long): String = "$dash&playseek=${PLAYSEEK.format(Instant.ofEpochMilli(ms))}-"

    companion object {
        private const val LIVE = "live_hls.zte.com"
        /**
         * Asked for a moment 100 to 120 minutes ago, Zala gives its latest 100 minutes instead; asked for an earlier
         * one, it begins where it should (checked on three channels, 24.12.2026). The bounds have some room.
         */
        private const val DEAF_FROM_MS = 95 * 60_000L
        private const val DEAF_TO_MS = 122 * 60_000L
        private val PLAYSEEK = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)

        /** The moment to ask for so that the answer has [ms] in it. */
        fun reaching(ms: Long, nowMs: Long): Long = if (nowMs - ms in DEAF_FROM_MS..DEAF_TO_MS) nowMs - DEAF_TO_MS else ms

        /** Null for an address that is not a live one of Zala's. */
        fun of(liveUrl: String): TimeshiftAddress? =
            if (LIVE in liveUrl) TimeshiftAddress(liveUrl.replace(LIVE, "tstv_hls.zte.com")) else null
    }
}
