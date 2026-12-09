package com.field360.tracker.work

import com.field360.traker.geo.port.Clock

/**
 * Decides when the health loop retries the capture resume for a session that is open, with
 * the service up, and no capture pipeline behind it.
 *
 * The service's start command is the only place that resume used to run. It runs once per
 * start command, so a resume that did nothing at that moment was never tried again. The
 * service was up, so the watchdog had nothing to restore and every remote wake answered
 * `ALIVE`, and nothing recorded until the host started a new session. A device log from
 * 2026-12-09 (OPPO) had 76 minutes of exactly that after an OEM kill.
 *
 * The first attempt goes on the tick the gap is seen. Further attempts back off by
 * [BACKOFF_MS], capped at its last entry. A resume that cannot succeed yet (permission
 * revoked, no persisted config) then costs one database read every 15 minutes, not one a
 * minute, and the log gets one line per attempt, not a flood. A running pipeline resets
 * everything, so the next gap starts again at the first step.
 *
 * Pure given a clock. Called from the watchdog tick only, so it needs no locking beyond
 * [reset], which the service's teardown may call from another thread.
 */
internal class PipelineResumeGuard(private val clock: Clock) {

    internal sealed interface Decision {
        /** Nothing to do: the pipeline is running, or the next attempt is not due yet. */
        object None : Decision

        /**
         * Resume now.
         *
         * @property attempt counts from 1 within this gap.
         * @property missingForMs how long the health loop has seen no pipeline. It is a lower
         *   bound: the gap may have started before the loop's first look.
         */
        data class Attempt(val attempt: Int, val missingForMs: Long) : Decision
    }

    private var missingSinceNanos: Long? = null
    private var attempts: Int = 0
    private var lastAttemptNanos: Long? = null

    /** @param pipelineRunning `ResumeCaptureUseCase.isPipelineRunning`, read this tick. */
    @Synchronized
    fun evaluate(pipelineRunning: Boolean): Decision {
        if (pipelineRunning) {
            clear()
            return Decision.None
        }
        val now = clock.elapsedRealtimeNanos()
        val since = missingSinceNanos ?: now.also { missingSinceNanos = it }

        val last = lastAttemptNanos
        if (last != null) {
            val gapMs = BACKOFF_MS[(attempts - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
            if (now - last < gapMs * NANOS_PER_MS) return Decision.None
        }

        attempts++
        lastAttemptNanos = now
        return Decision.Attempt(attempts, (now - since) / NANOS_PER_MS)
    }

    @Synchronized
    fun reset() = clear()

    private fun clear() {
        missingSinceNanos = null
        attempts = 0
        lastAttemptNanos = null
    }

    internal companion object {
        /**
         * Wait before the next attempt, by the number already made: 1, 2, 4, 8, then every 15
         * minutes. The first retry comes one watchdog tick later, because the commonest
         * reason to skip (`start()` or `stop()` holding the lifecycle lock) is over by then.
         */
        val BACKOFF_MS: LongArray = longArrayOf(60_000L, 120_000L, 240_000L, 480_000L, 900_000L)

        private const val NANOS_PER_MS = 1_000_000L
    }
}
