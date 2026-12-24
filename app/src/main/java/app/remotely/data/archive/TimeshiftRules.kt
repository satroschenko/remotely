package app.remotely.data.archive

import kotlin.math.abs

/** What Zala's timeshift answers with, checked on 24.12.2026. */
object TimeshiftRules {
    /** An answer begins up to 18 s later than asked, and slides while it is on its way: asked for so much earlier. */
    const val LEAD_MS = 30_000L
    /** The archive's edge is up to 67 s behind the clock. */
    const val EDGE_MS = 90_000L
    /** An answer reaches so far from the moment asked for: 100 minutes, on 5 channels of 134 it is 90. */
    private val REACHES_MS = listOf(100 * 60_000L, 90 * 60_000L)
    private const val SLACK_MS = 40_000L

    /** Asked for a moment 100 to 120 minutes ago, it gives its latest 100 minutes instead. The bounds have some room. */
    private const val DEAF_FROM_MS = 95 * 60_000L
    private const val DEAF_TO_MS = 122 * 60_000L

    /** The moment to ask for so that the answer has [ms] in it. */
    fun askFor(ms: Long, nowMs: Long): Long =
        (ms - LEAD_MS).let { if (nowMs - it in DEAF_FROM_MS..DEAF_TO_MS) nowMs - DEAF_TO_MS else it }

    /**
     * Whether the answer to [askedMs] can be trusted. A server that has lost some minutes of the broadcast closes up
     * the rest and dates it as if nothing were missing: under 13:01 there is 13:16. Nothing in the answer tells where,
     * but it begins late or ends too soon. (Ten minutes lost on a channel of 100 pass for a channel of 90.)
     */
    fun isWhole(askedMs: Long, startMs: Long, endMs: Long, nowMs: Long): Boolean =
        startMs <= askedMs + LEAD_MS && (endMs >= nowMs - EDGE_MS || REACHES_MS.any { abs(endMs - askedMs - it) <= SLACK_MS })

    /**
     * An address always leads to the same group of servers, and only trying tells which. Half of them or more may
     * have lost something: so many addresses are tried for a whole answer.
     */
    const val TRIES = 8
}
