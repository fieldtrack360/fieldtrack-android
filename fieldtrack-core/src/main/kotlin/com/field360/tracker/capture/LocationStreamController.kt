package com.field360.tracker.capture

import com.field360.tracker.GeolocationConfig
import com.field360.tracker.TrackerConfig
import com.field360.tracker.TrackingMode
import com.field360.tracker.sdkLog
import com.field360.tracker.data.location.FixMapper
import com.field360.tracker.data.location.LocationRequests
import com.field360.tracker.data.location.LocationSource
import com.field360.traker.geo.filter.TrackerConstants
import com.field360.traker.geo.math.Haversine
import com.field360.traker.geo.model.TrackFix
import com.field360.traker.geo.port.Clock
import com.field360.traker.geo.port.TrackLogger
import com.field360.tracker.motion.CaptureStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the location stream's lifetime and its cadence.
 *
 * Split out from the start/stop use cases because cadence has to change *during* a
 * session: at 60 s a car at 40 km/h covers ~660 m between fixes, so a 90° turn happens
 * entirely between samples and no filter can recover data that was never captured.
 * Dropping to 12 s while vehicular is the largest turn-fidelity win available without a
 * routing API (EC-45, spec §8.2).
 *
 * A third tier sits above vehicular: while `fieldtrack-geo`'s `TurnDetector` says the
 * vehicle is measurably turning, cadence drops again to `turnBurstIntervalMs`. Adaptive
 * cadence is a guess about the whole drive; this spends the battery only where the
 * geometry actually is (EC-45).
 *
 * A fourth sits below the base interval: the parked tier, in `ADAPTIVE` only, for a device
 * the motion layer has judged parked. It is the slowest request and the first one any
 * faster tier displaces — see `GeolocationConfig.stationaryIntervalMs`.
 *
 * Restarts only on an actual cadence *change* — tearing the request down and rebuilding
 * it on every motion event would cost more than the extra samples buy. That guard is why
 * the turn burst holds for 30 s rather than following each fix: the detector's hold
 * window is what keeps this from thrashing the location request through a bend.
 */
/**
 * Who is asking for the turn-burst cadence tier.
 *
 * The two see the same corner at different moments and hold it for different spans, which
 * is the point of having both — see [LocationStreamController.setTurning].
 */
internal enum class TurnSource {
    /** `fieldtrack-geo`'s `TurnDetector`, from the change in GNSS heading between fixes. */
    GNSS_BEARING,

    /** [com.field360.tracker.motion.GyroTurnMonitor], from yaw rate about the vertical. */
    GYROSCOPE,
}

/**
 * The half of [LocationStreamController] that [CaptureGate] drives.
 *
 * A seam rather than the class itself, so the outage state machine can be exercised
 * without a `LocationSource`, a `FixIngestor` and a database behind it — the matrix of
 * permission tiers against provider states is the part worth testing exhaustively, and it
 * is pure given this interface.
 */
internal interface CaptureSwitch {
    /** True while capture is blocked by a provider or permission outage. */
    val isSuspended: Boolean

    /** Tears the request down and refuses to rebuild it until [resumeCapture]. */
    fun suspendCapture()

    /** @return true if this call actually re-armed a suspended stream. */
    fun resumeCapture(): Boolean
}

/**
 * What the registered stream has delivered, judged against what its own request asks for.
 * Read by `StreamStallGuard` on the watchdog tick.
 *
 * The clock is the stream's own fixes: their capture stamps, never a one-shot's. A forced
 * fix proves the receiver works, not that the request does, so counting it would hide the
 * stall the forced fix was sent to cover.
 *
 * @property registered false when a session is open and capture is not suspended, but no
 *   request is registered (the collector died). Always a stall to a caller that expects fixes.
 * @property silenceMs time since the stream last proved itself: its newest fix's capture
 *   stamp, or its registration if that is younger. A new request gets one full [limitMs]
 *   before it is judged.
 * @property limitMs the silence the request explains: one interval, plus the batch window,
 *   plus the same slack `LocationStreamController.isDelivering` allows.
 * @property newestFixNanos capture stamp (`elapsedRealtimeNanos`) of the newest stream fix
 *   this session; `null` before the first one.
 * @property callbackAgeMs time since the provider last called back with a batch at all.
 *   Recent while [newestFixAgeMs] is old means the provider is delivering late. Those fixes
 *   are kept, but the track lags by that much. Old means the provider has gone quiet.
 */
internal data class StreamProbe(
    val registered: Boolean,
    val silenceMs: Long,
    val limitMs: Long,
    val cadenceMs: Long,
    val newestFixNanos: Long?,
    val newestFixAgeMs: Long?,
    val callbackAgeMs: Long?,
) {
    val stalled: Boolean get() = !registered || silenceMs > limitMs

    fun describe(): String = buildString {
        if (registered) {
            append("no stream fix for ${silenceMs / MS_PER_S} s")
        } else {
            append("no request registered")
        }
        append(" (limit ${limitMs / MS_PER_S} s, cadence ${cadenceMs / MS_PER_S} s)")
        append(", newest fix ")
        append(newestFixAgeMs?.let { "${it / MS_PER_S} s old" } ?: "none")
        append(", last callback ")
        append(callbackAgeMs?.let { "${it / MS_PER_S} s ago" } ?: "never")
    }

    private companion object {
        const val MS_PER_S = 1_000L
    }
}

internal class LocationStreamController(
    private val locationSource: LocationSource,
    private val fixMapper: FixMapper,
    private val ingestor: FixIngestor,
    private val logger: TrackLogger,
    private val scope: CoroutineScope,
    /** Same monotonic base as `Location.elapsedRealtimeNanos`, which [probe] compares it to. */
    private val clock: Clock,
    /**
     * For `turnBurstMinSpeed` alone — the SDK's one definition of "this is a vehicle",
     * already used by `GyroTurnMonitor` to decide whether to open the gyroscope and by the
     * acceptance pipeline to gate the turn burst. The cadence tier is a third consumer of
     * the same number rather than a fourth opinion about it.
     */
    private val constants: TrackerConstants = TrackerConstants.Default,
) : CaptureStream, CaptureSwitch {

    private var job: Job? = null
    private var config: TrackerConfig? = null

    @Volatile
    private var vehicular: Boolean = false

    /**
     * The vehicular tier was in force when the vehicle stopped, and is owed back if it
     * moves off again.
     *
     * Set only by [onStopPending], and only from a tier that was itself raised by a
     * measured vehicular speed — which is what keeps a walking session from ever
     * restoring one. Cleared on [onStationary], because a committed stop ends the claim:
     * whatever happens next has to earn the tier from speed again.
     */
    @Volatile
    private var vehicularParked: Boolean = false

    /**
     * Where the device has been since the vehicular tier last had a reason to be in force —
     * see [lapseVehicularTier]. `null` until the first raw fix on the tier.
     */
    @Volatile
    private var vehicularDwell: Dwell? = null

    /** The previous raw fix this session, for [droveSincePrevious]. */
    @Volatile
    private var previousFix: TrackFix? = null

    @Volatile
    private var turning: Boolean = false

    /** Which detectors currently want the burst. The tier follows their union. */
    private val turnRequests = java.util.EnumSet.noneOf(TurnSource::class.java)

    /**
     * The motion layer says the device is parked — see [setParked]. Whether that changes
     * the request is [LocationRequests.parkedTier]'s decision, not this flag's.
     */
    @Volatile
    private var parked: Boolean = false

    /**
     * A hard block on registering the request at all, owned by [CaptureGate].
     *
     * Not merely "stopped": every cadence path here ends in [restart], and two of them —
     * [onMoving] and [setVehicular] — are driven by `MotionController`, which knows
     * nothing about permissions or the GPS switch. Without a latch, a motion transition
     * arriving seconds after a revocation would re-register the request against a provider
     * the app is no longer allowed to read, and the SDK would sit there holding a callback
     * that can never fire (EC-06).
     */
    @Volatile
    private var suspended: Boolean = false

    /**
     * Capture stamp of the newest fix the stream itself delivered. A provider that hands over
     * only stale batches has fallen behind, and this is what shows it. Read before the
     * mapper, so that a fix the mapper refuses still counts as a delivery.
     */
    @Volatile
    private var newestStreamFixNanos: Long? = null

    /** When this session's capture began in this process. Bounds how late a stream fix may be. */
    @Volatile
    private var captureStartNanos: Long = 0L

    /** When the provider last called back with any batch, stale or not. */
    @Volatile
    private var lastCallbackNanos: Long? = null

    /** When the current request was asked for; `null` with none registered. */
    @Volatile
    private var registeredAtNanos: Long? = null

    val isRunning: Boolean get() = job?.isActive == true

    override val isSuspended: Boolean get() = suspended

    /** The interval the registered request asks for; `null` with no stream registered. */
    val cadenceMs: Long?
        get() = config?.takeIf { isRunning }?.let { requestKey(it).second }

    /** True while the registered request is the parked tier rather than the base one. */
    val isParkedTier: Boolean
        get() = config?.takeIf { isRunning }?.let { requestConfig(it) !== it.geolocation } == true

    /**
     * Whether this stream is demonstrably delivering: registered, not suspended, and its
     * newest raw fix no older than its own request explains — one interval plus the batch
     * window, plus [LIVENESS_SLACK_MS] for a provider running a little behind.
     *
     * What `Tracker.wake` and the backstop ask before forcing a high-accuracy one-shot. Both
     * exist for a stream that has stopped; asked of one that has not, the forced fix is a
     * second GNSS session landing in the same pipeline as the stream's own, which judges it
     * the same way — and on a parked device rejects it the same way. Field logs had the
     * server waking parked devices every three minutes, and 98 % of those wakes found the
     * service already running.
     *
     * `false` whenever there is any doubt — no fix yet this session, no stream, an outage —
     * so the one-shot still happens everywhere it used to be needed.
     *
     * @param lastRawFixAgeMs age of the newest raw fix, as `Watchdog.rawFixAgeMs`.
     */
    fun isDelivering(lastRawFixAgeMs: Long?): Boolean {
        val age = lastRawFixAgeMs ?: return false
        if (suspended || !isRunning) return false
        val active = config ?: return false
        val (geolocation, interval) = requestKey(active)
        return age <= interval + LocationRequests.batchWindowFor(geolocation, interval) + LIVENESS_SLACK_MS
    }

    /**
     * The stream's own delivery against its own request, for `StreamStallGuard`.
     *
     * `null` where no request is owed: no session, or capture suspended by `CaptureGate`.
     * A session with a dead collector is *not* `null`. It reads `registered = false`, because
     * that is a stall too, and the same rebuild fixes it. The caller decides whether the motion
     * state expects fixes at all, since a `MOTION_ONLY` stream is stopped on purpose while
     * stationary.
     */
    fun probe(): StreamProbe? {
        val active = config ?: return null
        if (suspended) return null
        val now = clock.elapsedRealtimeNanos()
        val (geolocation, interval) = requestKey(active)
        val newest = newestStreamFixNanos
        val registeredAt = registeredAtNanos.takeIf { isRunning }
        val newestAgeMs = newest?.let { (now - it) / NANOS_PER_MS }
        val silenceMs = when {
            registeredAt == null -> newestAgeMs ?: 0L
            newest != null && newest > registeredAt -> newestAgeMs ?: 0L
            else -> (now - registeredAt) / NANOS_PER_MS
        }
        return StreamProbe(
            registered = registeredAt != null,
            silenceMs = silenceMs,
            limitMs = interval + LocationRequests.batchWindowFor(geolocation, interval) + LIVENESS_SLACK_MS,
            cadenceMs = interval,
            newestFixNanos = newest,
            newestFixAgeMs = newestAgeMs,
            callbackAgeMs = lastCallbackNanos?.let { (now - it) / NANOS_PER_MS },
        )
    }

    /**
     * Tears the request down and registers it again, on the same tier with the same flags,
     * for a stream that has stopped delivering what it asked for. Goes through [restart], so
     * the outgoing batch is flushed first like on any cadence change.
     *
     * Nothing else rebuilds a request that is still registered. Every other path into
     * [restart] is a cadence *change*, and a silent stream produces no fixes to change the
     * cadence. Field logs had one sit at the 4 s turn-burst tier for 13 minutes of driving
     * with nothing delivered: the burst never expired, because expiry is judged on fixes.
     *
     * @return false when there is nothing to rebuild: no session, or capture suspended.
     */
    @Synchronized
    fun reregister(): Boolean {
        if (config == null || suspended) return false
        sdkLog { logger.d(TAG, "Re-registering the stream request") }
        restart()
        return true
    }

    /**
     * @param vehicular open on the vehicular tier. For a session resumed mid-drive after a
     *   kill — see [FixIngestor.resumedMidDrive]. If the drive is in fact over,
     *   [lapseVehicularTier] takes the tier away again.
     */
    fun start(config: TrackerConfig, vehicular: Boolean = false) {
        this.config = config
        this.vehicular = vehicular
        this.vehicularParked = false
        this.vehicularDwell = null
        this.previousFix = null
        this.turnRequests.clear()
        this.turning = false
        this.parked = false
        // A new session judges its own stream. `probe` must not read the last session's
        // newest fix as this one's silence.
        this.newestStreamFixNanos = null
        this.lastCallbackNanos = null
        this.captureStartNanos = clock.elapsedRealtimeNanos()
        // A new session starts unblocked; `CaptureGate.arm` re-evaluates immediately after
        // and re-latches if the device is still in an outage.
        this.suspended = false
        restart()
    }

    /**
     * Tears the request down and refuses to rebuild it until [resumeCapture].
     *
     * Idempotent, and safe to call with no session open — the [config] guard in [restart]
     * already covers that case.
     */
    override fun suspendCapture() {
        if (suspended) return
        suspended = true
        sdkLog { logger.d(TAG, "Capture suspended") }
        stop()
    }

    override fun resumeCapture(): Boolean {
        if (!suspended) return false
        suspended = false
        if (config == null) return false
        sdkLog { logger.d(TAG, "Capture resumed") }
        restart()
        return true
    }

    /**
     * Records what [source] currently thinks and applies the union.
     *
     * Two independent detectors ask for the burst — `TurnDetector` from GNSS heading and
     * [com.field360.tracker.motion.GyroTurnMonitor] from yaw rate — and they are *meant*
     * to disagree, because they see a corner at different moments. The gyroscope arms as
     * the wheel turns; GNSS confirms it a fix or two later and holds it through the rest
     * of the bend. Feeding both into one boolean would have each clear the other's burst:
     * the gyroscope's hold expires mid-corner, writes `false`, and the fast tier drops
     * while `TurnDetector` still says the vehicle is turning.
     *
     * So the effective state is the union, and a source can only ever speak for itself.
     */
    @Synchronized
    fun setTurning(source: TurnSource, turning: Boolean) {
        if (turning) turnRequests += source else turnRequests -= source
        applyTurning(turnRequests.isNotEmpty())
    }

    /**
     * Drops every source's request at once — used where the vehicle demonstrably is not
     * turning, whatever a detector last said.
     */
    @Synchronized
    fun clearTurning() {
        turnRequests.clear()
        applyTurning(false)
    }

    /** A no-op unless the cadence tier actually flips, same as [setVehicular] (EC-45). */
    private fun applyTurning(turning: Boolean) {
        val active = config ?: return
        if (this.turning == turning) return

        val before = requestKey(active)
        // The field is recorded before the guards, never after. A guarded early return
        // that left it stale would hand the next restart a tier the detector no longer
        // asks for — a burst that outlives the bend that armed it.
        this.turning = turning
        if (!active.geolocation.turnBurst) return
        // Nothing to accelerate. Restarting a stopped stream here would resume capture in
        // MOTION_ONLY on the strength of a reading from before it was stopped.
        if (!isRunning) return
        // A flip that does not change the request must not restart it. Navigation is the
        // case that made this real: it outranks every tier, so with it on the rebuilt
        // request is byte-identical — and each needless teardown re-arms
        // waitForAccurateLocation, holding back fixes exactly where the 1 Hz feed
        // matters most (SMOOTH-NAV-PLAN Phase 1).
        if (requestKey(active) == before) return

        sdkLog { logger.d(TAG, "Cadence -> ${if (turning) "turn burst" else "steady"}") }
        restart()
    }

    /**
     * Called by [com.field360.tracker.motion.MotionController] as motion state changes.
     * A no-op unless the cadence tier actually flips.
     */
    override fun setVehicular(vehicular: Boolean) {
        val active = config ?: return
        if (this.vehicular == vehicular) return
        if (!active.geolocation.adaptiveCadence) return

        val before = requestKey(active)
        this.vehicular = vehicular
        // Raised or restored, the tier gets a full dwell window of its own.
        this.vehicularDwell = null
        // Same guard as setTurning: an identical request is never restarted (navigation
        // outranks the tiers, and a turn burst already outranks vehicular).
        if (requestKey(active) == before) return

        sdkLog { logger.d(TAG, "Cadence -> ${if (vehicular) "vehicular" else "normal"}") }
        restart()
    }

    /**
     * Called by [com.field360.tracker.motion.MotionController] when the device is parked,
     * and with `false` when it moves off — see [GeolocationConfig.stationaryIntervalMs].
     *
     * A no-op unless the request actually changes, the same rule as [setVehicular]. That
     * covers every case where the tier does not apply: `CONTINUOUS` and `MOTION_ONLY`,
     * navigation, a tier configured off, and a faster tier still in force — the parked
     * request is only ever the slowest one, so it waits until nothing outranks it.
     *
     * Recorded even with no stream registered, so a stream `CaptureGate` resumes after an
     * outage that began while parked comes back on the parked tier. [start] clears it: a new
     * session, or a revived one, has to be judged parked again.
     */
    override fun setParked(parked: Boolean) {
        val active = config ?: return
        if (this.parked == parked) return

        val before = requestKey(active)
        this.parked = parked
        if (!isRunning) return
        if (requestKey(active) == before) return

        sdkLog { logger.d(TAG, "Cadence -> ${if (parked) "parked" else "base"}") }
        restart()
    }

    /**
     * The config the request is built from: the parked tier's when it applies and nothing
     * faster is in force, the host's own otherwise.
     */
    private fun requestConfig(active: TrackerConfig): GeolocationConfig =
        (if (parked && !vehicular && !turning) LocationRequests.parkedTier(active) else null)
            ?: active.geolocation

    /**
     * Everything the registered request is built from. Equal keys build identical requests,
     * which is the whole test every cadence path applies before paying for a restart.
     */
    private fun requestKey(active: TrackerConfig): Pair<GeolocationConfig, Long> {
        val geolocation = requestConfig(active)
        return geolocation to LocationRequests.intervalFor(geolocation, vehicular, turning)
    }

    /**
     * In `MOTION_ONLY` the stream is genuinely switched off while stationary — that is
     * the mode's entire point. `ADAPTIVE` keeps it running, slowed to the parked tier, and
     * lets the filter thin, because the heartbeat is what self-corrects a device whose wake
     * paths all failed (EC-57).
     */
    override fun onStationary() {
        val active = config ?: return
        if (active.geolocation.trackingMode == TrackingMode.MOTION_ONLY) {
            turnRequests.clear()
            turning = false
            sdkLog { logger.d(TAG, "MOTION_ONLY: stopping stream while stationary") }
            stop()
            return
        }

        // First, while a faster tier may still be in force: recording it then is a no-op
        // on the request, and whichever of the two drops below lands directly on the
        // parked tier — one rebuild instead of one per tier on the way down.
        setParked(true)

        // A parked vehicle is not turning, whatever the last fix said. Dropped first and
        // on its own path, because `setVehicular` returns early when the vehicular tier
        // is already off — and a burst left running against a parked phone is the
        // battery complaint this feature would otherwise earn.
        clearTurning()
        // A committed stop ends the claim on the tier: whatever moves next has to earn it
        // from a measured speed again, which is what stops a drive that ended in a walk
        // from carrying the vehicular cadence into the walk.
        vehicularParked = false
        setVehicular(false)
    }

    override fun onMoving() {
        val active = config ?: return
        // Off the parked tier before anything else, and even mid-outage: a stream that
        // `CaptureGate` resumes later must come back at the moving cadence, and nothing
        // else will clear the flag once the machine is already MOVING. The base interval
        // is also what measures whether this move is vehicular.
        setParked(false)

        // Checked before `start`, because `start` clears the latch — it is the entry point
        // for a *new* session, and motion is not a new session. A move detected during an
        // outage must not be able to unblock capture; only `CaptureGate` may.
        if (suspended) return
        if (!isRunning) start(active, vehicular = false)

        // Pulling away from a stop the vehicle had not committed to. Restored here rather
        // than left for the speed feed, because at the base interval the next fix is up to
        // a minute away and the corner immediately after a junction is exactly the
        // geometry the vehicular tier exists to catch.
        //
        // Safe against the walking case this whole change is about: `vehicularParked` is
        // only ever set from a measured vehicular speed, so a session that never saw one
        // has nothing to restore.
        if (vehicularParked) {
            vehicularParked = false
            setVehicular(true)
        }
    }

    /**
     * Every raw fix and its speed, accepted or rejected — the signal that decides the
     * vehicular tier.
     *
     * Previously the tier was raised by `MotionController` on any `MOVING` transition,
     * which meant a pedestrian got `vehicularIntervalMs` (12 s by default) instead of
     * `intervalMs` (60 s) — five times the fix rate, for a walker whose track needs
     * nothing of the kind. `GeolocationConfig.vehicularIntervalMs` documents itself as the
     * tier used "once fixes report vehicle speed", and this is what makes that true.
     *
     * Raw rather than accepted fixes, and the same threshold `GyroTurnMonitor` and the
     * acceptance pipeline already use: there is one definition of "vehicular" in the SDK
     * and this is a third consumer of it, not a fourth opinion.
     *
     * Note what this deliberately does **not** do: it never lowers the tier on a slow fix. A
     * vehicle stopped at a light reports zero speed for a minute and is not done driving, and
     * a tier that fell on every stopped fix would rebuild the location request at every
     * junction. Lowering is a motion-state decision — see [onStopPending] and
     * [onStationary] — with [lapseVehicularTier] behind it for the stop the motion state
     * never notices.
     */
    fun onObservedFix(fix: TrackFix, speedMps: Float) {
        val active = config ?: return
        val previous = previousFix
        previousFix = fix
        if (!active.geolocation.adaptiveCadence) return

        val fast = speedMps >= constants.turnBurstMinSpeed || droveSincePrevious(previous, fix)
        if (fast) {
            vehicularParked = false
            setVehicular(true)
        }
        if (vehicular) lapseVehicularTier(active, fix, fast)
    }

    /**
     * Whether two fixes too far apart for `TurnDetector` still show a vehicle.
     *
     * `TurnDetector` ignores displacement speed past `turnBurstMaxDtSec` (30 s), which is
     * right for turns: headings that far apart describe unrelated legs. The base tier spaces
     * fixes 60 s apart, though, so there a fix without Doppler always read as 0 m/s and could
     * never raise the tier that would have spaced them closer. A 2026-12-22 OPPO log has a
     * phone revived mid-drive recording one point a minute at 25 km/h for that reason.
     *
     * The answer is used for cadence only, never for turns or the gyroscope. It is an average
     * over the gap, so it can only understate how fast the vehicle went. Both error circles
     * are taken off the distance first, so that two Wi-Fi centroids disagreeing about a parked
     * phone do not read as a drive.
     */
    private fun droveSincePrevious(previous: TrackFix?, fix: TrackFix): Boolean {
        if (previous == null) return false
        val dtSec = (fix.elapsedRealtimeNanos - previous.elapsedRealtimeNanos).toDouble() / NANOS_PER_SECOND
        if (dtSec <= constants.turnBurstMaxDtSec || dtSec > MAX_DISPLACEMENT_GAP_SEC) return false

        val moved = Haversine.metres(previous.latitude, previous.longitude, fix.latitude, fix.longitude)
        if (moved / dtSec * MPS_TO_KMPH > constants.speedMaxPhysicalKmph) return false
        return (moved - previous.accuracy - fix.accuracy) / dtSec >= constants.turnBurstMinSpeed
    }

    /**
     * Drops the vehicular tier once the device has spent `motion.stopTimeoutMin` without
     * leaving `motion.stationaryRadiusM`, whatever the motion state still says.
     *
     * [onStopPending] and [onStationary] are the ordinary way down, and both need the machine
     * to leave `MOVING`. That takes an *accepted* fix that is not moving, or activity
     * recognition reporting `STILL`. A phone carried indoors at the end of a drive can supply
     * neither: the stationary filter rejects every fix it produces, heartbeats included. So
     * the machine stayed `MOVING` and the tier stayed with it — a 2026-12-16 OPPO log has the
     * 12 s cadence held for over half an hour within metres of where the drive ended.
     *
     * Judged on displacement, not on how long ago a fix last reported vehicular speed.
     * [speedMps][onObservedFix] is the greater of Doppler and displacement over time, so a
     * 30 m multipath hop between two 12 s fixes *is* 2.5 m/s, and a few of those an hour would
     * keep a speed-based timer alive indefinitely. A hop does not leave the radius. Displacement
     * also keeps the tier where it is still wanted: a jam crawling below vehicular speed covers
     * the radius well inside the timeout.
     *
     * The fix's own accuracy widens the radius, so a Wi-Fi centroid 200 m away with a 300 m
     * error circle is not evidence of having gone anywhere.
     *
     * Cadence only, and nothing is owed back ([vehicularParked] is cleared): the reported
     * motion state is untouched, and the next fix at vehicular speed raises the tier again.
     *
     * @param fast this fix reports vehicular speed. It defers the drop by one fix rather than
     *   cancelling it, so that a vehicle pulling away after a long standstill is not slowed
     *   down by the very fix that shows it leaving.
     */
    private fun lapseVehicularTier(active: TrackerConfig, fix: TrackFix, fast: Boolean) {
        val dwell = vehicularDwell
        if (dwell == null || dwell.metresTo(fix) > active.motion.stationaryRadiusM + fix.accuracy) {
            vehicularDwell = Dwell(fix.latitude, fix.longitude, fix.elapsedRealtimeNanos)
            return
        }
        if (fast) return

        // On the fixes' own clock: a batch is delivered late, and what counts is how long the
        // device stayed put, not how long ago the OS said so. Floored because a timeout of 0
        // is legal — it commits a stop at once — and here it would rebuild the request at
        // every red light.
        val timeoutMin = active.motion.stopTimeoutMin.coerceAtLeast(MIN_DWELL_MIN)
        if (fix.elapsedRealtimeNanos - dwell.sinceNanos < timeoutMin * NANOS_PER_MINUTE) return

        sdkLog {
            logger.d(TAG, "Within ${active.motion.stationaryRadiusM} m for $timeoutMin min; dropping the vehicular tier")
        }
        vehicularParked = false
        // Before the burst: while one is in force this changes nothing on the request, and
        // clearing the burst then lands directly on the base tier — one rebuild, not two.
        setVehicular(false)
        clearTurning()
    }

    /**
     * The vehicle has stopped moving, but the machine has not committed to a stop.
     *
     * Drops to the base tier now rather than at `STATIONARY`, which is `stopTimeoutMin`
     * later — five minutes by default, and ten on hardware where `MotionQuality.DEGRADED`
     * doubled it. For a delivery rider with twenty stops an hour, that window at the
     * vehicular tier was the dominant cost of the whole cadence design.
     *
     * The tier is remembered rather than forgotten, so [onMoving] can restore it without
     * waiting to measure speed again.
     */
    override fun onStopPending() {
        if (!vehicular) return
        vehicularParked = true
        sdkLog { logger.d(TAG, "Stop pending: parking the vehicular tier") }
        setVehicular(false)
    }

    fun stop() {
        job?.cancel()
        job = null
        registeredAtNanos = null
    }

    fun release() {
        stop()
        config = null
        newestStreamFixNanos = null
        lastCallbackNanos = null
        vehicular = false
        vehicularParked = false
        vehicularDwell = null
        turnRequests.clear()
        turning = false
        parked = false
        // Cleared with the rest of the session state: a suspension belongs to the session
        // that was interrupted, and carrying it into the next `start()` would leave the
        // new one dead on arrival.
        suspended = false
    }

    private fun restart() {
        val active = config ?: return
        // The single choke point every cadence path funnels through — see [suspended].
        if (suspended) return

        // Stamped here, not when the new collector starts. The flush below can take up to
        // [FLUSH_TIMEOUT_MS], and in that window `probe` would otherwise judge the new
        // request against the old registration's stamp.
        registeredAtNanos = clock.elapsedRealtimeNanos()
        val outgoing = job
        job = scope.launch {
            // ── Drain the outgoing registration before tearing it down ───────
            // `removeLocationUpdates` makes no promise about fixes the OS is still
            // batching, and this SDK asks for a window of one to two sampling intervals —
            // so a cadence flip silently discarded up to 30 s of fixes the chip had
            // already taken. Every flip happens while driving (the vehicular tier dropped
            // and restored at each stop, the turn burst armed and expired at each corner)
            // and none happen to a parked phone, which is why the loss read in the field
            // as "it captures fine until I start moving".
            //
            // Ordering is the whole mechanism. The flushed batch is delivered through the
            // callback the OUTGOING collector still owns, so the flush has to complete
            // while that collector is alive — after `awaitClose` has run there is no
            // channel left to receive it. `cancelAndJoin` then guarantees the old request
            // is gone before the new one is registered, so the two never overlap and no
            // fix is ingested twice.
            //
            // `NonCancellable`, because this teardown is not optional: a second flip
            // arriving mid-flush cancels this coroutine, and a cancellation that skipped
            // the join would leak the old registration and leave two streams running for
            // the rest of the session. Bounded by [FLUSH_TIMEOUT_MS] so a provider that
            // never completes its flush cannot wedge the restart it is blocking.
            if (outgoing != null) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(FLUSH_TIMEOUT_MS) { runCatching { locationSource.flush() } }
                    outgoing.cancelAndJoin()
                }
            }

            // The tier is stamped per fix, at capture: this collector knows exactly
            // which request produced its fixes. Sampling the controller at consume time
            // instead would mislabel queued fixes across a flip and stamp one-shot and
            // backstop fixes with a tier they never had (SMOOTH-NAV-PLAN Phase 1).
            val (geolocation, intervalMs) = requestKey(active)
            locationSource.stream(geolocation, vehicular, turning).collect { batch ->
                val now = clock.elapsedRealtimeNanos()
                lastCallbackNanos = now
                // Whole batch, ascending. Reading only the last member is the defect
                // that silently discards 4-6 fixes per Doze window (SOURCE-AUDIT A4).
                batch.forEach { location ->
                    // Before the mapper, which may drop it. See [newestStreamFixNanos].
                    val stamp = location.elapsedRealtimeNanos
                    if (newestStreamFixNanos.let { it == null || stamp > it }) newestStreamFixNanos = stamp

                    // A sleeping phone gets its fixes late and all at once: Doze, or a ROM that
                    // freezes the process, holds the batch until something wakes it. Those
                    // fixes are the drive, taken on time and only handed over late, and
                    // dropping them at 60 s is what drew a straight line across it. What the
                    // age limit is for is the *cached* fix a new request is answered with
                    // (EC-33), and that one is told apart by when it was taken: before this
                    // capture began, or no newer than a fix already judged, which only the
                    // ingestor can say.
                    val late = now - stamp > FixMapper.MAX_DELIVERY_AGE_MS * NANOS_PER_MS
                    val maxAgeMs = if (late) {
                        (now - captureStartNanos) / NANOS_PER_MS
                    } else {
                        FixMapper.MAX_DELIVERY_AGE_MS
                    }
                    fixMapper.map(location, active.geolocation.mockLocationPolicy, maxAgeMs)
                        ?.let { ingestor.offer(it, cadenceTierMs = intervalMs, late = late) }
                }
            }
        }
    }

    /** A place and the moment the device was first seen there — see [lapseVehicularTier]. */
    private class Dwell(val latitude: Double, val longitude: Double, val sinceNanos: Long) {
        fun metresTo(fix: TrackFix): Double =
            Haversine.metres(latitude, longitude, fix.latitude, fix.longitude)
    }

    private companion object {
        const val TAG = "StreamController"

        /**
         * Ceiling on the pre-teardown flush. Long enough for a provider to hand over a
         * batch it is already holding, short enough that a provider which never answers
         * delays one cadence flip rather than stalling capture behind it.
         */
        const val FLUSH_TIMEOUT_MS = 2_000L

        /**
         * Allowance on top of [isDelivering]'s own arithmetic: fused delivery jitters by a
         * few seconds, and a cold receiver on the parked tier can spend most of a minute on
         * a fix. Generous on purpose — erring long skips a one-shot the stream will cover
         * within the minute anyway; erring short is the status quo.
         */
        const val LIVENESS_SLACK_MS = 60_000L

        /** Shortest dwell that can lapse the vehicular tier — see [lapseVehicularTier]. */
        const val MIN_DWELL_MIN = 1

        /** Longest gap [droveSincePrevious] reads a speed across: past it, the drive may be over. */
        const val MAX_DISPLACEMENT_GAP_SEC = 300.0

        const val MPS_TO_KMPH = 3.6

        const val NANOS_PER_MS = 1_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val NANOS_PER_MINUTE = 60_000_000_000L
    }
}
