package com.field360.tracker.service

import android.content.Context
import androidx.work.WorkInfo
import com.field360.tracker.TrackerConfig
import com.field360.tracker.sdkLog
import com.field360.tracker.sdkWarn
import com.field360.tracker.domain.model.TrackerEvent
import com.field360.tracker.domain.repository.SessionRepository
import com.field360.traker.geo.port.Clock
import com.field360.traker.geo.model.MotionState
import com.field360.traker.geo.port.TrackLogger
import com.field360.tracker.domain.model.ErrorCode
import com.field360.tracker.capture.LocationStreamController
import com.field360.tracker.data.platform.PowerAudit
import com.field360.tracker.domain.usecase.ResumeCaptureUseCase
import com.field360.tracker.domain.usecase.ResumeOutcome
import com.field360.tracker.domain.usecase.ResumeTrigger
import com.field360.tracker.domain.usecase.StopTrackingUseCase
import com.field360.tracker.integrity.internal.IntegrityMonitor
import com.field360.tracker.motion.MotionController
import com.field360.tracker.permission.BackgroundRestrictions
import com.field360.tracker.permission.ProviderStateMonitor
import com.field360.tracker.work.BackstopWorker
import com.field360.tracker.work.PipelineResumeGuard
import com.field360.tracker.work.StreamStallGuard
import com.field360.tracker.work.SyncScheduler
import com.field360.tracker.work.Watchdog
import com.field360.tracker.work.WorkManagerAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.time.Duration.Companion.milliseconds

/**
 * The in-service supervision loops: liveness every `watchdogIntervalMs` (60 s by default),
 * everything more expensive every `healthLoopMs` (two minutes).
 *
 * Its job is to notice the failures nothing else reports: a periodic worker stuck in
 * `FAILED`/`CANCELLED`, a heartbeat alarm whose chain was broken by a kill, a session that
 * ended while the service kept running, a tracker that has gone quiet. The reference runs
 * the slow loop at the same cadence (`AttendanceLoggerService.kt:442-451`, `:1041`).
 *
 * Note what it structurally cannot do: report its own absence. It runs *inside*
 * [TrackingService], so a process the OEM killed takes this with it. That is what
 * [ServiceHeartbeat] and `BackstopWorker` are for — see [start] for the split, and
 * [ServiceRestorer] for what happens when the answer is "restore the service".
 */
internal class
HealthLoop(
    private val context: Context,
    private val sessions: SessionRepository,
    private val clock: Clock,
    private val events: MutableSharedFlow<TrackerEvent>,
    private val watchdog: Watchdog,
    private val motionController: MotionController,
    private val providerState: ProviderStateMonitor,
    private val syncScheduler: SyncScheduler,
    private val logger: TrackLogger,
    private val integrityMonitor: IntegrityMonitor,
    private val stopTracking: StopTrackingUseCase,
    private val powerAudit: PowerAudit,
    private val streamController: LocationStreamController,
    private val resumeCapture: ResumeCaptureUseCase,
) {

    private var job: Job? = null

    /** Rebuilds a stream that has gone silent while moving. See [checkStreamStall]. */
    private val stallGuard = StreamStallGuard(clock)

    /** Paces the resume retries for a service with no pipeline. See [ensurePipeline]. */
    private val resumeGuard = PipelineResumeGuard(clock)

    /** Monotonic timestamp of the last integrity evaluation; `0` = not evaluated in this loop. */
    private var lastIntegrityCheckNanos: Long = 0

    /** Last reported background-restriction state, so only the edges are announced. */
    private var lastRestrictions: BackgroundRestrictions? = null

    /**
     * Two loops on two clocks, and the split is the point.
     *
     * `ServiceConfig.watchdogIntervalMs` documents itself as the watchdog's cadence and
     * `PERMISSIONS.md` §7 lists the watchdog at "60 s". Neither was true: the watchdog was
     * ticked from inside [runCheck], so it actually ran at `healthLoopMs` — 120 s by
     * default — and `watchdogIntervalMs` drove only the motion clock and the notification's
     * sync line. Every liveness decision in the SDK was therefore taken at half the rate it
     * was configured for, which on a device that kills the service is the difference
     * between one missed fix interval and two.
     *
     * They are separated rather than merged upward because they cost different amounts.
     * The watchdog is one indexed session read and some arithmetic on a monotonic clock;
     * [runCheck] queries `WorkManager`, may run the whole integrity probe list, and asks the
     * sync scheduler to consider a drain. Running the expensive one at the fast cadence to
     * fix the cheap one would be a battery regression dressed as a bug fix.
     */
    fun start(scope: CoroutineScope, config: TrackerConfig, onSessionClosed: () -> Unit) {
        job?.cancel()
        // Idempotent, so the per-start-command restart of this loop keeps the window open.
        if (config.service.powerReportIntervalMin > 0) powerAudit.start()
        job = scope.launch {
            // Liveness, on the cadence the config actually names.
            launch {
                while (isActive) {
                    delay(config.service.watchdogIntervalMs.milliseconds)
                    withContext(NonCancellable) { runWatchdog(config) }
                }
            }

            // Everything that touches WorkManager, the integrity probes or the network.
            launch {
                while (isActive) {
                    delay(config.service.healthLoopMs.milliseconds)
                    withContext(NonCancellable) { runCheck(config, onSessionClosed) }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        lastIntegrityCheckNanos = 0
        lastRestrictions = null
        stallGuard.reset()
        resumeGuard.reset()
        powerAudit.stop()
    }

    /**
     * The fast tick: is tracking actually alive, and if not, act.
     *
     * Deliberately *not* the place that stops a service with no session — that is a
     * teardown decision and it belongs with the rest of them in [runCheck]. All this does
     * with a closed session is decline to judge one.
     */
    private suspend fun runWatchdog(config: TrackerConfig) {
        if (sessions.current() == null) return

        val motionState = motionController.motionState
        val action = watchdog.tick(
            config = config.service,
            serviceRunning = TrackingService.running,
            hasOpenSession = true,
            // A moving user is judged on the tighter threshold; a parked one is expected
            // to be quiet, so the two cases cannot share a limit (EC-70).
            moving = motionState == MotionState.MOVING,
            powerSave = providerState.state.value.powerSaveMode,
        )
        if (action == Watchdog.Action.RestoreService) {
            // Counted and backed off — see `ServiceRestorer`. Straight at
            // `RestoreWorker.enqueueExpedited`, this was one half of a loop with
            // `TrackingService.promoteToForeground`.
            ServiceRestorer.request(context)
            return
        }
        // A service the watchdog is still waiting to restore has no stream worth rebuilding.
        if (!TrackingService.running) return
        // Nor does a service with no pipeline behind it: there is no request to judge.
        if (!ensurePipeline()) return
        checkStreamStall(motionState)
    }

    /**
     * Resumes capture when the service is up and a session is open but nothing is recording.
     *
     * The service's start command runs the resume once. If that one call did nothing, nothing
     * ran it again. The watchdog saw a live service and a fresh-enough heartbeat, the stall
     * check saw no request to judge, and every remote wake answered `ALIVE`. A 2026-12-09 OPPO
     * log shows the result: the sticky restart after an OEM kill brought the service back with
     * no `capture resumed` line, and the stream stayed off for 76 minutes until the host
     * started a new session. Retried with [PipelineResumeGuard]'s backoff. Every attempt is a
     * `Diagnostic`, so the next such log says which exit the resume took.
     *
     * @return whether a pipeline is running after this tick.
     */
    private suspend fun ensurePipeline(): Boolean {
        val decision = resumeGuard.evaluate(resumeCapture.isPipelineRunning)
        if (decision !is PipelineResumeGuard.Decision.Attempt) return resumeCapture.isPipelineRunning

        val outcome = resumeCapture(ResumeTrigger.HEALTH_CHECK)
        val message = "Capture pipeline missing for the open session while the service is up " +
            "(seen for ${decision.missingForMs / MS_PER_S} s); resume attempt ${decision.attempt}: $outcome"
        sdkWarn { logger.w(TAG, message) }
        events.tryEmit(TrackerEvent.Diagnostic(message))
        if (outcome == ResumeOutcome.RESUMED) resumeGuard.reset()
        return resumeCapture.isPipelineRunning
    }

    /**
     * Rebuilds the location request, and forces one fix, when the stream has gone silent
     * while the user is moving.
     *
     * Only in `MOVING` and `STOP_PENDING`. Those are the states where a silent stream
     * draws a straight line, and where the device is not in deep Doze. A parked device on
     * the parked tier is expected to be quiet. Rebuilding it on a timer would spend battery
     * on the case that needs it least, and leaving `STATIONARY` already rebuilds the request
     * through the tier change.
     *
     * Both remedies, because neither is known to be enough alone. The rebuild makes the
     * provider re-evaluate a request it has stopped serving, and its flush hands over any
     * batch the provider is still holding. The one-shot gets a position now, rather than at
     * the rebuilt request's first fix. The one-shot goes through [CaptureBus], so it keeps
     * `OneShotProvider`'s overlap guard and failure cap.
     *
     * Both outcomes go on the event stream as a `Diagnostic`, so a device log can tell a
     * silent provider (last callback old) from late batches the mapper's age gate is
     * dropping (last callback recent, newest fix old).
     */
    private fun checkStreamStall(motionState: MotionState) {
        val watching = motionState == MotionState.MOVING || motionState == MotionState.STOP_PENDING
        when (val decision = stallGuard.evaluate(watching, streamController.probe())) {
            is StreamStallGuard.Decision.Recover -> {
                val message = "Stream stall ($motionState): ${decision.probe.describe()}; " +
                    "re-registering, attempt ${decision.attempt}"
                sdkWarn { logger.w(TAG, message) }
                events.tryEmit(TrackerEvent.Diagnostic(message))
                streamController.reregister()
                CaptureBus.request()
            }

            is StreamStallGuard.Decision.Recovered -> {
                val message = "Stream recovered: fix after ${decision.silentMs / MS_PER_S} s silent, " +
                    "${decision.attempts} re-registration(s)"
                sdkLog { logger.d(TAG, message) }
                events.tryEmit(TrackerEvent.Diagnostic(message))
            }

            StreamStallGuard.Decision.None -> Unit
        }
    }

    private suspend fun runCheck(config: TrackerConfig, onSessionClosed: () -> Unit) {
        val session = sessions.current()
        if (session == null) {
            // No session but the service is alive — stop rather than burn battery.
            sdkLog { logger.d(TAG, "No open session; stopping service") }
            onSessionClosed()
            return
        }

        ensureBackstopAlive(config)
        ensureHeartbeatArmed(config)
        reportRestrictionChanges()

        // A device can be rooted, hooked or handed a fake-GPS app *during* a session, and
        // a check that only ran at start() would be one reboot behind the attacker. Costed
        // deliberately: at the default fifteen minutes this is ~120 evaluations a month.
        if (integrityBlocked(config)) {
            onSessionClosed()
            return
        }

        // Spec §3.4 step 3 and §12.2 check 3: rows queued, or the last sync gone stale,
        // means run the queue. A no-op unless the host configured sync with autoSync on.
        syncScheduler.onSupervisionTick()

        // On this loop rather than a timer of its own: a report must never be the reason
        // the device woke up.
        powerAudit.reportIfDue(config.service.powerReportIntervalMin)?.let {
            events.tryEmit(TrackerEvent.PowerReported(it))
        }

        // Health is judged first; the heartbeat then records that the loop is alive.
        events.tryEmit(TrackerEvent.Heartbeat(clock.wallTimeMs()))
    }

    /**
     * Re-evaluates device integrity at `SecurityConfig.recheckIntervalMs` and tears the
     * session down on a `BLOCK` verdict.
     *
     * Stopping goes through [StopTrackingUseCase] rather than just killing the service:
     * the session has to be closed, the stream released and the sensors disarmed, or the
     * SDK leaves a half-live capture stack behind on exactly the device it just decided
     * not to trust.
     */
    private suspend fun integrityBlocked(config: TrackerConfig): Boolean {
        val interval = config.security.recheckIntervalMs
        if (interval <= 0L) return false

        val now = clock.elapsedRealtimeNanos()
        if (lastIntegrityCheckNanos != 0L &&
            (now - lastIntegrityCheckNanos) / NANOS_PER_MS < interval
        ) {
            return false
        }
        lastIntegrityCheckNanos = now

        val report = withContext(Dispatchers.IO) { integrityMonitor.evaluate(config.security) }
        if (!report.blocked) return false

        val message = "Device integrity check failed mid-session: ${report.describeBlocking()}"
        sdkWarn { logger.w(TAG, message) }
        events.tryEmit(TrackerEvent.Error(ErrorCode.DEVICE_INTEGRITY_BLOCKED, message))
        stopTracking()
        return true
    }

    /**
     * WorkManager periodic work can land in `FAILED` or `CANCELLED` and then simply
     * never run again — silent, and the backstop is precisely the thing you rely on
     * when the stream has already failed. Re-enqueue it (EC-71).
     */
    private suspend fun ensureBackstopAlive(config: TrackerConfig) {
        // Flow variant so no ListenableFuture/Guava bridge is pulled into the AAR.
        val infos = runCatching {
            WorkManagerAccess.get(context)
                .getWorkInfosForUniqueWorkFlow(BackstopWorker.NAME)
                .first()
        }.getOrNull() ?: return

        val healthy = infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
        if (!healthy) {
            sdkWarn { logger.w(TAG, "Backstop work not alive (${infos.map { it.state }}); re-enqueuing") }
            BackstopWorker.enqueue(context, config.service.backstopIntervalMin)
        }
    }

    /**
     * Re-arms the heartbeat alarm on every slow tick.
     *
     * The same argument as [ensureBackstopAlive], for a mechanism that fails differently.
     * An alarm is one-shot and self-perpetuating, so the chain has exactly one way to break
     * — a tick that was delivered but whose re-arm did not happen, because the process was
     * killed in the window between the two — and after that it is gone for the rest of the
     * session with nothing to notice. This is what notices. Cheap, idempotent, and it
     * cannot stack: `schedule` replaces the pending alarm rather than adding one.
     */
    private fun ensureHeartbeatArmed(config: TrackerConfig) {
        ServiceHeartbeat.schedule(context, config.service)
    }

    /**
     * Says so when the OS's opinion of this app's background rights *changes* mid-session.
     *
     * On the edge only, never on the level. The standby bucket demotes as an app goes
     * unused and an OEM battery manager can move an app to "Restricted" hours into a shift,
     * so this genuinely moves during a session — and it is the moment it moves that
     * explains the gap that starts right afterwards. Reporting the level instead would put
     * the same line on the event stream every two minutes for the whole session, which is
     * how a real signal becomes something hosts filter out.
     *
     * `CaptureLauncher` reports the opening state once, so the first observation here is a
     * change from that rather than a repeat of it.
     */
    private fun reportRestrictionChanges() {
        val now = BackgroundRestrictions.read(context)
        if (now == lastRestrictions) return
        lastRestrictions = now
        sdkWarn { logger.w(TAG, now.describe()) }
        events.tryEmit(TrackerEvent.Diagnostic(now.describe()))
    }

    private companion object {
        const val TAG = "HealthLoop"
        const val NANOS_PER_MS = 1_000_000L
        const val MS_PER_S = 1_000L
    }
}
