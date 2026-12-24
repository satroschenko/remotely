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
        private val PLAYSEEK = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)

        /** Null for an address that is not a live one of Zala's. */
        fun of(liveUrl: String): TimeshiftAddress? =
            if (LIVE in liveUrl) TimeshiftAddress(liveUrl.replace(LIVE, "tstv_hls.zte.com")) else null
    }
}
