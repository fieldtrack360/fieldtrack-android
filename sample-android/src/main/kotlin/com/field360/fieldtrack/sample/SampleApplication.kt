package com.field360.fieldtrack.sample

import android.app.Application
import android.os.Build
import android.util.Log
import androidx.work.Configuration
import com.field360.tracker.AccuracyProfile
import com.field360.tracker.DesiredAccuracy
import com.field360.tracker.LocationProviderType
import com.field360.tracker.Tracker
import com.field360.tracker.TrackerConfig
import com.field360.tracker.TrackingMode
import com.field360.tracker.domain.model.TrackSession
import com.field360.tracker.domain.model.TrackerEvent
import com.field360.tracker.domain.model.TrackerGeofence
import com.field360.tracker.domain.model.TrackerResult
import com.field360.tracker.integrity.IntegrityPolicy
import com.field360.traker.geo.model.MockPolicy
import com.field360.traker.snap.OsrmSnapProvider
import com.field360.traker.sync.LogLevel
import com.field360.traker.sync.LogSyncConfig
import com.field360.traker.sync.SyncConfig
import com.field360.traker.sync.TrackerSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A plain `Application` — no DI framework, no annotations, nothing the SDK requires.
 *
 * That is the point of the sample: `Tracker.getInstance(this)` is the entire integration.
 * An earlier revision had to be `@HiltAndroidApp` because Hilt shipped inside the SDK;
 * it no longer does (see `Tracker`'s KDoc).
 *
 * `ready()` is called once here rather than from an Activity: it restores persisted
 * filter state and reports an interrupted session, and both should happen before any
 * UI exists to observe them.
 */
class SampleApplication : Application(), Configuration.Provider {

    /**
     * Required because the manifest removes `WorkManagerInitializer`. WorkManager asks for
     * this the first time anything needs it, including when Android starts the process only to
     * run a scheduled job.
     */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    val tracker: Tracker by lazy { Tracker.getInstance(this) }

    val captureLog: CaptureLog by lazy { CaptureLog(this) }

    /**
     * Every geofence crossing this app has notified about, kept across process death.
     *
     * Application-scoped rather than owned by the view model, and that is load-bearing: a
     * fence is crossed while the app is in the user's pocket, and the collector that turns
     * that into a notification has to outlive every screen. See [watchGeofenceCrossings].
     */
    val geofenceAlerts: GeofenceAlertLog by lazy { GeofenceAlertLog(this) }

    private val geofenceNotifier: GeofenceNotifier by lazy { GeofenceNotifier(this) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val sync: TrackerSync by lazy { TrackerSync.getInstance(this) }

    /** The `device_id` sent with every upload. Per-install, not per-device — see the class. */
    private val identity: SyncIdentity by lazy { SyncIdentity(this) }

    /** Exposed so the Home card can show what is going out in the request envelope. */
    val deviceId: String get() = identity.deviceId

    /** The readable name sent beside [deviceId] — `SAMSUNG SM-A546E`. */
    val deviceLabel: String get() = DEVICE_LABEL

    /**
     * Why [installSync] gave up, or `null` if it did not.
     *
     * Held on the Application rather than reported through `TrackerSync`, because the
     * failure happens *before* there is a configuration to report it against — a config
     * that does not validate is never installed, so `sync.endpoint` stays null and looks
     * identical to "no SYNC_URL set". The view model reads this to tell those two apart.
     */
    @Volatile
    var syncConfigError: String? = null
        private set

    /**
     * Whether the transport `OkHttpSyncTransport` needs is actually on the classpath.
     *
     * Retrofit and OkHttp are `compileOnly` inside `fieldtrack-sync`, so a host that
     * forgets to add them still compiles and still calls `configure()` successfully — and
     * then every upload fails against `NoOpTransport`, reporting no HTTP status at all.
     * On the wire that is indistinguishable from a dead network, which is the one failure
     * a developer is most likely to dismiss as "I'll be online later".
     *
     * A classpath fact, so it is checked once here rather than inferred from events.
     */
    val syncTransportAvailable: Boolean by lazy {
        runCatching { Class.forName("retrofit2.Retrofit") }.isSuccess &&
                runCatching { Class.forName("okhttp3.OkHttpClient") }.isSuccess
    }

    /**
     * The config this app starts with — built once, read by two callers.
     *
     * `onCreate` hands it to `ready()`, and `TrackerViewModel` seeds the config console
     * from it so the editor opens showing what is actually running. Building it twice
     * would let those two disagree, and a console that misreports the live config is worse
     * than no console.
     *
     * It is also what the console's Reset returns to, which is the other reason it is a
     * value rather than a function call at the one call site.
     */
    val defaultConfig: TrackerConfig by lazy { buildTrackerConfig() }

    override fun onCreate() {
        super.onCreate()
        installRoadSnapping()
        installSync()
        watchGeofenceCrossings()
        scope.launch {
            val config = defaultConfig
            Log.i(TRACKER_TAG, "ready() config=$config")
            when (val result = tracker.ready(config)) {
                is TrackerResult.Ok ->
                    Log.i(TRACKER_TAG, "ready() ok state=${result.value}")

                is TrackerResult.Error ->
                    Log.e(
                        TRACKER_TAG,
                        "ready() failed code=${result.code} message=${result.message}"
                    )
            }

            // Re-installed with whatever session is open on disk, and this is the half of
            // the envelope that was missing. `TrackerViewModel` keeps `session_id` current
            // while the UI is alive — but the process that most needs it is the one the OS
            // built to run `SyncWorker` after an OEM kill, where no view model is ever
            // created and the `installSync()` above therefore ran with `null`. The offline
            // backlog is exactly the payload that was uploading without a session id.
            //
            // After `ready()`, because that is what reports an interrupted session, and the
            // read is cheap either way. `configure()` is safe to call twice: it replaces
            // the config, re-registers the trigger and clears a 403 halt.
            tracker.currentSession()?.let { open ->
                Log.i(TRACKER_TAG, "re-installing sync for open session ${open.id}")
                installSync(open)
            }
        }
    }

    /**
     * Every option the SDK exposes, set explicitly.
     *
     * A real host sets four or five of these and takes the defaults for the rest — that is
     * the intended way to use the builder, and every value below that carries no comment
     * *is* the default. It is written out in full for one reason: a configuration surface
     * nobody exercises is a surface nobody knows is broken. Setting each one here means a
     * renamed setter, a removed one, or a value the validator now refuses fails at this
     * call site, in the sample, rather than in a host's app.
     *
     * Two deliberate omissions, both because they cannot coexist with what is set:
     *
     *  - `geolocation()`, `motion()`, `service()`, `persistence()`, `sensors()`,
     *    `security()` and `accuracy()` each take a whole sub-config object and **replace**
     *    it. Calling one after the granular setters below would silently discard them, so a
     *    host picks one style or the other. This uses the granular one.
     *  - `maxAccuracyMeters()` implies `AccuracyProfile.CUSTOM`, and `validate()` rejects
     *    it against any other profile rather than ignoring it. With `STRICT` set below it
     *    is not an option that exists — see `AccuracyConfig`.
     */
    @Suppress("LongMethod") // The length is the point: every setter, none hidden.
    private fun buildTrackerConfig(): TrackerConfig =
    // The builder rather than the constructor on purpose: it is the surface a Java
        // host has, so the sample exercises it.
        TrackerConfig.builder()
            // ── identity and lifecycle ──────────────────────────────────────
            .license(BuildConfig.TRACKER_LICENSE.takeIf { it.isNotBlank() })
            // Read only by fieldtrack-sync, and only when SyncConfig carries no absolute
            // URL of its own. Harmless when that module is absent.
            .baseUrl(BuildConfig.SYNC_URL.takeIf { it.isNotBlank() })
            // reset = true (the default) during development, so edited config actually
            // takes effect. Flipping it to false is the classic "my config changes do
            // nothing" bug (SDK-COMPARISON §5).
            .reset(true)

            // ── geolocation ─────────────────────────────────────────────────
            .trackingMode(TrackingMode.ADAPTIVE)
            // Fused by default. Switch to GPS_ONLY on a device with no Play Services, or
            // when a Wi-Fi centroid must never reach the record.
            .provider(LocationProviderType.FUSED)
            .desiredAccuracy(DesiredAccuracy.HIGH)
            // The accuracy meter — and the single most consequential number in this file,
            // because the ceiling it sets is applied ONLY while the device is moving
            // (`AcceptancePipeline` stage 3.5). A parked phone never meets it; a driving
            // one meets it on every fix.
            //
            // This was STRICT. 20 m is a defensible bar for a phone carried at walking
            // pace with a clear sky, and it is not one for a phone in a vehicle: in a
            // cupholder, in a pocket, behind a metallised windscreen, or on a road with
            // buildings either side, a fused fix routinely reports 15-40 m. Everything
            // above the bar was dropped as `PoorAccuracy`, and the only relief is the
            // bridge after `maxHardRejectRun` (4) consecutive drops — roughly one stored
            // point per five fixes, which at the 12 s vehicular tier is a point a minute.
            // That is the "it stops capturing once I'm driving" report.
            //
            // BALANCED (30 m) is the engine's own default and is set from field data: on
            // the reference drive the clean sections ran at 4-8 m and p90 never exceeded
            // 19.4 m, while every direction reversal sat above 20 m. Vehicle-only work
            // with a phone that mounts badly can go further with
            // `AccuracyProfile.CUSTOM` + `maxAccuracyMeters(45f)`.
            .accuracyProfile(AccuracyProfile.BALANCED)
            // The post-gap re-anchor bar, raised with the profile it belongs to. Leaving
            // it at the STRICT 15 m would move the same problem to the fix that matters
            // most — the first one out of a tunnel or an underpass, which decides where
            // every later fix is judged from.
            .recoveryTrustMeters(25f)
            // 15 s / 5 s rather than the SDK's 60 s / 30 s: the sample is a diagnostic and
            // a sparse stream makes every other layer harder to read. intervalMs must stay
            // >= fastestIntervalMs (EC-120).
            .intervalMs(60_000)
            .fastestIntervalMs(20_000)
            // Batching off. It was 60 s, which the tier clamp turns into a 24-30 s window
            // the OS is entitled to sit on before waking the app — so fixes arrive in
            // clumps, the turn burst arms after the corner it was meant to sample, and the
            // live surface lags by half a minute. The controller now flushes the backlog
            // before every cadence flip, so nothing is *lost* either way; this is about
            // when the fixes arrive, not whether.
            .maxUpdateDelayMs(0)
            .maxFixAgeMs(10_000)
            // Take the first fix as it comes and let the accuracy meter above judge it.
            // `true` holds the first fix of every request back until the chip reaches its
            // accuracy target, and the request is rebuilt on every cadence flip — so on a
            // slow-locking chipset the stall lands at exactly the transitions the faster
            // tiers exist to sample.
            .waitForAccurateLocation(false)
            // The three cadence tiers: base above, vehicular once fixes report vehicle
            // speed, turn burst across a corner. They must stay ordered — a burst slower
            // than the tier it accelerates makes turn geometry worse (EC-45).
            .adaptiveCadence(true)
            .vehicularIntervalMs(12_000)
            .turnBurst(true)
            .turnBurstIntervalMs(4_000)
            // 1 Hz navigation. Off: it costs battery no diagnostic session needs. Flip it
            // on to watch the fast path — it requires the foreground service, which is on.
            .navigationMode(false)
            .navigationIntervalMs(1_000)
            .navigationFastestIntervalMs(500)
            // The parked tier: once the motion layer says the device is parked, the stream
            // drops from the 15 s base to one fix every five minutes and the receiver gets
            // to power down. Set it to 0 to watch the old behaviour — a parked phone held
            // at the base interval all shift.
            .stationaryIntervalMs(300_000)
            // null = the parked request keeps desiredAccuracy (HIGH above).
            .stationaryAccuracy(null)
            .oneShotTimeoutMs(30_000)
            // FLAG stores mock fixes with a flag rather than dropping them, so an emulated
            // route is still visible in the overlay. REJECT is the production choice.
            .mockLocationPolicy(MockPolicy.FLAG)

            // ── motion ──────────────────────────────────────────────────────
            .activityRecognition(true)
            .activityRecognitionIntervalMs(10_000)
            .activityConfidenceMin(75)
            .snapshotConfidenceMin(50)
            .disableStopDetection(false)
            // Declared but unimplemented — nothing in the SDK reads either of these. The
            // behaviour hosts reach for them expecting is `suppressWhileStationary` below.
            .stopOnStationary(false)
            // The accelerometer veto on stationary drift (EC-142). On here because this is
            // the diagnostic app and the desk case is exactly what it is for; the SDK
            // default is off, so a host has to ask for it. It can only ever *drop* a point
            // the pipeline already read as stationary, and it expires after
            // `stillnessEscapeMin` so a wedged sensor cannot silence a session.
            .suppressWhileStationary(true)
            .stillnessEscapeMin(30)
            .stopTimeoutMin(5)
            .stationaryRadiusM(150f)
            .stationaryGeofenceId(TrackerGeofence.DEFAULT_ID)
            .stationaryGeofenceOnEnterEvent(TrackerGeofence.DEFAULT_ENTER_EVENT)
            .stationaryGeofenceOnExitEvent(TrackerGeofence.DEFAULT_EXIT_EVENT)
            .motionTriggerDelayMs(0)
            // Must stay >= 5x the sampling interval, or the heartbeat fires on every fix
            // and defeats stationary suppression entirely (EC-121).
            .heartbeatIntervalSec(900)
            .persistHeartbeat(false)
            // Store a point once the heading has turned this far since the last one, and
            // let CornerWindow reconsider a rejected fix one fix later (EC-45e).
            .bearingChangeCaptureDeg(30)
            .cornerAnchorCapture(true)

            // ── sensors ─────────────────────────────────────────────────────
            .useSignificantMotion(true)
            .useStepCorroboration(true)
            .useAccelerometerVeto(true)
            // Off by default and left off: pressure adds nothing to a 2-D track and the
            // barometer is missing on most mid-range hardware.
            .useBarometer(false)
            .stepBatchLatencyMs(60_000)
            .useGyroTurnPrediction(true)

            // ── service ─────────────────────────────────────────────────────
            .foregroundService(true)
            // false — a swipe-away must not silently end tracking. See ServiceConfig.
            .stopOnTerminate(false)
            .startOnBoot(true)
            .healthLoopMs(120_000)
            .watchdogIntervalMs(60_000)
            .watchdogThrottleMs(900_000)
            .backstopIntervalMin(15)
            .deadTrackerMovingMin(30)
            .deadTrackerStationaryMin(60)
            .wakeLockMs(20_000)
            // What the user actually sees for the whole session. All of it is the host's,
            // the channel included: an SDK-named channel in an app's notification settings
            // is a support ticket.
            .notification("FieldTrack - Recording your location", "Recording your location")
            .notificationChannel("fieldtrack_sample_tracking", "Location tracking")
            // By NAME, not by @DrawableRes id: the config is persisted, and an id does not
            // survive the next R regeneration. Resolved against this app's resources.
            .notificationSmallIconResName("ic_stat_tracking")
            // On here and off in the SDK's defaults, which is the right way round. It
            // replaces the notification text with `unsynced 42 · last upload 21m ago`, so
            // the offline-backlog test can be read off the lock screen with the app dead —
            // the only way to run that test without the act of observing it (launching the
            // app) becoming a sync trigger and invalidating the result.
            .showSyncStatusInNotification(true)
            // Its wording, set the same way `notification()` above sets the tracking one.
            // `{pending}` and `{age}` are substituted at post time; a template with neither
            // is legal and gives a static string. The title is stated rather than left null
            // so the shade says which of the two states is on screen.
            .syncNotification("FieldTrack  · upload", "unsynced {pending} · last upload {age}")
            // A `POWER` line in the capture log every fifteen minutes: battery drain beside
            // screen-on time and the SDK's own fixes, wake-lock time and one-shots.
            .powerReportIntervalMin(15)

            // ── persistence ─────────────────────────────────────────────────
            .maxDaysToPersist(7)
            // 0 = no row cap; the TTL above is then the only limit.
            .maxRecords(0)
            // Raw fixes are layer 1 of the debug overlay. Off by default in the SDK
            // because it is a diagnostic, not production behavior — but the sample exists
            // precisely to diagnose (spec §8.4).
            .persistRawFixes(PERSIST_RAW_FIXES)
            .rawRingCapacity(5_000)
            // Layer 3: every judged fix in point form, so a missing point can be compared
            // against the ones that made it (v6).
            .persistRawPoints(PERSIST_RAW_POINTS)
            .rawPointRingCapacity(20_000)
            // Layer 2: the verdict and reason for every fix — what the Decision Log reads.
            .persistDecisions(true)
            .decisionRetentionDays(3)
            .decisionMaxRows(50_000)

            // ── security / device integrity ─────────────────────────────────
            //
            // Every policy below is inert in this build. The sample is installed
            // debuggable and the integrity layer waives itself there rather than reporting
            // findings no developer can act on — `IntegrityChange` then says "waived",
            // which is a different statement from "clean".
            .securityEnabled(true)
            .accessibilityPolicy(IntegrityPolicy.WARN)
            .developerModePolicy(IntegrityPolicy.WARN)
            .hookingPolicy(IntegrityPolicy.BLOCK)
            .clockPolicy(IntegrityPolicy.WARN)
            // BLOCK here and MockPolicy.FLAG above are reconciled by the SDK, not by the
            // host: outside a debuggable build the stricter of the two wins and the
            // pipeline rejects mock fixes regardless. See ResolveConfigUseCase.
            .mockLocationIntegrityPolicy(IntegrityPolicy.BLOCK)
            // Accessibility services the host vouches for — a screen reader is not an
            // attacker, and an empty allowlist flags every one of them.
            .accessibilityAllowlist(emptySet())
            .maxClockSkewMs(120_000)
            .integrityRecheckIntervalMs(15 * 60_000)
            .build()

    /**
     * The upload half, if `SYNC_URL` is set — in `local.properties`, else the committed
     * `configuration.properties` it falls back to.
     *
     * Blank is the default and a working configuration: no endpoint is configured, points
     * accumulate in Room, and the SDK opens no socket. Everything below is what a host
     * adds on top of an offline-first recorder — not what makes it work.
     *
     * **Configured before `ready()`**, like the snap provider and for a related reason: a
     * `configure()` after tracking has started leaves whatever was captured in between
     * with no trigger registered, so those points wait for the next supervision tick
     * rather than uploading as they arrive.
     *
     * What `autoSync = true` actually buys, in the order the SDK tries it:
     *
     *  1. a point is accepted → a drain is requested (throttled to once a minute);
     *  2. the device returns to a usable network → a drain is requested, which is what
     *     empties a queue recorded in a tunnel or a basement;
     *  3. the health loop and the 15-minute backstop notice rows that path 1 never saw;
     *  4. the session closes → a network-constrained drain is left enqueued, so a backlog
     *     survives the process being killed and uploads when connectivity returns.
     *
     * ## `extraParams` and the session id
     *
     * The body is `{ "device_id": …, "session_id": …, "location": [ … ] }` — an envelope of
     * identity wrapping the batch.
     *
     * `extraParams` is fixed when `configure()` runs, so a value that changes needs
     * `configure()` to run again. That is why this is public and why `TrackerViewModel`
     * calls it on every session change rather than only at startup.
     *
     * **Know what a top-level `session_id` claims.** It labels the whole envelope, and a
     * batch is `pending(batchSize)` — oldest rows first, across *every* unsent session. A
     * device that recorded three sessions offline uploads all three under whatever session
     * was current at the last `configure()`, and the server has no way to tell from the
     * envelope alone.
     *
     * Two things below fix that, and both are needed:
     *
     *  - `includePointSessionId(true)` stamps every row with the session that recorded it,
     *    read from the row at encode time. This is the one that is always right.
     *  - `onCreate` re-runs this with whatever session is open on disk. Without it the
     *    envelope field is simply absent in the process that matters most — the one the OS
     *    built to run `SyncWorker` after an OEM kill, where no view model ever exists to
     *    call this on a session change.
     *
     * ## What this sample sends as `session_id`
     *
     * The session's **start time**, formatted for a human — not the SDK's id. See
     * [SESSION_ID_FORMAT] for the trade that makes, and read it before copying this into a
     * production host: the SDK's `TrackSession.id` is a unique identifier and a formatted
     * minute is not.
     *
     * It is right when the queue is drained before each session ends, which for an online
     * device it effectively is. It is wrong for exactly the offline backlog this SDK is
     * built to survive. If per-row attribution matters, the honest fix is a `session_id`
     * on each point rather than on the envelope — see the note in `SYNC-MODULE.md` §5.
     *
     * Re-`configure()` also clears a 403 halt, which is its documented recovery path. A
     * halted uploader therefore un-halts at the next session start and retries once.
     */
    fun installSync(session: TrackSession? = null) {
//        val url = BuildConfig.SYNC_URL
        val url = "https://xt6g2kb5-3000.inc1.devtunnels.ms/v1/location/batch/"
        if (url.isBlank()) return

        // `configure()` throws on a config that does not validate — a non-https URL, an
        // unsupported verb, a batch size out of range. That is the SDK's deliberate
        // fail-fast, and it is correct: this runs on the host's own thread while it
        // assembles a value. What is NOT correct is letting it take Application.onCreate
        // with it, because a typo in local.properties then presents as "the sample app
        // does not launch" with the real reason only in logcat.
        runCatching {
            sync.configure(
                SyncConfig.builder()
                    .url(url)
                    // Upload as points arrive. With it off the host owns the schedule and
                    // calls syncNow() itself — including the connectivity path above,
                    // which is deliberately part of "auto".
                    .autoSync(true)
                    // 100 is the default. Larger means fewer requests but a bigger retry
                    // unit: a failure re-sends the whole batch.
                    .batchSize(100)
                    // Left false on purpose. Field workers are on cellular most of the
                    // day, and requiring Wi-Fi parks the queue until they are back at an
                    // office — which reads as "sync is broken" rather than as the choice
                    // it is.
                    .requiresUnmeteredNetwork(false)
                    // Every row carries the session that recorded it. The envelope's
                    // `session_id` below is still sent and is still right for an online
                    // device — but a backlog drained after the process was killed can hold
                    // rows from two drives, and only this field can say which is which.
                    .includePointSessionId(true)
                    // Top-level envelope fields, alongside the batch's `location` array:
                    //
                    //   { "device_id": "…", "session_id": "…", "location": [ … ] }
                    //
                    // `device_id` is a per-install UUID and is genuinely constant, so it
                    // belongs here without qualification. It must **identify one install**:
                    // a `Build` field like `BRAND` or `MODEL` is the same string on every
                    // phone of that kind, so a fleet of Samsungs would arrive as one device
                    // and their tracks would interleave into a single unreadable history.
                    // `device_label` below is where the readable name goes.
                    //
                    // `session_id` is NOT constant, which is why installSync() is called
                    // again on every session start. Read the KDoc above before relying on
                    // it — an envelope field describes the whole batch, and a batch is
                    // not guaranteed to belong to one session.
                    .extraParams(
                        buildMap {
                            put("device_id", deviceId)
                            // The human name for the id above, so a dashboard's device
                            // selector reads `SAMSUNG SM-A546E` rather than a raw UUID.
                            // Constant for the life of the install, and deliberately not
                            // an identifier: two identical phones send the same label and
                            // two different `device_id`s.
                            put("device_label", DEVICE_LABEL)
                            // Omitted rather than sent null while no session is open:
                            // `null` is not a supported extraParams value, and a literal
                            // "none" would be a session id the server could index on.
                            session?.let { put("session_id", sessionEnvelopeId(it)) }
                        },
                    )
                    .build(),
            )

            // The diagnostic channel (`docs/APP-LOG-API.md`), and it has to be asked for:
            // `configure()` above already derived this channel — `SyncConfig.syncLogs` is
            // on by default — so this line is an override rather than the switch. It is
            // here because this app wants a `device_label` and a prompter drain than the
            // defaults give, not because the channel would otherwise be off.
            //
            // Either way the SDK's own log output is recorded from the moment a channel
            // exists: no `sync.log(...)` call anywhere in this app puts the licence check,
            // the provider state changes or the worker outcomes into the buffer.
            //
            // No URL, no device id and no credential: all three are derived from the points
            // config just set, which is what keeps the two channels joined on the same
            // `device_id`. Idempotent, so the second `installSync()` on a session start
            // simply replaces it.
            sync.configureLogs(
                LogSyncConfig.builder().autoSync(true)
                    // The same readable name the points envelope carries, under the same
                    // key, so a backend reads `device_label` off either channel with one
                    // code path.
                    //
                    // Not inherited the way `device_id` is, and that asymmetry is correct:
                    // the id has to match across the two channels or the join breaks, so
                    // the SDK carries it over for you. A label breaks nothing, so it stays
                    // an explicit line rather than another thing configureLogs() decides
                    // on the host's behalf.
                    //
                    // Distinct from the envelope's own `device` block, which the SDK fills
                    // with `manufacturer`, `model` and `os` and which the server turns into
                    // its DEVICE_INFO hardware line. That block is the parsed form; this is
                    // the one string a human reads.
                    .extraParam("device_label", DEVICE_LABEL)
                    // Ship on any entry rather than only on WARN and worse.
                    //
                    // A battery decision, taken deliberately here because this app is a
                    // test harness: somebody toggling GPS wants to see the row on the
                    // dashboard now, not up to fifteen minutes later. `nudgeCooldownMs`
                    // still caps it at one drain per 30 s. A fleet app should leave this
                    // at its WARN default — the SDK now logs a real provider toggle at
                    // WARN, so the entries that matter arrive promptly either way.
                    .nudgeLevel(LogLevel.INFO)
                    .build(),
            )
        }.onFailure { failure ->
            syncConfigError = failure.message ?: failure::class.simpleName ?: "unknown error"
        }
    }

    /**
     * Turns geofence crossings into notifications, and keeps a record of each one.
     *
     * **In `Application.onCreate`, not in a view model.** A fence is crossed with the app
     * in a pocket, and `StationaryFenceReceiver` inside the SDK is a manifest receiver — so
     * the system builds this process to deliver the broadcast, runs `onCreate`, and may let
     * the process die again shortly after. A collector living on a screen would miss every
     * crossing that matters and catch only the ones the user was already watching.
     *
     * **The event is a doorbell, not the payload.** `Tracker.events` is `replay = 0` and
     * `GeofenceEntered` carries no timestamp, so every field — including the key that stops
     * a crossing notifying twice — is read back from the SDK's own store. That also makes
     * the two paths below one path: the catch-up read and the live read run identical code,
     * and a crossing that arrived while nothing was subscribed is simply picked up by the
     * next read rather than lost.
     *
     * `onSubscription` rather than a read before `collect`, because the gap between those
     * two statements is exactly the window a broadcast would fall through: it runs after
     * the subscription is registered, so no crossing can land unheard and unread.
     */
    private fun watchGeofenceCrossings() {
        geofenceNotifier.ensureChannel()
        scope.launch {
            tracker.events
                .onSubscription { drainGeofenceCrossings() }
                .collect { event ->
                    if (event is TrackerEvent.GeofenceEntered || event is TrackerEvent.GeofenceExited) {
                        drainGeofenceCrossings()
                    }
                }
        }
    }

    /** Reads the SDK's crossing history and notifies whatever this app has not seen yet. */
    private fun drainGeofenceCrossings() {
        val crossings = runCatching { tracker.getGeofenceEvents(limit = GEOFENCE_SCAN_LIMIT) }
            .getOrElse {
                Log.w(TRACKER_TAG, "geofence history unreadable", it)
                return
            }

        geofenceAlerts.record(crossings, System.currentTimeMillis()).forEach { alert ->
            Log.i(
                TRACKER_TAG,
                "geofence ${alert.transition} ${alert.geofenceId} at ${alert.crossedAtMs}"
            )
            if (isNotifiable(alert)) geofenceNotifier.post(alert)
        }
    }

    /**
     * Whether a crossing is worth interrupting the user for.
     *
     * **Every crossing is recorded; only some are notified**, and the one exclusion is the
     * SDK's own stationary wake fence. That fence is battery plumbing, not a place: the
     * motion layer drops it around the device every time it stops and tears it down again
     * when it moves, so a normal drive through traffic crosses it repeatedly. Notifying on
     * it would bury the fences a host actually registered under a notification per traffic
     * light, and the crossing is still in the log, in the card and in the capture log for
     * anyone diagnosing the motion layer itself.
     *
     * Compared against the configured id rather than a constant, because
     * `MotionConfig.stationaryGeofenceId` is a host setting and this app's config console
     * can change it mid-run.
     */
    private fun isNotifiable(alert: GeofenceAlert): Boolean =
        alert.geofenceId != defaultConfig.motion.stationaryGeofenceId

    /** Clears the notified-crossing record and pulls down anything still in the shade. */
    fun clearGeofenceAlerts() {
        geofenceNotifier.cancelAll()
        geofenceAlerts.clear()
    }

    /**
     * Road snapping, if `OSRM_BASE_URL` is set — in `local.properties`, else the committed
     * `configuration.properties` it falls back to.
     *
     * Blank is the default and a perfectly good configuration: no provider is installed,
     * `buildTrack` never leaves the device, and the polyline is drawn from the fixes that
     * were captured. Everything up to this point — the acceptance pipeline, cornering
     * process noise, the spline — makes that line as good as it can be *without a road
     * network*. This is the step that gives it one.
     *
     * Installed before `ready()` because a provider set after the first `buildTrack` would
     * leave that track unsnapped and every later one snapped, which looks like a bug in
     * the SDK rather than a race in the host.
     */
    private fun installRoadSnapping() {
        val baseUrl = BuildConfig.OSRM_BASE_URL
        if (baseUrl.isBlank()) return

        tracker.setRoadSnapProvider(
            OsrmSnapProvider(
                baseUrl = baseUrl,
                client = OkHttpClient.Builder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .readTimeout(Duration.ofSeconds(10))
                    .build(),
            ),
        )
    }

    companion object {
        /**
         * The one logcat tag the whole sample writes under, SDK callbacks included.
         *
         * `adb logcat -s TRACKER_TAG` is then the complete picture: the config at startup,
         * every `TrackerEvent`, every `SyncEvent`, and each SDK state flow the sample
         * observes.
         */
        const val TRACKER_TAG: String = "TRACKER_TAG"

        /**
         * Layer 1 of the debug overlay: every fix as the OS delivered it, before any gate.
         *
         * A named constant rather than a literal in the builder because the UI has to
         * state the same fact and there is no way to read it back — `Tracker` exposes no
         * resolved config. Two places asserting "raw fixes are on" from two sources is how
         * a screen ends up telling you to enable something that is already enabled.
         */
        const val PERSIST_RAW_FIXES: Boolean = true

        /** Layer 3: every judged fix in point form, accepted or not. */
        const val PERSIST_RAW_POINTS: Boolean = true

        /**
         * How far back a crossing scan reads the SDK's geofence history.
         *
         * It only has to cover what could have accumulated while this app was not
         * subscribed — a process death across a drive through several fences, not the whole
         * store. Reading more costs a bigger decode on every crossing; reading fewer than
         * the crossings that piled up during an outage would drop the oldest of them,
         * because the high-water mark advances past everything the scan returned.
         */
        const val GEOFENCE_SCAN_LIMIT: Int = 50

        /**
         * The device's readable name — `SAMSUNG SM-A546E`.
         *
         * Manufacturer upper-cased and the model as the vendor spells it. `MANUFACTURER`
         * rather than `BRAND`: they agree on most phones and disagree on the ones a fleet
         * actually has trouble with — a carrier-branded or OEM-rebadged handset reports
         * the reseller in `BRAND` and the company that built it in `MANUFACTURER`, and it
         * is the second that matches what is printed on the back.
         *
         * A **label, never an identifier**: every phone of one model sends this exact
         * string. `device_id` is what tells two of them apart.
         */
        val DEVICE_LABEL: String =
            "${Build.MANUFACTURER.uppercase(Locale.ROOT)} ${Build.MODEL}".trim()
    }
}

/**
 * What this sample sends as the upload envelope's `session_id`: `26-08-2026 03:14 PM`.
 *
 * Top-level and `internal` rather than private to [SampleApplication] because two places
 * need the same answer — the envelope that goes out, and the Home screen row that claims
 * what went out. Two formatters would drift, and a screen that misreports the wire is
 * worse than one that reports nothing.
 *
 * `TrackSession.startedAtMs` is wall-clock milliseconds, rendered against
 * [ZoneId.systemDefault] — the clock the field worker was actually looking at. The
 * instant is fixed at session start; a device carried across a timezone mid-session
 * changes only how it renders, never which moment it names.
 *
 * **This replaces the SDK's `TrackSession.id`, and that is a trade the sample is making
 * deliberately, not a pattern to copy blindly.** What it gives up:
 *
 *  - **Uniqueness.** Two sessions started in the same minute produce the same string.
 *    A double tap on Start does exactly that — `StartTrackingUseCase` opens a new session
 *    per call — and the server cannot tell the two apart.
 *  - **Correlation.** Nothing on the wire now matches the id the SDK stores locally, so an
 *    uploaded batch cannot be traced back to a session in the on-device database or in the
 *    debug overlay.
 *
 * What it buys is a value readable in a backend without a join, which for a diagnostic
 * sample is worth more than either. A production host that wants both should send the id
 * and put the formatted time in a field of its own.
 */
internal fun sessionEnvelopeId(session: TrackSession): String =
    SESSION_ID_FORMAT.format(
        Instant.ofEpochMilli(session.startedAtMs).atZone(ZoneId.systemDefault()),
    )

/**
 * The pattern the user asked for, with two choices worth stating.
 *
 * `Locale.US` is pinned rather than left to the device, and that is not cosmetic: `hh` and
 * `a` are locale-sensitive, so on a Hindi or Arabic device the default locale renders
 * localised digits and a localised AM/PM marker. The server would receive
 * `०३:१४ पूर्वाह्न` where it expected `03:14 PM`. The *timezone* still follows the
 * device — only the rendering is fixed.
 *
 * `DateTimeFormatter` and not `SimpleDateFormat`: this is read from whichever thread calls
 * `installSync`, and `SimpleDateFormat` is mutable and not thread-safe.
 */
private val SESSION_ID_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd-MM-yyyy hh:mm a", Locale.US)
