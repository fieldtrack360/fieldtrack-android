package com.field360.tracker.service

import android.content.Context
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.field360.tracker.di.TrackerGraph
import com.field360.tracker.domain.model.TrackerEvent
import com.field360.tracker.domain.model.WakeResult
import com.field360.tracker.domain.usecase.ResumeOutcome
import com.field360.tracker.domain.usecase.ResumeTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The body of `Tracker.wake` — a wake from outside the device, normally a high-priority
 * FCM data message the server sends when an open shift has gone quiet.
 *
 * Exists because the two system wakes — geofence and activity transition — both depend on
 * the user moving, and the gaps they leave are exactly the ones a server can see and a
 * device cannot: a process frozen by an OEM battery manager, or parked in Doze, uploads
 * nothing and notices nothing. A high-priority FCM message pierces Doze and, on API 31+,
 * is an exemption for starting a foreground service from the background, so it can do
 * what `reviveServiceIfNeeded` does for the receivers.
 *
 * What it cannot do: reach an app the OEM has **force-stopped**. Android does not deliver
 * FCM to a stopped package until the user opens it again. That case is still covered only
 * by the device being exempt from battery optimisation.
 */
internal object RemoteWake {

    /**
     * Upper bound on the blocking call. FCM gives `onMessageReceived` about 10 seconds
     * (and the FGS-start exemption window is of the same order); a wake that has not
     * finished its one database read by then will not make it anyway.
     */
    private const val TIMEOUT_MS = 8_000L

    /**
     * How young a process must be for a running service to count as revived by this
     * wake. FCM delivers within a few seconds of the cold start it causes; anything
     * older was alive before the message was sent.
     */
    private const val FRESH_PROCESS_MS = 30_000L

    fun wake(context: Context): WakeResult {
        val appContext = context.applicationContext
        val graph = TrackerGraph.get(appContext)

        // Blocking the main thread on a database read is an ANR, so a main-thread caller
        // gets the work fire-and-forget instead. FCM never calls on main; this is for the
        // host that wires the wake somewhere else.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                report(graph, run(appContext, graph))
            }
            return WakeResult.DISPATCHED
        }

        val result = runBlocking {
            withTimeoutOrNull(TIMEOUT_MS) { run(appContext, graph) }
        } ?: WakeResult.TIMED_OUT
        report(graph, result)
        return result
    }

    private suspend fun run(appContext: Context, graph: TrackerGraph): WakeResult {
        val result = when {
            !locationAvailable(graph) -> locationOff(graph)

            // Advisory, as everywhere it is read: between an OS kill and `onDestroy` it is a
            // stale `true`, the capture below reaches no collector, and `BackstopWorker` is
            // what recovers. Accepted rather than probed — there is no cheap probe that is
            // any less stale.
            TrackingService.running -> runningService(graph)

            else -> {
                graph.powerAudit.onRemoteWake(oneShotSkipped = false)
                reviveTrackingService(appContext, graph, awaitPromotion = true)
            }
        }
        // Whatever happened above, a queued backlog is what the server is missing.
        graph.syncScheduler.onRemoteWake()
        return result
    }

    /**
     * The service is up. Makes sure capture is too, then forces a fix unless the stream is
     * already delivering.
     *
     * A running service is not a running capture. The sticky restart after an OEM kill brings
     * the service back, and the pipeline comes with it only if the start command's resume
     * actually ran. When it did not, this branch used to answer `ALIVE` and request a one-shot
     * into a pipeline that was not there, every push, for as long as the gap lasted. A
     * 2026-12-09 OPPO log had seven such `ALIVE`s over 76 minutes with the stream off. The
     * resume now runs here first, and a wake that restarted capture reports `REVIVED`.
     */
    private suspend fun runningService(graph: TrackerGraph): WakeResult {
        val resume = if (graph.resumeCapture.isPipelineRunning) {
            null
        } else {
            // NonCancellable: the wake runs under a timeout, and a launch cancelled halfway
            // would leave part of a pipeline registered. Past the timeout the wake reports
            // `TIMED_OUT`, but the resume it started still finishes.
            withContext(NonCancellable) { graph.resumeCapture(ResumeTrigger.REMOTE_WAKE) }
        }
        if (resume == ResumeOutcome.NO_SESSION) {
            // The session closed between the service's start and this wake. No fix is owed.
            graph.powerAudit.onRemoteWake(oneShotSkipped = true)
            return WakeResult.NO_SESSION
        }

        // After the resume, so the forced fix lands in a live pipeline. A pipeline this wake
        // just launched has delivered nothing yet, so the fix is always forced then.
        //
        // A stream that is visibly delivering already gives the server what a forced fix
        // would — the same pipeline judges both, and on a parked device rejects both. The
        // servers this was built for push every few minutes for as long as the device is
        // idle, so each skipped one-shot is a GNSS session saved for every push, all shift.
        // The sync drain in [run] still runs either way.
        val delivering = graph.streamController.isDelivering(graph.watchdog.rawFixAgeMs())
        if (!delivering) CaptureBus.request()
        graph.powerAudit.onRemoteWake(oneShotSkipped = delivering)

        return when {
            resume == ResumeOutcome.RESUMED -> WakeResult.REVIVED
            // A wake delivered to a dead package starts the process first, and process start
            // resumes the open session before `onMessageReceived` runs — so the service is up
            // by the time we look. Reporting that as ALIVE files every OEM-kill recovery as
            // "was fine all along", which is the opposite of what the server needs to know. A
            // process this young had no service when the wake was sent.
            processIsFresh() -> WakeResult.REVIVED
            // Includes a resume that could not run (`BUSY`, `NO_CONFIG`, `NO_PERMISSION`).
            // Each of those has already said why on the event stream.
            else -> WakeResult.ALIVE
        }
    }

    /**
     * Whether any provider is switched on, read fresh rather than from the monitor's last
     * state: in a process this wake just cold-started the monitor has not looked yet, and
     * its constructor default reads every provider as off.
     */
    private fun locationAvailable(graph: TrackerGraph): Boolean {
        val monitor = graph.providerStateMonitor
        monitor.refresh()
        return monitor.state.value.canLocate()
    }

    /**
     * Location services are off, so neither half of a wake can produce anything.
     *
     * The forced fix cannot land: with every provider off it is a 30-second wait for a
     * guaranteed `FIX_TIMEOUT`. The revival is worse — field logs from an Infinix on API 36
     * show each wake in this state cold-starting the process and having the location-typed
     * service refused three or four times (`FGS_START_REFUSED`), every three minutes, for as
     * long as the server kept pushing. A running service is left as it is: `CaptureGate`
     * already holds it suspended and rearms it when the providers return.
     *
     * Reported as its own result so the server can stop pushing a device whose user has
     * switched location off — a push cannot fix that, and the next one costs the same.
     * The upload drain still runs: what was recorded before the switch went off is what
     * the server is missing.
     */
    private suspend fun locationOff(graph: TrackerGraph): WakeResult {
        graph.powerAudit.onRemoteWake(oneShotSkipped = true)
        // A wake never speaks for a session that does not exist, location or not.
        if (!TrackingService.running && graph.sessions.current() == null) return WakeResult.NO_SESSION
        return WakeResult.LOCATION_OFF
    }

    private fun processIsFresh(): Boolean =
        SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() < FRESH_PROCESS_MS

    private fun report(graph: TrackerGraph, result: WakeResult) {
        graph.events.tryEmit(TrackerEvent.Diagnostic("remote wake: ${result.name}"))
    }
}
