package com.field360.tracker.service

import android.content.BroadcastReceiver
import android.content.Context
import com.field360.tracker.TrackerConfig
import com.field360.tracker.di.TrackerGraph
import com.field360.tracker.domain.model.TrackerEvent
import com.field360.tracker.domain.model.WakeResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Brings the foreground service back when the OS woke this process into existence and
 * there is no service in it, with a session still open.
 *
 * This is the half of the wake path that was missing. A geofence transition and an
 * activity-recognition transition are both registered with the *system* — they outlive
 * the process, and after an OEM kill they are the only thing that still reaches us. But
 * both receivers did nothing with that wake except call [CaptureBus.request], and
 * `CaptureBus` is an in-process `SharedFlow` whose only collector is created in
 * [TrackingService.startSupervision]. Woken into a fresh process, the emit went to no
 * collector at all: the broadcast arrived, the graph was built, and nothing happened.
 *
 * Called only from those two receivers, and that restriction is load-bearing. Receiving
 * a geofencing or activity-recognition transition is on the API 31+ allowlist for
 * starting a foreground service from the background, so `startForegroundService` is legal
 * on this path and is very nearly the only path where it is. [ServiceRestorer] is the
 * fallback for the case where the platform disagrees anyway — an OEM with its own rules,
 * or an allowlist window that closed while the disk read below was in flight.
 *
 * Note what this does NOT do: it does not resurrect a session, and it does not decide
 * whether one should exist. It re-promotes a service for a session that is already open
 * on disk, and returns immediately when there is none.
 */
internal fun BroadcastReceiver.reviveServiceIfNeeded(context: Context) {
    // Read before anything else, so the healthy case — a wake delivered to a process that
    // still has its service — costs one volatile read and no disk touch. Advisory only:
    // between an OS kill and `onDestroy` this is a stale `true` and the revival is
    // skipped, which is the window `BackstopWorker` covers on its own 15-minute tick.
    if (TrackingService.running) return

    val appContext = context.applicationContext
    val graph = TrackerGraph.get(appContext)

    // `goAsync` because the work below opens the database. A receiver's main-thread
    // window is short and this is exactly the kind of I/O that must not run in it.
    val pendingResult = goAsync()
    CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
        try {
            reviveTrackingService(appContext, graph)
        } finally {
            pendingResult.finish()
        }
    }
}

/**
 * The shared body of every allowlisted wake: the two system receivers above, and
 * `Tracker.wake` for a high-priority FCM message.
 *
 * Only for callers holding a background-FGS-start exemption. Anywhere else the start is
 * refused on API 31+ and this degrades to queueing [ServiceRestorer] — correct, but a
 * slower way to reach the same place.
 *
 * @param awaitPromotion wait, briefly, for the service's own `startForeground` before
 *   answering, so a refusal there reads [WakeResult.REFUSED] rather than `REVIVED`. Only
 *   `Tracker.wake` asks: its result goes back to a server deciding whether to push again,
 *   while the receivers ignore it and should not hold their `goAsync` window for nothing.
 */
internal suspend fun reviveTrackingService(
    appContext: Context,
    graph: TrackerGraph,
    awaitPromotion: Boolean = false,
): WakeResult {
    graph.sessions.current() ?: return WakeResult.NO_SESSION
    val config = graph.config.load() ?: TrackerConfig()
    if (!config.service.foregroundService) return WakeResult.DISABLED

    // A geofence, activity-transition or high-priority FCM wake is on the API 31+
    // allowlist for starting a foreground service from the background, so this path has
    // a real chance where most do not — and a fresh budget of fast retries is warranted
    // for the same reason. Cleared before the attempt, so a refusal below is counted as
    // this wake's first rather than inheriting an earlier streak.
    ServiceRestorer.reset()

    // Taken before the start, so the outcome waited for below is this start's or a later
    // one's — never a promotion that had already happened.
    val promotionsBefore = TrackingService.promotions.value.seq

    if (!TrackingService.start(appContext, config.service)) {
        graph.events.tryEmit(
            TrackerEvent.Diagnostic(
                "wake revival refused; falling back to the counted restore path",
            ),
        )
        ServiceRestorer.request(appContext)
        return WakeResult.REFUSED
    }
    if (!awaitPromotion) return WakeResult.REVIVED

    // The command was queued, which is not the service being up. On API 34+ a location-typed
    // service can still be refused at `startForeground`, after `startForegroundService` has
    // returned — field logs from an Infinix on API 36 had `remote wake: REVIVED` followed a
    // moment later by `FGS_START_REFUSED`. The service handles that refusal
    // itself (restore queued, tap-to-resume posted); what is decided here is only what the
    // server is told. No outcome inside the window stays `REVIVED`: the command was
    // accepted and nothing has said otherwise.
    val outcome = withTimeoutOrNull(PROMOTION_WAIT_MS) {
        TrackingService.promotions.first { it.seq > promotionsBefore }
    }
    return if (outcome?.promoted == false) WakeResult.REFUSED else WakeResult.REVIVED
}

/**
 * How long [reviveTrackingService] waits for `startForeground`. Inside `Tracker.wake`'s own
 * 8 s bound with room for the two disk reads before it; a cold start normally promotes in
 * well under that, and the platform's own deadline for it is about ten seconds.
 */
private const val PROMOTION_WAIT_MS = 5_000L
