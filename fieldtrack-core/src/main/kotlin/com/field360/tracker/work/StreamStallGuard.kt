package com.field360.tracker.work

import com.field360.tracker.capture.StreamProbe
import com.field360.traker.geo.port.Clock

/**
 * Decides when a registered location stream that has gone silent mid-drive gets rebuilt.
 *
 * [Watchdog] answers a different question. It reports a tracker that has delivered *nothing*
 * for `deadTrackerMovingMin` (30 minutes, doubled under battery saver) and then only reports
 * it. A stream that stops delivering while the user is moving draws a straight line on the
 * map the whole time, and before this nothing in the process acted on it. Every path that
 * rebuilds a request is a cadence change, and a silent stream produces no fixes to change the
 * cadence. Field logs from 2026-11-02 had a device sit at the 4 s tier, `MOVING`, for 13
 * minutes with nothing delivered. The only thing that noticed was a server push, and only
 * because the server had stopped receiving pings.
 *
 * Judged on the stream's own fixes ([StreamProbe]), never on the watchdog's raw-fix clock.
 * That clock also counts one-shots, so the forced fix sent with a recovery would read as the
 * stream coming back. The next tick would then call it healthy and reset the backoff.
 *
 * Backed off, because a silence can be real: a long tunnel, an underground car park the
 * motion layer has not yet called a stop. The first attempt goes the tick the stall is seen.
 * Each further one waits [BACKOFF_MS] for its level, capped at the last entry. The level
 * survives a recovery and is forgiven only after [FORGIVE_AFTER_MS] with no attempt, so a
 * stream that comes back for one fix and stalls again cannot buy a rebuild every tick.
 *
 * Pure given a clock. Called from the watchdog tick only, so it needs no locking beyond
 * [reset], which the service's teardown may call from another thread.
 */
internal class StreamStallGuard(private val clock: Clock) {

    internal sealed interface Decision {
        /** Nothing to do. */
        object None : Decision

        /** Rebuild the request and force a fix. [attempt] counts from 1 within this stall. */
        data class Recover(val attempt: Int, val probe: StreamProbe) : Decision

        /**
         * The stream delivered a fix captured after this stall's first rebuild.
         *
         * @property silentMs from the start of the silence to that fix's capture.
         * @property attempts rebuilds this stall took.
         */
        data class Recovered(val attempts: Int, val silentMs: Long) : Decision
    }

    private class Episode(val silenceStartNanos: Long, val firstAttemptNanos: Long) {
        var attempts: Int = 0
    }

    private var episode: Episode? = null

    /** Rebuilds without a sustained recovery in between; picks the next gap from [BACKOFF_MS]. */
    private var level: Int = 0

    private var lastAttemptNanos: Long? = null

    /**
     * @param watching whether the motion state expects the stream to be delivering. `false`
     *   closes any open stall without a verdict, because a stop explains the silence.
     * @param probe the stream's state, `LocationStreamController.probe()`; `null` where no
     *   request is owed (no session, or capture suspended).
     */
    @Synchronized
    fun evaluate(watching: Boolean, probe: StreamProbe?): Decision {
        if (!watching || probe == null) {
            episode = null
            return Decision.None
        }
        val now = clock.elapsedRealtimeNanos()

        val open = episode
        if (open != null) {
            val newest = probe.newestFixNanos
            if (newest != null && newest > open.firstAttemptNanos) {
                episode = null
                return Decision.Recovered(
                    attempts = open.attempts,
                    silentMs = ((newest - open.silenceStartNanos) / NANOS_PER_MS).coerceAtLeast(0),
                )
            }
        }

        // Includes the grace a rebuilt request gets. Within it the stall stays open with no
        // verdict, because only a fix the new request delivers can close it.
        if (!probe.stalled) return Decision.None

        val last = lastAttemptNanos
        if (open == null && last != null && now - last >= FORGIVE_AFTER_MS * NANOS_PER_MS) level = 0
        if (last != null && level > 0) {
            val gapMs = BACKOFF_MS[(level - 1).coerceAtMost(BACKOFF_MS.lastIndex)]
            if (now - last < gapMs * NANOS_PER_MS) return Decision.None
        }

        val current = open ?: Episode(
            silenceStartNanos = now - probe.silenceMs * NANOS_PER_MS,
            firstAttemptNanos = now,
        ).also { episode = it }
        current.attempts++
        level++
        lastAttemptNanos = now
        return Decision.Recover(current.attempts, probe)
    }

    @Synchronized
    fun reset() {
        episode = null
        level = 0
        lastAttemptNanos = null
    }

    internal companion object {
        /**
         * Wait before the next rebuild, by the number already made: 2, 4, 8, then every 15
         * minutes. Two minutes is enough for a rebuilt request to produce its first fix, so the
         * second attempt is never made against a request that is still warming up.
         */
        val BACKOFF_MS: LongArray = longArrayOf(120_000L, 240_000L, 480_000L, 900_000L)

        /** Time with no rebuild after which a new stall starts again at the first gap. */
        const val FORGIVE_AFTER_MS: Long = 900_000L

        private const val NANOS_PER_MS = 1_000_000L
    }
}
