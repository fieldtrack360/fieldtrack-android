package com.field360.tracker

import com.field360.traker.geo.model.MockPolicy
import com.field360.tracker.integrity.IntegrityPolicy
import java.net.URI
import com.field360.tracker.domain.model.TrackerGeofence
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * @property reset `true` (default) — `ready()` applies this config on top of factory
 *   defaults. `false` — the persisted config wins and **this object is ignored after
 *   the first launch**; only `setConfig()` changes anything thereafter.
 *
 *   Leave it `true` during development. A `false` here with edited constants is the
 *   classic "my config changes do nothing" bug, and the single most common support
 *   question in this category (SDK-COMPARISON §5).
 */
@Serializable
public data class TrackerConfig(
    val geolocation: GeolocationConfig = GeolocationConfig(),
    val motion: MotionConfig = MotionConfig(),
    val service: ServiceConfig = ServiceConfig(),
    val persistence: PersistenceConfig = PersistenceConfig(),
    val sensors: SensorConfig = SensorConfig(),
    val security: SecurityConfig = SecurityConfig(),
    @Transient
    val license: String? = null,
    /**
     * Scheme and host your backend lives at — e.g. `https://api.example.com`.
     *
     * **Core never reads it.** It opens no socket and has no endpoint of its own; this is
     * carried here so a host with one base URL for its whole app can set it once, in the
     * config it is already building, and have `fieldtrack-sync` resolve a path against it:
     *
     * ```kotlin
     * trackIt.ready(TrackerConfig.builder().baseUrl("https://api.example.com").build())
     * sync.configure(SyncConfig.builder().path("v1/location/batch").build())
     * ```
     *
     * A `SyncConfig` that already carries an absolute URL wins — this is a fallback, never
     * an override, so a host that sets both gets the one it wrote closest to the upload.
     *
     * Persisted with the rest of the config, so it survives a process death like every other
     * field. Do not put a credential in it: it is stored in plain text.
     */
    val baseUrl: String? = null,
    val reset: Boolean = true,
) {
    /** Fails `ready()` fast and by name, rather than deep inside a provider. */
    public fun validate(): List<String> = buildList {
        if (geolocation.intervalMs < geolocation.fastestIntervalMs) {
            add("geolocation.intervalMs (${geolocation.intervalMs}) must be >= fastestIntervalMs (${geolocation.fastestIntervalMs}) — EC-120")
        }
        if (geolocation.distanceFilterM > 0f) {
            add("geolocation.distanceFilterM must be 0; a non-zero OS distance filter generates stationary drift — EC-119")
        }
        // EC-121: a heartbeat close to the sampling interval fires every fix and
        // defeats stationary suppression entirely.
        val minHeartbeatSec = geolocation.intervalMs / 1000 * HEARTBEAT_INTERVAL_MULTIPLE
        if (motion.heartbeatIntervalSec < minHeartbeatSec) {
            add("motion.heartbeatIntervalSec must be >= $HEARTBEAT_INTERVAL_MULTIPLE x the sampling interval ($minHeartbeatSec s) — EC-121")
        }
        if (motion.stationaryRadiusM <= 0f || motion.stationaryRadiusM.isNaN()) {
            add("motion.stationaryRadiusM must be > 0")
        }
        if (motion.stationaryGeofenceId.isBlank()) {
            add("motion.stationaryGeofenceId must not be blank")
        }
        if (motion.stationaryGeofenceOnEnterEvent.isBlank()) {
            add("motion.stationaryGeofenceOnEnterEvent must not be blank")
        }
        if (motion.stationaryGeofenceOnExitEvent.isBlank()) {
            add("motion.stationaryGeofenceOnExitEvent must not be blank")
        }
        // Only when the stage is on: the bound is a safety valve, and a host that never
        // opens the valve has no reason to be refused start-up over its size. Zero or
        // negative would mean "never expire", which is the one setting that turns a broken
        // accelerometer into a silent session (EC-142).
        if (motion.suppressWhileStationary && motion.stillnessEscapeMin <= 0) {
            add("motion.stillnessEscapeMin must be > 0 when suppressWhileStationary is on — EC-142")
        }
        // Only when it will actually be posted: a host that leaves the diagnostic off has
        // no reason to be refused start-up over a string nothing reads.
        if (service.showSyncStatusInNotification && service.syncNotificationText.isBlank()) {
            add("service.syncNotificationText must not be blank when showSyncStatusInNotification is on")
        }
        if (service.syncNotificationSubText?.isBlank() == true) {
            add("service.syncNotificationSubText must not be blank — use null for no subtitle")
        }
        // Checked here rather than where it is consumed, because a typo'd base URL should
        // fail while the host is assembling config — not one `configure()` call later in a
        // different module, reported against a path the host did not write.
        baseUrl?.let { url ->
            val uri = runCatching { URI(url) }.getOrNull()
            if (url.isBlank() || uri?.scheme == null || uri.host.isNullOrBlank()) {
                add("baseUrl must be an absolute URL with a scheme and host, e.g. https://api.example.com")
            }
        }
        // EC-45: the tiers must actually be ordered, or the "faster" one is slower than
        // what it replaces and the burst quietly makes turn geometry worse.
        if (geolocation.turnBurst) {
            if (geolocation.turnBurstIntervalMs <= 0) {
                add("geolocation.turnBurstIntervalMs must be > 0 — EC-45")
            }
            val slowest = if (geolocation.adaptiveCadence) {
                geolocation.vehicularIntervalMs
            } else {
                geolocation.intervalMs
            }
            if (geolocation.turnBurstIntervalMs > slowest) {
                add(
                    "geolocation.turnBurstIntervalMs (${geolocation.turnBurstIntervalMs}) must be <= the tier " +
                        "it accelerates ($slowest) — EC-45",
                )
            }
        }
        if (geolocation.navigationMode) {
            if (geolocation.navigationIntervalMs <= 0) {
                add("geolocation.navigationIntervalMs must be > 0")
            }
            if (geolocation.navigationIntervalMs < geolocation.navigationFastestIntervalMs) {
                add(
                    "geolocation.navigationIntervalMs (${geolocation.navigationIntervalMs}) must be >= " +
                        "navigationFastestIntervalMs (${geolocation.navigationFastestIntervalMs}) — EC-120",
                )
            }
            // A 1 Hz stream without a foreground service is throttled or killed at the
            // first backgrounding — a failure that presents as "navigation randomly
            // stops" and is invisible in any log the host will think to read.
            if (!service.foregroundService) {
                add("geolocation.navigationMode requires service.foregroundService")
            }
        }
        // Negatives only. A value at or below intervalMs is a legal way to say "no parked
        // tier" — refusing it would fail every host with a slow base interval on upgrade.
        if (geolocation.stationaryIntervalMs < 0) {
            add("geolocation.stationaryIntervalMs must be >= 0 (0 disables the parked tier)")
        }
        if (service.powerReportIntervalMin < 0) {
            add("service.powerReportIntervalMin must be >= 0 (0 disables the report)")
        }
        if (persistence.maxDaysToPersist < 0) add("persistence.maxDaysToPersist must be >= 0")

        addAll(geolocation.accuracy.validate())

        // A network-only stream cannot beat a GNSS-calibrated ceiling. Fused fixes run at
        // 4-20 m; Wi-Fi/cell centroids run at 20-2000 m, so a 20-30 m ceiling rejects every
        // fix the provider is capable of producing and the session stores nothing at all.
        // Fail here rather than let the host debug an empty track (EC-32).
        if (geolocation.providerType == LocationProviderType.NETWORK_ONLY &&
            geolocation.accuracy.maxAccuracyM < MIN_NETWORK_ACCURACY_M
        ) {
            add(
                "geolocation.providerType=NETWORK_ONLY needs an accuracy ceiling of at least " +
                    "$MIN_NETWORK_ACCURACY_M m (currently ${geolocation.accuracy.maxAccuracyM} m) — " +
                    "use AccuracyProfile.RELAXED or CUSTOM",
            )
        }

        // PASSIVE delivers whatever other apps happened to request, at whatever cadence
        // they requested it. There is no stream to accelerate and no fix to force.
        if (geolocation.providerType == LocationProviderType.PASSIVE && geolocation.navigationMode) {
            add("geolocation.navigationMode cannot be used with providerType=PASSIVE")
        }

        addAll(security.validate())

    }

    public companion object {
        internal const val HEARTBEAT_INTERVAL_MULTIPLE = 5

        /** Below this a network centroid can never pass, so the ceiling is a mute button. */
        internal const val MIN_NETWORK_ACCURACY_M = 50f

        /** `TrackerConfig.builder()` — the Java-friendly entry point. See [Builder]. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }

    /**
     * Fluent, Java-callable construction of the whole config.
     *
     * The `data class` constructor is unchanged and remains the idiomatic Kotlin route —
     * named arguments and `copy()` already do this job well. This exists because they do
     * it only from Kotlin: from Java, `TrackerConfig(GeolocationConfig(...), ...)` means
     * positionally constructing five nested classes with ~60 parameters between them, and
     * every added field is a source break for every host that did.
     *
     * ```kotlin
     * val config = TrackerConfig.builder()
     *     .provider(LocationProviderType.GPS_ONLY)
     *     .accuracyProfile(AccuracyProfile.STRICT)
     *     .useStepCorroboration(true)
     *     .build()
     * ```
     *
     * [build] runs [validate] and throws `IllegalArgumentException` on failure. That is a
     * deliberate exception to the SDK's no-throw contract: everything reachable from
     * [Tracker] returns a typed `TrackerResult` because it runs inside a host's coroutine
     * where a throw is an unpreventable crash. This runs on the host's own thread while it
     * is assembling a value, which is exactly where fail-fast belongs — the alternative is
     * an invalid config that reports itself an entire `ready()` call later. Use
     * [buildUnchecked] when the config is being assembled from untrusted input and the
     * host would rather read [validate] itself.
     */
    public class Builder {

        private var geolocation: GeolocationConfig = GeolocationConfig()
        private var motion: MotionConfig = MotionConfig()
        private var service: ServiceConfig = ServiceConfig()
        private var persistence: PersistenceConfig = PersistenceConfig()
        private var sensors: SensorConfig = SensorConfig()
        private var security: SecurityConfig = SecurityConfig()
        private var license: String? = null
        private var baseUrl: String? = null
        private var reset: Boolean = true

        // ── whole blocks, for a host that already has one ────────────────────

        public fun geolocation(value: GeolocationConfig): Builder = apply { geolocation = value }
        public fun motion(value: MotionConfig): Builder = apply { motion = value }
        public fun service(value: ServiceConfig): Builder = apply { service = value }
        public fun persistence(value: PersistenceConfig): Builder = apply { persistence = value }
        public fun sensors(value: SensorConfig): Builder = apply { sensors = value }
        /** Device-integrity policy — see [SecurityConfig]. Waived entirely in debuggable builds. */
        public fun security(value: SecurityConfig): Builder = apply { security = value }
        /** Optional release-build license token. Ignored by persistence. */
        public fun license(value: String?): Builder = apply { license = value }

        /**
         * Base URL for the upload endpoint — see [TrackerConfig.baseUrl].
         *
         * Read only by `fieldtrack-sync`, and only when a `SyncConfig` does not carry an
         * absolute URL of its own. Setting it with that module absent is harmless and does
         * nothing.
         */
        public fun baseUrl(value: String?): Builder = apply { baseUrl = value }

        /** See [TrackerConfig.reset] — leave `true` during development. */
        public fun reset(value: Boolean): Builder = apply { reset = value }

        // ── geolocation ──────────────────────────────────────────────────────

        public fun trackingMode(value: TrackingMode): Builder =
            apply { geolocation = geolocation.copy(trackingMode = value) }

        /**
         * Which hardware actually produces the fixes — see [LocationProviderType].
         *
         * This is a different question from [desiredAccuracy], which only biases the fused
         * provider's own choice among the sources it has.
         */
        public fun provider(value: LocationProviderType): Builder =
            apply { geolocation = geolocation.copy(providerType = value) }

        /** Track without Google Play services. See [GeolocationConfig.providerFallback]. */
        public fun providerFallback(value: Boolean): Builder =
            apply { geolocation = geolocation.copy(providerFallback = value) }

        public fun desiredAccuracy(value: DesiredAccuracy): Builder =
            apply { geolocation = geolocation.copy(desiredAccuracy = value) }

        // ── the accuracy meter ───────────────────────────────────────────────

        /**
         * The named ceilings. [AccuracyProfile.CUSTOM] needs [maxAccuracyMeters] as well —
         * setting one without the other fails [build].
         */
        public fun accuracyProfile(value: AccuracyProfile): Builder = apply {
            geolocation = geolocation.copy(accuracy = geolocation.accuracy.copy(profile = value))
        }

        /**
         * The ceiling in metres, and an implicit switch to [AccuracyProfile.CUSTOM].
         *
         * Switching the profile here rather than making the host set both is the whole
         * point: `maxAccuracyMeters(15f)` silently doing nothing because the profile was
         * still `BALANCED` is precisely the class of bug this API is meant to remove.
         */
        public fun maxAccuracyMeters(value: Float): Builder = apply {
            geolocation = geolocation.copy(
                accuracy = geolocation.accuracy.copy(
                    profile = AccuracyProfile.CUSTOM,
                    maxAccuracyMeters = value,
                ),
            )
        }

        /** Post-gap re-anchor bar; `null` restores the profile's own value (EC-140). */
        public fun recoveryTrustMeters(value: Float?): Builder = apply {
            geolocation = geolocation.copy(
                accuracy = geolocation.accuracy.copy(recoveryTrustMeters = value),
            )
        }

        public fun accuracy(value: AccuracyConfig): Builder =
            apply { geolocation = geolocation.copy(accuracy = value) }

        // ── cadence ──────────────────────────────────────────────────────────

        public fun intervalMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(intervalMs = value) }

        public fun fastestIntervalMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(fastestIntervalMs = value) }

        public fun maxUpdateDelayMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(maxUpdateDelayMs = value) }

        public fun maxFixAgeMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(maxFixAgeMs = value) }

        public fun deliveryStalenessMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(deliveryStalenessMs = value) }

        public fun waitForAccurateLocation(value: Boolean): Builder =
            apply { geolocation = geolocation.copy(waitForAccurateLocation = value) }

        /**
         * The latency-over-battery trade for hardware whose background tracking is *late*
         * rather than absent.
         *
         * Three settings, and they are three settings rather than a mode because each is
         * independently useful and a host may want to undo one of them. Call it before your
         * own overrides, not after.
         *
         *  - `maxUpdateDelayMs = 0` — no OS batching. The default holds fixes for up to a
         *    full interval before waking the app, which is what makes background points
         *    arrive in clumps.
         *  - `waitForAccurateLocation = false` — take the first fix and let the accuracy
         *    meter judge it, rather than stalling every rebuilt request while the chip
         *    reaches its accuracy target. `LocationStreamController` rebuilds on every
         *    cadence change, so this is charged far more often than once per session.
         *  - `wakeLockMs` doubled — more room for the ingest coroutine to run between fixes
         *    on a ROM that freezes the process aggressively.
         *
         * **Not an OEM detector, deliberately.** Nothing here branches on
         * `Build.MANUFACTURER`: a device allowlist is wrong the day a ROM ships, and the
         * behaviour this compensates for is a *setting* (MIUI/HyperOS "Battery saver") that
         * a user on any device can turn on. The host knows its fleet; the SDK does not.
         *
         * Costs battery. It is the right default for a delivery or field-force app whose
         * users are paid to be tracked, and the wrong one for a background feature the user
         * did not ask for.
         */
        public fun aggressiveOemProfile(): Builder = apply {
            geolocation = geolocation.copy(
                maxUpdateDelayMs = 0,
                waitForAccurateLocation = false,
            )
            service = service.copy(wakeLockMs = service.wakeLockMs * 2)
        }

        public fun adaptiveCadence(value: Boolean): Builder =
            apply { geolocation = geolocation.copy(adaptiveCadence = value) }

        public fun vehicularIntervalMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(vehicularIntervalMs = value) }

        public fun turnBurst(value: Boolean): Builder =
            apply { geolocation = geolocation.copy(turnBurst = value) }

        public fun turnBurstIntervalMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(turnBurstIntervalMs = value) }

        public fun navigationMode(value: Boolean): Builder =
            apply { geolocation = geolocation.copy(navigationMode = value) }

        public fun navigationIntervalMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(navigationIntervalMs = value) }

        public fun navigationFastestIntervalMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(navigationFastestIntervalMs = value) }

        /** See [GeolocationConfig.stationaryIntervalMs]. `0` keeps the base interval while parked. */
        public fun stationaryIntervalMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(stationaryIntervalMs = value) }

        /** See [GeolocationConfig.stationaryAccuracy]. `null` keeps [GeolocationConfig.desiredAccuracy]. */
        public fun stationaryAccuracy(value: DesiredAccuracy?): Builder =
            apply { geolocation = geolocation.copy(stationaryAccuracy = value) }

        public fun oneShotTimeoutMs(value: Long): Builder =
            apply { geolocation = geolocation.copy(oneShotTimeoutMs = value) }

        public fun mockLocationPolicy(value: MockPolicy): Builder =
            apply { geolocation = geolocation.copy(mockLocationPolicy = value) }

        // ── motion ───────────────────────────────────────────────────────────

        public fun activityRecognition(value: Boolean): Builder =
            apply { motion = motion.copy(activityRecognition = value) }

        public fun activityRecognitionIntervalMs(value: Long): Builder =
            apply { motion = motion.copy(activityRecognitionIntervalMs = value) }

        public fun activityConfidenceMin(value: Int): Builder =
            apply { motion = motion.copy(activityConfidenceMin = value) }

        public fun snapshotConfidenceMin(value: Int): Builder =
            apply { motion = motion.copy(snapshotConfidenceMin = value) }

        public fun disableStopDetection(value: Boolean): Builder =
            apply { motion = motion.copy(disableStopDetection = value) }

        public fun stopOnStationary(value: Boolean): Builder =
            apply { motion = motion.copy(stopOnStationary = value) }

        public fun suppressWhileStationary(value: Boolean): Builder =
            apply { motion = motion.copy(suppressWhileStationary = value) }

        public fun stillnessEscapeMin(value: Int): Builder =
            apply { motion = motion.copy(stillnessEscapeMin = value) }

        public fun stopTimeoutMin(value: Int): Builder =
            apply { motion = motion.copy(stopTimeoutMin = value) }

        public fun stationaryRadiusM(value: Float): Builder =
            apply { motion = motion.copy(stationaryRadiusM = value) }

        public fun stationaryGeofenceId(value: String): Builder =
            apply { motion = motion.copy(stationaryGeofenceId = value) }

        public fun stationaryGeofenceOnEnterEvent(value: String): Builder =
            apply { motion = motion.copy(stationaryGeofenceOnEnterEvent = value) }

        public fun stationaryGeofenceOnExitEvent(value: String): Builder =
            apply { motion = motion.copy(stationaryGeofenceOnExitEvent = value) }

        public fun motionTriggerDelayMs(value: Long): Builder =
            apply { motion = motion.copy(motionTriggerDelayMs = value) }

        public fun heartbeatIntervalSec(value: Int): Builder =
            apply { motion = motion.copy(heartbeatIntervalSec = value) }

        public fun persistHeartbeat(value: Boolean): Builder =
            apply { motion = motion.copy(persistHeartbeat = value) }

        public fun bearingChangeCaptureDeg(value: Int): Builder =
            apply { motion = motion.copy(bearingChangeCaptureDeg = value) }

        public fun cornerAnchorCapture(value: Boolean): Builder =
            apply { motion = motion.copy(cornerAnchorCapture = value) }

        // ── sensors ──────────────────────────────────────────────────────────

        public fun useSignificantMotion(value: Boolean): Builder =
            apply { sensors = sensors.copy(useSignificantMotion = value) }

        public fun useStepCorroboration(value: Boolean): Builder =
            apply { sensors = sensors.copy(useStepCorroboration = value) }

        public fun useAccelerometerVeto(value: Boolean): Builder =
            apply { sensors = sensors.copy(useAccelerometerVeto = value) }

        public fun useBarometer(value: Boolean): Builder =
            apply { sensors = sensors.copy(useBarometer = value) }

        public fun stepBatchLatencyMs(value: Long): Builder =
            apply { sensors = sensors.copy(stepBatchLatencyMs = value) }

        public fun useGyroTurnPrediction(value: Boolean): Builder =
            apply { sensors = sensors.copy(useGyroTurnPrediction = value) }

        // ── service ──────────────────────────────────────────────────────────

        public fun foregroundService(value: Boolean): Builder =
            apply { service = service.copy(foregroundService = value) }

        public fun stopOnTerminate(value: Boolean): Builder =
            apply { service = service.copy(stopOnTerminate = value) }

        public fun startOnBoot(value: Boolean): Builder =
            apply { service = service.copy(startOnBoot = value) }

        public fun healthLoopMs(value: Long): Builder =
            apply { service = service.copy(healthLoopMs = value) }

        public fun watchdogIntervalMs(value: Long): Builder =
            apply { service = service.copy(watchdogIntervalMs = value) }

        public fun watchdogThrottleMs(value: Long): Builder =
            apply { service = service.copy(watchdogThrottleMs = value) }

        public fun backstopIntervalMin(value: Int): Builder =
            apply { service = service.copy(backstopIntervalMin = value) }

        public fun serviceHeartbeatMin(value: Int): Builder =
            apply { service = service.copy(serviceHeartbeatMin = value) }

        public fun deadTrackerMovingMin(value: Int): Builder =
            apply { service = service.copy(deadTrackerMovingMin = value) }

        public fun deadTrackerStationaryMin(value: Int): Builder =
            apply { service = service.copy(deadTrackerStationaryMin = value) }

        public fun wakeLockMs(value: Long): Builder =
            apply { service = service.copy(wakeLockMs = value) }

        public fun wakeLockPolicy(value: WakeLockPolicy): Builder =
            apply { service = service.copy(wakeLockPolicy = value) }

        public fun notification(title: String, text: String): Builder =
            apply { service = service.copy(notificationTitle = title, notificationText = text) }

        public fun notificationChannel(id: String, name: String): Builder =
            apply { service = service.copy(notificationChannelId = id, notificationChannelName = name) }

        public fun notificationSmallIconResName(value: String?): Builder =
            apply { service = service.copy(notificationSmallIconResName = value) }

        /** See [ServiceConfig.showRecoveryNotification]. On by default. */
        public fun showRecoveryNotification(value: Boolean): Builder =
            apply { service = service.copy(showRecoveryNotification = value) }

        /** Wording of the tap-to-resume prompt posted on `FGS_START_REFUSED`. */
        public fun recoveryNotification(title: String, text: String): Builder =
            apply {
                service = service.copy(
                    recoveryNotificationTitle = title,
                    recoveryNotificationText = text,
                )
            }

        public fun recoveryNotificationChannel(id: String, name: String): Builder =
            apply {
                service = service.copy(
                    recoveryNotificationChannelId = id,
                    recoveryNotificationChannelName = name,
                )
            }

        /** See [ServiceConfig.showBatterySaverWarning]. On by default. */
        public fun showBatterySaverWarning(value: Boolean): Builder =
            apply { service = service.copy(showBatterySaverWarning = value) }

        /** Wording of the battery-saver warning: the description line and the button label. */
        public fun batterySaverWarning(text: String, actionLabel: String): Builder =
            apply {
                service = service.copy(
                    batterySaverWarningText = text,
                    batterySaverActionLabel = actionLabel,
                )
            }

        /** Diagnostic only — see [ServiceConfig.showSyncStatusInNotification]. */
        public fun showSyncStatusInNotification(value: Boolean): Builder =
            apply { service = service.copy(showSyncStatusInNotification = value) }

        /**
         * The upload-status wording. **Subtitle and description only** — unlike
         * [notification], neither argument can touch the notification's title, which stays
         * [ServiceConfig.notificationTitle] in both states.
         *
         * @param subText shown beside the title while the status line is up; `null` for no
         *   subtitle. See [ServiceConfig.syncNotificationSubText].
         * @param text the description, supporting `{pending}` and `{age}` — see
         *   [ServiceConfig.syncNotificationText].
         */
        public fun syncNotification(subText: String?, text: String): Builder =
            apply {
                service = service.copy(
                    syncNotificationSubText = subText,
                    syncNotificationText = text,
                )
            }

        /** See [ServiceConfig.powerReportIntervalMin]. `0` disables the report. */
        public fun powerReportIntervalMin(value: Int): Builder =
            apply { service = service.copy(powerReportIntervalMin = value) }

        // ── persistence ──────────────────────────────────────────────────────

        public fun maxDaysToPersist(value: Int): Builder =
            apply { persistence = persistence.copy(maxDaysToPersist = value) }

        public fun maxRecords(value: Int): Builder =
            apply { persistence = persistence.copy(maxRecords = value) }

        public fun persistRawFixes(value: Boolean): Builder =
            apply { persistence = persistence.copy(persistRawFixes = value) }

        public fun rawRingCapacity(value: Int): Builder =
            apply { persistence = persistence.copy(rawRingCapacity = value) }

        public fun persistRawPoints(value: Boolean): Builder =
            apply { persistence = persistence.copy(persistRawPoints = value) }

        public fun rawPointRingCapacity(value: Int): Builder =
            apply { persistence = persistence.copy(rawPointRingCapacity = value) }

        public fun persistDecisions(value: Boolean): Builder =
            apply { persistence = persistence.copy(persistDecisions = value) }

        public fun decisionRetentionDays(value: Int): Builder =
            apply { persistence = persistence.copy(decisionRetentionDays = value) }

        public fun decisionMaxRows(value: Int): Builder =
            apply { persistence = persistence.copy(decisionMaxRows = value) }

        // ── device integrity ─────────────────────────────────────────────────

        /**
         * Master switch for the whole integrity layer.
         *
         * `false` in a release source set is what `FieldTrackSecurityDisabled` lint flags —
         * see docs/DEVICE-INTEGRITY-PLAN.md §7.
         */
        public fun securityEnabled(value: Boolean): Builder =
            apply { security = security.copy(enabled = value) }

        public fun accessibilityPolicy(value: IntegrityPolicy): Builder =
            apply { security = security.copy(accessibility = value) }

        public fun developerModePolicy(value: IntegrityPolicy): Builder =
            apply { security = security.copy(developerMode = value) }

        public fun hookingPolicy(value: IntegrityPolicy): Builder =
            apply { security = security.copy(hooking = value) }

        public fun clockPolicy(value: IntegrityPolicy): Builder =
            apply { security = security.copy(clock = value) }

        public fun mockLocationIntegrityPolicy(value: IntegrityPolicy): Builder =
            apply { security = security.copy(mockLocation = value) }

        /** Accessibility packages that never raise a finding — see [SecurityConfig.accessibilityAllowlist]. */
        public fun accessibilityAllowlist(value: Set<String>): Builder =
            apply { security = security.copy(accessibilityAllowlist = value) }

        public fun maxClockSkewMs(value: Long): Builder =
            apply { security = security.copy(maxClockSkewMs = value) }

        public fun integrityRecheckIntervalMs(value: Long): Builder =
            apply { security = security.copy(recheckIntervalMs = value) }

        // ── terminal ─────────────────────────────────────────────────────────

        /** @throws IllegalArgumentException if [TrackerConfig.validate] reports anything. */
        public fun build(): TrackerConfig {
            val config = buildUnchecked()
            val errors = config.validate()
            require(errors.isEmpty()) { "Invalid TrackerConfig: ${errors.joinToString("; ")}" }
            return config
        }

        /** The same value, unvalidated. `ready()` still validates and returns a typed error. */
        public fun buildUnchecked(): TrackerConfig = TrackerConfig(
            geolocation = geolocation,
            motion = motion,
            service = service,
            persistence = persistence,
            sensors = sensors,
            security = security,
            license = license,
            baseUrl = baseUrl,
            reset = reset,
        )
    }
}

@Serializable
public data class GeolocationConfig(
    val trackingMode: TrackingMode = TrackingMode.ADAPTIVE,
    /**
     * Which provider produces the fixes. Defaults to [LocationProviderType.FUSED], which
     * is the behaviour that shipped before this option existed.
     *
     * Orthogonal to [desiredAccuracy]: that biases the *fused* provider's own choice among
     * the sources it has, and cannot exclude any of them. This picks the hardware.
     */
    val providerType: LocationProviderType = LocationProviderType.FUSED,
    /**
     * What to do when [providerType] is [LocationProviderType.FUSED] and Google Play services
     * is missing, disabled or too old.
     *
     * **On by default:** capture runs on Android's own [LocationProviderType.PLATFORM_FUSED],
     * or on [LocationProviderType.GPS_ONLY] where the device does not have that, and a
     * `Diagnostic` says so. This is what makes Huawei, Fire OS and other Google-free phones
     * work. Activity recognition and geofence wake-ups need Google Play services and stay
     * unavailable there. The device is checked each time a request is made, so a phone that
     * is only updating Play services returns to [LocationProviderType.FUSED].
     *
     * `false` makes `start()` return `PLAY_SERVICES_UNAVAILABLE` instead.
     */
    val providerFallback: Boolean = true,
    val desiredAccuracy: DesiredAccuracy = DesiredAccuracy.HIGH,
    /** The accuracy meter — how good a fix must be before it is stored. See [AccuracyConfig]. */
    val accuracy: AccuracyConfig = AccuracyConfig(),
    /**
     * **Must stay 0.** A non-zero OS distance filter is a stationary-drift *generator*:
     * the OS only wakes you when noise exceeds the filter, so every update looks like
     * movement. All thinning is done in software, deliberately (EC-119).
     */
    val distanceFilterM: Float = 0f,
    val intervalMs: Long = 60_000,
    val fastestIntervalMs: Long = 30_000,
    /**
     * How long the OS may hold fixes before delivering them as a batch. **`0` disables
     * batching**; anything else is clamped to between one and two [intervalMs].
     *
     * Batching is a real battery win and a real latency cost, and the cost is what shows up
     * as "background points arrive in clumps a minute late". At the 60 s default the OS is
     * entitled to sit on a fix for a full minute before waking the app with it, which is
     * correct for a shift-logging product and wrong for anything a user watches.
     *
     * The `0` case was broken until recently: the clamp had a lower bound of one interval,
     * so every value including zero came back as at least `intervalMs` and batching could
     * not be turned off at all except through [navigationMode].
     */
    val maxUpdateDelayMs: Long = 60_000,
    val maxFixAgeMs: Long = 10_000,
    /**
     * Delivery lateness — `now - the fix's own timestamp`, at the moment the SDK receives
     * it — beyond which the fix is reported as late. `0` disables the report.
     *
     * **This is a diagnostic, not a gate. Nothing is dropped for being late**, and that is
     * deliberate: OS batching makes late delivery the *normal* case, the members of a batch
     * are late by construction, and discarding them is the defect this SDK already fixed
     * once — reading only `LocationResult.lastLocation` threw away 4-6 fixes per Doze
     * window and with them the samples turn geometry depends on (SOURCE-AUDIT A4). A
     * staleness *drop* would reintroduce that with a config flag on it.
     *
     * What it is for is answering the field question this SDK could not previously answer:
     * "is the device not producing fixes, or is it producing them and handing them over a
     * minute later?" Those have different causes and different fixes — the first is a dead
     * or throttled provider, the second is [maxUpdateDelayMs] plus an OEM that batches
     * harder than it claims — and they are indistinguishable from stored points alone,
     * because both look like a gap. Lateness beyond this threshold arrives as a throttled
     * [com.field360.tracker.domain.model.TrackerEvent.Diagnostic] naming the measured lag.
     *
     * Declared but read by nothing at all before this: it was config that could not affect
     * anything, exposed in the sample's own settings screen.
     */
    val deliveryStalenessMs: Long = 60_000,
    /**
     * Whether the fused provider should hold back its first fix until it reaches the
     * requested accuracy.
     *
     * `true` — the default and the behaviour that shipped when this was hardcoded — trades
     * time-to-first-fix for quality. That trade is charged more often than it looks:
     * `LocationStreamController` rebuilds the location request on every cadence change, and
     * each rebuild re-arms the wait. On a device with a slow GNSS lock, every
     * vehicular-tier and turn-burst transition therefore starts with a stall, which is
     * exactly where the extra samples were wanted.
     *
     * `false` takes the first fix as it comes and lets [accuracy] judge it, which is what
     * the accuracy meter is for. Pair it with `maxUpdateDelayMs = 0` on hardware whose
     * background tracking is late rather than absent — see the
     * [Builder.aggressiveOemProfile] preset.
     *
     * Ignored by the `LocationManager` providers ([LocationProviderType.GPS_ONLY] and
     * friends): the platform API has no equivalent, so those always behave as `false`.
     */
    val waitForAccurateLocation: Boolean = true,
    /** 12 s while vehicular — the biggest turn-fidelity win short of a routing API (EC-45). */
    val adaptiveCadence: Boolean = true,
    val vehicularIntervalMs: Long = 12_000,
    /**
     * Third cadence tier: sampling while the vehicle is measurably *turning*.
     *
     * Adaptive cadence is a guess about the whole drive — fast everywhere, because the
     * turns could be anywhere. This spends the battery only where the geometry is, and
     * `fieldtrack-geo`'s `TurnDetector` decides when that is. Off leaves exactly the
     * two-tier behaviour that shipped before it.
     */
    val turnBurst: Boolean = true,
    val turnBurstIntervalMs: Long = 4_000,
    val oneShotTimeoutMs: Long = 30_000,
    val mockLocationPolicy: MockPolicy = MockPolicy.FLAG,
    /**
     * Navigation cadence profile: ~1 Hz, high accuracy, OS batching off, overriding
     * every adaptive tier while on (SMOOTH-NAV-PLAN Phase 1).
     *
     * The adaptive tiers exist to spend battery only where the geometry is; navigation
     * inverts that trade — a screen-on, foreground use where a fix a second *is* the
     * product. While on: the request interval is [navigationIntervalMs], priority is
     * forced to high accuracy whatever [desiredAccuracy] says, and [maxUpdateDelayMs]
     * is ignored — a single batching window would hold more fixes than the animation
     * they feed.
     *
     * Requires `service.foregroundService`; a 1 Hz stream without one is throttled or
     * killed at the first backgrounding, which reads as "navigation randomly stops".
     */
    val navigationMode: Boolean = false,
    val navigationIntervalMs: Long = 1_000,
    val navigationFastestIntervalMs: Long = 500,
    /**
     * Request interval while the device is parked, in [TrackingMode.ADAPTIVE] only. A value
     * at or below [intervalMs] — `0` included — leaves the stream at [intervalMs] while
     * parked, which is the behaviour before this tier existed.
     *
     * [TrackingMode.ADAPTIVE] has always described itself as "heartbeat-only while
     * stationary", and the stream never actually slowed down: a phone on a desk held a
     * high-accuracy request at the base interval for the whole shift, waking the GNSS
     * receiver and the CPU every minute to produce fixes the stationary filter then threw
     * away. Field devices parked at a site for hours were the battery complaint.
     *
     * What this gives up is the stream as a wake path. A move that significant motion,
     * activity recognition and the stationary geofence all miss is noticed by the next
     * parked fix — up to this long later rather than up to [intervalMs] later (EC-57). Any
     * of the three firing, or a parked fix reporting vehicular speed, restores the moving
     * tiers at once.
     *
     * Entered at the `STATIONARY` transition, and also once a session that opened parked has
     * gone `motion.stopTimeoutMin` without moving — a session started, or revived after an
     * OEM kill, at a desk never passes through `STATIONARY` at all. OS batching is off on
     * this tier: one fix per window has nothing to batch, and holding it for another
     * interval would only deliver it later. [fastestIntervalMs] does not apply either: the
     * floor is this interval, so another app's faster request cannot feed the tier. Capped at half of
     * `service.deadTrackerStationaryMin`, so the watchdog never reports a healthy parked
     * device dead between two of its own fixes.
     *
     * Ignored in [TrackingMode.CONTINUOUS], which streams at [intervalMs] always — and is
     * what `MotionQuality.POOR` hardware is forced into, because there the stream is the only
     * wake path — and in [TrackingMode.MOTION_ONLY], which stops the stream outright.
     */
    val stationaryIntervalMs: Long = 300_000,
    /**
     * Priority of the parked-tier request; `null`, the default, keeps [desiredAccuracy].
     *
     * [DesiredAccuracy.BALANCED] saves more — Wi-Fi and cell rather than GNSS — but those
     * centroids hop indoors, and every hop is one more candidate for the stationary-drift
     * defences to judge. [stationaryIntervalMs] is most of the saving on its own; lower this
     * only on a fleet where a parked fix is not worth the receiver at all.
     */
    val stationaryAccuracy: DesiredAccuracy? = null,
)

@Serializable
public data class MotionConfig(
    val activityRecognition: Boolean = true,
    val activityRecognitionIntervalMs: Long = 10_000,
    val activityConfidenceMin: Int = 75,
    val snapshotConfidenceMin: Int = 50,
    /**
     * **Declared, never read.** No component in the SDK consumes it; setting it changes
     * nothing. Kept so stored config snapshots still deserialise.
     *
     * For suppressing points while parked, see [suppressWhileStationary], which is the
     * behaviour hosts reach for this expecting.
     */
    val disableStopDetection: Boolean = false,
    /**
     * **Declared, never read.** No component in the SDK consumes it; setting it changes
     * nothing. Kept so stored config snapshots still deserialise.
     *
     * Its name says "end the session when the user stops", which is an application
     * decision the SDK is not entitled to make on the host's behalf — that is why nothing
     * ever implemented it. For the thing hosts actually want here, which is to stop
     * *storing points* while parked without touching the session, see
     * [suppressWhileStationary].
     */
    val stopOnStationary: Boolean = false,
    /**
     * Drop points that only stationary drift explains, when non-GNSS hardware agrees the
     * device has not moved (EC-142). Off by default.
     *
     * The problem it solves is the one every field report describes the same way: the
     * phone is on a desk, nothing is moving, and points keep arriving. The pipeline's
     * stationary defences are all statistical — they reason about position, because
     * position is all a GNSS fix carries — so each has an escape hatch sized for a real
     * journey, and indoor multipath is capable of finding them. `StillnessMonitor` adds
     * evidence of a different kind: the accelerometer, which measures whether the device
     * moved rather than inferring it from where it claims to be.
     *
     * **A veto, never a trigger, and never a single witness.** It can only remove a point
     * the pipeline had already classified as stationary. It is not consulted once
     * displacement or Doppler say the device is moving, one counted step withdraws it, and
     * it expires after [stillnessEscapeMin] regardless. Those bounds are the whole reason
     * it is safe to ship at all: a motion API reporting `STILL` through a 17-minute drive
     * is a documented failure on this SDK's own target hardware (EC-53), and every one of
     * them exists so that a wrong sensor costs a suppressed drift point rather than a trip.
     *
     * Requires an accelerometer. On a device without one the monitor never asserts
     * stillness and this flag has no effect, which is also what `MotionQuality.POOR`
     * means — see `SensorProbe`.
     */
    val suppressWhileStationary: Boolean = false,
    /**
     * How long [suppressWhileStationary] may keep suppressing before it lets one fix
     * through regardless, minutes.
     *
     * The bound is not about accuracy, it is about failure: an accelerometer that stops
     * delivering, or a threshold that is wrong for some OEM's sensor, would otherwise
     * silence the track for the rest of the session with nothing to notice it. On expiry
     * the veto drops for one fix, the pipeline's own gates judge it as they did before
     * this stage existed, and the window starts again — so the worst case degrades to the
     * previous behaviour at a slow cadence instead of to silence.
     *
     * Thirty minutes: long enough that a genuinely parked vehicle is not punctuated by
     * drift points, short enough that a broken sensor shows up within one shift.
     */
    val stillnessEscapeMin: Int = 30,
    val stopTimeoutMin: Int = 5,
    val stationaryRadiusM: Float = 150f,
    val stationaryGeofenceId: String = TrackerGeofence.DEFAULT_ID,
    val stationaryGeofenceOnEnterEvent: String = TrackerGeofence.DEFAULT_ENTER_EVENT,
    val stationaryGeofenceOnExitEvent: String = TrackerGeofence.DEFAULT_EXIT_EVENT,
    val motionTriggerDelayMs: Long = 0,
    /**
     * DATA-plane heartbeat: warms the filter but is **not stored**. This is what makes
     * a two-hour steady user produce exactly one point. Distinct from the control-plane
     * [com.field360.tracker.domain.model.TrackerEvent.Heartbeat] (EC-48).
     */
    val heartbeatIntervalSec: Int = 900,
    val persistHeartbeat: Boolean = false,
    /**
     * Store a point whenever the heading has turned this far since the last stored one,
     * regardless of what the speed and distance gates decided. `0` disables it.
     *
     * This is the capture-side half of turn fidelity, and it is the half that adaptive
     * cadence cannot cover: at 12 s a corner taken at 25 km/h falls between two samples
     * that are each individually unremarkable, so both survive the gates and the polyline
     * draws the chord across the corner. Comparing headings is what makes the *angle*
     * itself a reason to keep a point (EC-45).
     *
     * 30° is below a motorway interchange and above lane-change and GPS heading noise.
     * It was 40°, which is a junction threshold rather than a bend threshold: because the
     * comparison runs against the last *stored* heading, a long curve turning 35° between
     * stored points never crossed it and the drawn line kept only the straight legs
     * either side. The engine's own floors — 15 m moved, 1.5 m/s, accuracy under 50 m —
     * are what keep the lower value from firing on noise.
     */
    val bearingChangeCaptureDeg: Int = 30,
    /**
     * Restore a rejected fix once the *next* fix shows a corner turned across it (EC-45e).
     *
     * The half [bearingChangeCaptureDeg] structurally cannot reach. That gate compares a
     * fix against the last **stored** point, so it looks backwards — and at a corner's
     * apex only half the turn is behind you. A 90° junction sampled on approach, at the
     * apex and on the exit offers the apex fix as a 45° change, under any threshold set to
     * recognise a junction; it is dropped, the exit fix is stored on the full 90°, and the
     * line runs straight from approach to exit. The vertex that would have described the
     * corner was discarded one fix earlier.
     *
     * So the rejection is held for one fix. If the path bent across it — by geometry, or
     * because the gyroscope or `TurnDetector` says the vehicle was turning — the fix is
     * stored after all, as `Reasons.CORNER_ANCHOR`.
     *
     * **Only the heuristic gate's rejections are ever reconsidered.** Every harder gate —
     * impossible speed, poor accuracy, the three-sigma outlier test — is untouched: a
     * corner is a reason to keep an unremarkable fix, never a reason to admit a bad one.
     *
     * The latency is one fix, and only for fixes that were being discarded. Accepted
     * points still reach `TrackerEvent.Location`, the live tail and the puck the instant
     * the pipeline accepts them.
     *
     * Set `false` for the pre-EC-45e behaviour exactly.
     */
    val cornerAnchorCapture: Boolean = true,
)

@Serializable
public data class SensorConfig(
    /** Permission-free, ~zero-power hardware wake for STATIONARY → MOVING (EC-132). */
    val useSignificantMotion: Boolean = true,
    /** Step-count veto on stationary drift, and confirmation of indoor walks (EC-133). */
    val useStepCorroboration: Boolean = true,
    val useAccelerometerVeto: Boolean = true,
    val useBarometer: Boolean = false,
    val stepBatchLatencyMs: Long = 60_000,
    /**
     * Arm the turn burst from the **gyroscope**, ahead of GNSS heading (EC-45d).
     *
     * `TurnDetector` can only see a turn in the difference between two fixes, so at a 12 s
     * cadence it learns about a corner at best 12 s after it began — by which time the
     * corner is behind the vehicle and the extra samples land on the straight after it.
     * Yaw rate rises as the wheel turns, a second or more before heading has moved enough
     * for GNSS to resolve it, so the burst runs *into* the corner instead of out of it.
     *
     * On by default, and cheaper than it sounds: the gyroscope is registered only while
     * fixes report vehicular speed and released within a minute of them stopping, so a
     * session spent walking or parked never opens it. Set `false` for GNSS-only turn
     * detection — the behaviour of every release before this one — on a fleet where the
     * power budget is tight enough to prefer the corners over the milliamps.
     *
     * A no-op when `geolocation.turnBurst` is off, and on a device with no gyroscope or no
     * gravity source.
     */
    val useGyroTurnPrediction: Boolean = true,
)

/**
 * @property stopOnTerminate defaults **false** and [startOnBoot] defaults **true** —
 *   both inverted from the incumbent. An SDK whose purpose is surviving termination
 *   should not ship defaults under which a swipe-away silently ends tracking; that
 *   failure is invisible until the data is missing (SDK-COMPARISON §4, EC-125).
 */
@Serializable
public data class ServiceConfig(
    val foregroundService: Boolean = true,
    val stopOnTerminate: Boolean = false,
    val startOnBoot: Boolean = true,
    val healthLoopMs: Long = 120_000,
    val watchdogIntervalMs: Long = 60_000,
    val watchdogThrottleMs: Long = 900_000,
    val backstopIntervalMin: Int = 15,
    /**
     * Cadence of the `AlarmManager` heartbeat that restores the service after an OEM kill,
     * minutes. `0` disables it.
     *
     * The one revival path that is not a `WorkManager` job. Every other layer in
     * [com.field360.tracker.service] §7 of PERMISSIONS.md that can act with the process
     * dead — [backstopIntervalMin], the restore worker — rides `JobScheduler`, and a
     * MIUI/HyperOS app left at the default *Restricted* battery setting does not get jobs
     * run at all (EC-22). `AlarmManager` is a separate subsystem with separate throttling,
     * so this keeps working when that one setting has switched the others off.
     *
     * Fifteen minutes because that is what `setAndAllowWhileIdle` will actually honour in
     * Doze — the platform rate-limits an app's while-idle alarms to roughly one per Doze
     * maintenance window, so asking for one a minute buys nothing and costs the wakeups
     * that do land. Matching [backstopIntervalMin] is deliberate on top of that: the two
     * are meant to be interchangeable, so that losing either leaves the same worst-case
     * recovery time rather than a much longer one.
     *
     * See [com.field360.tracker.service.ServiceHeartbeat] for what the host can do to make
     * this path stronger — declaring `SCHEDULE_EXACT_ALARM` itself upgrades the alarm to
     * exact, which on API 31+ is also what makes it eligible to start the foreground
     * service. The SDK does not declare that permission on a host's behalf (EC-15).
     */
    val serviceHeartbeatMin: Int = 15,
    val deadTrackerMovingMin: Int = 30,
    val deadTrackerStationaryMin: Int = 60,
    val wakeLockMs: Long = 20_000,
    /**
     * How long the `PARTIAL_WAKE_LOCK` is held. See [WakeLockPolicy]; [wakeLockMs] is the
     * duration either way, and `0` there still disables the lock whatever this says.
     *
     * Defaults to [WakeLockPolicy.PER_FIX], which is a **behaviour change** from the
     * continuous hold that shipped before it. The continuous hold worked and was also one
     * of the reasons MIUI/HyperOS killed the app holding it; see [WakeLockPolicy.CONTINUOUS]
     * to restore it.
     */
    val wakeLockPolicy: WakeLockPolicy = WakeLockPolicy.PER_FIX,
    val notificationTitle: String = "Tracking active",
    val notificationText: String = "Recording your location",
    val notificationChannelId: String = "trackit_tracking",
    val notificationChannelName: String = "Location tracking",
    val notificationSmallIconResName: String? = null,
    /**
     * Post a "tap to resume" notification when the OS refuses to start the foreground
     * service from the background (`FGS_START_REFUSED`) with a session still open.
     *
     * On API 31+ that refusal is the normal state after an OEM kill, and every automatic
     * revival path the SDK owns — the restore worker, the backstop, an inexact heartbeat
     * alarm — is itself a background start, so each one is refused the same way. Without
     * this the session stays open and unrecorded until the user happens to open the app;
     * field logs show 41-minute holes on MIUI after a "OneKeyClean".
     *
     * A tap on a notification is on the platform's allowlist for starting a foreground
     * service, so the tap resumes capture directly — it starts the service, it does not
     * open the host app, and it does not open a new session. Removed as soon as the
     * service is back by any route, and when the session ends.
     *
     * Needs `POST_NOTIFICATIONS` on API 33+, the same as the ongoing notification; without
     * it the post is skipped silently and recovery falls back to the slower paths.
     */
    val showRecoveryNotification: Boolean = true,
    val recoveryNotificationTitle: String = "Tracking paused",
    val recoveryNotificationText: String = "Tap to resume location tracking",
    /**
     * Separate from [notificationChannelId] on purpose: the ongoing notification's channel
     * is `IMPORTANCE_LOW` so it stays quiet, and a prompt that needs a tap has to be seen.
     */
    val recoveryNotificationChannelId: String = "trackit_recovery",
    val recoveryNotificationChannelName: String = "Tracking alerts",
    /**
     * Turn the ongoing notification into a warning while battery saver is cutting location
     * with the screen off, with a button that opens the Battery Saver settings page.
     *
     * Battery saver on many ROMs, Samsung's among them, switches GPS off whenever the screen
     * is off. No app can opt out: the bypass is a system-only permission. The fused provider
     * is left with Wi-Fi and cell positions, the accuracy gates reject them, and the map
     * draws one straight line from the last GPS fix to the next one taken with the screen on.
     * A Samsung export from 2026-12-16 had battery saver on all day: 30 "no movement" pushes
     * over the ten hours the screen was on 20 % of the time, none over the three hours it
     * was on 94 %. Only the user can switch it off, and this notification is the one piece
     * of SDK surface they read.
     *
     * Shown while `ProviderState.locationPowerSaveMode` is `GPS_DISABLED_WHEN_SCREEN_OFF`,
     * `ALL_DISABLED_WHEN_SCREEN_OFF` or `THROTTLE_REQUESTS_WHEN_SCREEN_OFF`, and removed as
     * soon as it is not. Not for `FOREGROUND_ONLY`, which leaves a running foreground
     * service alone, nor `UNKNOWN`, where the platform cannot say what battery saver does.
     *
     * [notificationTitle] stays. [batterySaverWarningText] takes the description, ahead of
     * the upload status line when both apply, and a tap on the body or on the
     * [batterySaverActionLabel] button opens Battery Saver's settings page (the Settings
     * root on a device without one). The channel is still [notificationChannelId]'s
     * `IMPORTANCE_LOW`: the warning never sounds or pops up, it is there when the user
     * pulls the shade.
     */
    val showBatterySaverWarning: Boolean = true,
    /** The description line while the battery-saver warning is up. */
    val batterySaverWarningText: String =
        "Battery Saver is limiting location while the screen is off. Turn it off to record your full route.",
    /** The button on the battery-saver warning. It opens the settings page; it cannot switch anything itself. */
    val batterySaverActionLabel: String = "Turn off Battery Saver",
    /**
     * Replace [notificationText] with a live upload-queue status while tracking:
     * `unsynced 42 · last upload 21m ago`.
     *
     * **Defaults off, and should stay off in a shipping app.** It is a diagnostic. The
     * ongoing notification is the one piece of SDK surface a real user reads, and
     * "unsynced 42" means nothing to them while meaning something alarming.
     *
     * What it is *for* is the one test that cannot be run from inside the app: kill the
     * host, take the device offline, wait, bring connectivity back, and confirm the queue
     * drains — all without launching anything, because launching the app is itself a
     * trigger and would invalidate the test. The notification is the only readout that
     * survives that, and it needs no debugger, no adb, and no server-side check.
     *
     * Refreshed on the [watchdogIntervalMs] tick, so the number lags reality by up to that
     * long. A count that has not moved for one tick has not necessarily stalled.
     *
     * **Layered onto the host's notification, never replacing it.** [notificationTitle]
     * stays put in both states; the diagnostic occupies the subtitle
     * ([syncNotificationSubText]) and the description ([syncNotificationText]) and nothing
     * else. A user glancing at the shade must still see which app is holding the foreground
     * service.
     */
    val showSyncStatusInNotification: Boolean = false,
    /**
     * The **subtitle** shown beside [notificationTitle] while the upload status is on
     * screen, or `null` for no subtitle.
     *
     * **This never replaces [notificationTitle].** The sync status is a diagnostic layered
     * onto the host's ongoing notification, not a notification of its own. Overriding the
     * title took away the only line naming the app that is holding the foreground service,
     * so a user glancing at the shade saw a debug readout where their app's identity
     * belongs. Title, subtitle and description are three slots: the host owns the first,
     * this owns the second while a status line is showing, and [syncNotificationText] owns
     * the third.
     *
     * Null by default, so a host that turns the diagnostic on without choosing wording gets
     * the status line and no subtitle — which is the honest rendering of "nothing was said
     * about this slot".
     *
     * Ignored entirely unless [showSyncStatusInNotification] is on.
     */
    val syncNotificationSubText: String? = null,
    /**
     * The upload-status line, with two placeholders substituted at post time:
     *
     * | Token | Becomes |
     * |---|---|
     * | `{pending}` | rows queued and not yet uploaded, e.g. `42` |
     * | `{age}` | how long since the last confirmed upload, e.g. `21m ago`, or `never` |
     *
     * An unknown `{token}` is left alone rather than blanked, so a typo shows up on the
     * notification as itself instead of silently vanishing.
     *
     * Both tokens are optional and may appear in any order — `"{pending} to upload"` is a
     * perfectly good template. Including neither is allowed and gives a static string,
     * which is a reasonable choice for a shipping app that wants to say "syncing" without
     * putting a number in front of a user.
     *
     * Ignored entirely unless [showSyncStatusInNotification] is on.
     */
    val syncNotificationText: String = "unsynced {pending} · last upload {age}",
    /**
     * How often an open session reports where the battery went, minutes. `0` disables it.
     *
     * Each report is a [com.field360.tracker.domain.model.TrackerEvent.PowerReported]
     * covering the window since the previous one: battery level and drain, how long the
     * screen was on, and what the SDK itself spent — fixes, wake-lock time, one-shots,
     * remote wakes, the cadence tier. It exists because "the app drains 10 % an hour" is
     * unanswerable from points alone: a battery percentage is the whole device, and the
     * one number that separates the SDK's share from the user's is screen-on time.
     *
     * Carried by `fieldtrack-sync`'s log channel at `INFO`, so it rides the scheduled log
     * upload and never causes one. Emitted from the supervision loop, so on a device that
     * sleeps between fixes a window can run past this — the report states its own length.
     */
    val powerReportIntervalMin: Int = 15,
)

@Serializable
public data class PersistenceConfig(
    val maxDaysToPersist: Int = 7,
    val maxRecords: Int = 0,
    val persistRawFixes: Boolean = false,
    val rawRingCapacity: Int = 5_000,
    /**
     * Store every judged fix in point form in `raw_points`, accepted or not.
     *
     * Off by default: it is one wide row per fix, which on a 12 s cadence is real write
     * amplification for a host that never queries it. On when you need to ask why a
     * point is missing rather than why a point is wrong.
     */
    val persistRawPoints: Boolean = false,
    /**
     * Rows of `raw_points` kept **per session**, not across the database.
     *
     * A global cap would let one long session evict every earlier session's rows, and
     * the comparison that explains a bad session is usually the good one before it.
     */
    val rawPointRingCapacity: Int = 20_000,
    val persistDecisions: Boolean = true,
    val decisionRetentionDays: Int = 3,
    val decisionMaxRows: Int = 50_000,
)

public enum class TrackingMode {
    /** Stream at 60 s always; the filter does all thinning. Highest fidelity and battery. */
    CONTINUOUS,

    /**
     * Stream while moving with adaptive cadence; while parked, slow to
     * [GeolocationConfig.stationaryIntervalMs] and let the filter keep only the heartbeat.
     */
    ADAPTIVE,

    /** Location fully off while stationary. Lowest battery, coarsest stop timing. */
    MOTION_ONLY,
}

public enum class DesiredAccuracy { HIGH, BALANCED, LOW }

/**
 * How long the SDK holds a `PARTIAL_WAKE_LOCK` while a session is open.
 *
 * A location-typed foreground service keeps the *process* alive but does not keep the *CPU*
 * awake, so without a lock the ingest coroutine, the motion tick and the health loop all
 * stall between fixes on a device that sleeps aggressively. The question this answers is
 * how much of that to buy, given that the buying is itself visible to the OEM power
 * managers deciding what to kill.
 */
public enum class WakeLockPolicy {
    /**
     * No wake lock. Equivalent to `wakeLockMs = 0`, and the honest choice for a host whose
     * cadence is slow enough that Doze deferral does not matter.
     */
    NONE,

    /**
     * **Default.** Take the lock on each delivered fix and let the timeout release it.
     *
     * Holds the CPU exactly where the work is — long enough to run the acceptance pipeline
     * and write the row — and lets the device sleep in between. At the 60 s default cadence
     * with the 20 s default hold that is roughly a third of the wall clock, falling further
     * as the tier slows.
     *
     * The hold is `wakeLockMs` or a third of the cadence tier that produced the fix,
     * whichever is shorter (never under two seconds). Without that cap a 20 s hold re-armed
     * by every fix of a 12 s vehicular tier, a 4 s turn burst or a host's 15 s base interval
     * never lapsed at all, and `PER_FIX` was [CONTINUOUS] under another name. One-shot and
     * backstop fixes belong to no tier and keep the full `wakeLockMs`.
     *
     * What it gives up: `HealthLoop` and the motion tick run on coroutine timers, not
     * alarms, so between fixes they can drift late by however long the device stays down.
     * That is survivable because the recovery paths that must not drift are not timers —
     * the heartbeat is an `AlarmManager` chain and the backstop is a periodic job.
     */
    PER_FIX,

    /**
     * Hold the lock for the whole session, re-armed at half [ServiceConfig.wakeLockMs].
     *
     * The behaviour that shipped before the policy existed. It keeps every timed loop on
     * its stated cadence, and it is also the setting most likely to get the host app killed
     * by an OEM power manager and flagged for excessive wakeups in Play Console — a
     * sustained partial wake lock is among the loudest signals either one reads. Choose it
     * when supervision cadence genuinely matters more than that, and expect the battery
     * line in the review.
     */
    CONTINUOUS,
}

/**
 * Which hardware the fixes come from.
 *
 * [FUSED] is the default and the right answer for almost every host: Play Services blends
 * GNSS, Wi-Fi, cell and the device's own sensors, and gets a first fix indoors where a
 * bare GNSS request gets nothing for minutes. The others exist because "fused" is
 * a black box, and some hosts have a reason to open it — a survey app that must never
 * record a Wi-Fi centroid, a low-power app that wants only what other apps already paid
 * for, or a device with no Play Services at all.
 *
 * Every value but [FUSED] goes through `android.location.LocationManager` and therefore
 * **works with no Play Services installed**. On such a device [FUSED] falls back to one of
 * them by itself; see [GeolocationConfig.providerFallback] (EC-19).
 */
public enum class LocationProviderType {
    /** Play Services fused provider. Blends every source; best time-to-first-fix. */
    FUSED,

    /**
     * `LocationManager.FUSED_PROVIDER` — Android's own blend, without Play Services.
     *
     * Exists from Android 12 (API 31); below that this value uses GNSS. It combines GNSS
     * with Wi-Fi and cell where the manufacturer supplies a network location service, and is
     * GNSS alone where not.
     */
    PLATFORM_FUSED,

    /**
     * `LocationManager.GPS_PROVIDER` — GNSS only.
     *
     * Every fix is satellite-derived, so nothing that reaches the pipeline is a Wi-Fi
     * teleport by construction. The cost is real and should be expected: no fix at all
     * indoors, in a car park or in a tunnel, cold starts of 30-60 s, and materially more
     * battery than fused at the same interval, because there is no cached fix to hand back.
     */
    GPS_ONLY,

    /**
     * `LocationManager.NETWORK_PROVIDER` — Wi-Fi and cell centroids only.
     *
     * Coarse (20-2000 m) and cheap. Needs an accuracy ceiling to match; a GNSS-calibrated
     * ceiling rejects every fix this provider can produce, and `validate()` refuses that
     * combination rather than let it present as an empty track.
     */
    NETWORK_ONLY,

    /**
     * `LocationManager.PASSIVE_PROVIDER` — fixes other apps requested, for free.
     *
     * Costs no additional power and requests nothing of its own, which is also its
     * limitation: cadence, provider and accuracy are all whatever some other app asked
     * for, and on a device where nothing else is tracking it delivers nothing at all.
     * Every cadence tier is inert here, so [GeolocationConfig.navigationMode] is refused.
     */
    PASSIVE,
}

/**
 * The accuracy meter: how good a fix must be before it earns a stored point.
 *
 * This is a ceiling on the reported error radius, applied to fixes claimed to be **moving**
 * — the one unconditional bound in the acceptance pipeline. Every other accuracy limit in
 * the engine is conditional on a motion class that the fix's own displacement helps decide,
 * which is circular: a 66 m positioning error computes as ~14 m/s, ~14 m/s reads as
 * vehicular, and vehicular carries the loosest ceiling there is. That circle is how a field
 * capture stored a 153 m spike and a 173° reversal inside an ordinary city drive (EC-139).
 *
 * Stationary fixes are deliberately **not** governed by this. They are handled by the anchor
 * and wobble defences, which treat a poor fix as something to freeze against rather than
 * something to plot — tightening this to fix stationary drift would be tuning down the wrong
 * stage (spec §8.1, §8.3).
 *
 * ```kotlin
 * TrackerConfig.builder().accuracyProfile(AccuracyProfile.STRICT).build()
 * TrackerConfig.builder().maxAccuracyMeters(35f).build()   // implies CUSTOM
 * ```
 */
@Serializable
public data class AccuracyConfig(
    val profile: AccuracyProfile = AccuracyProfile.BALANCED,
    /** Required by [AccuracyProfile.CUSTOM], ignored — and rejected — by every other profile. */
    val maxAccuracyMeters: Float? = null,
    /** Overrides the profile's post-gap re-anchor bar. `null` keeps it (EC-140). */
    val recoveryTrustMeters: Float? = null,
) {

    /** The effective moving ceiling, metres. */
    public val maxAccuracyM: Float
        get() = when (profile) {
            AccuracyProfile.STRICT -> STRICT_MAX_M
            AccuracyProfile.BALANCED -> BALANCED_MAX_M
            AccuracyProfile.RELAXED -> RELAXED_MAX_M
            AccuracyProfile.CUSTOM -> maxAccuracyMeters ?: BALANCED_MAX_M
        }

    /**
     * The effective post-gap re-anchor bar, metres — always at or below [maxAccuracyM].
     *
     * A separate and stricter number because it answers a different question. The first fix
     * after a signal blackout is the least corroborated fix of the session and the most
     * consequential, since every later fix is judged from wherever it lands. This bar decides
     * whether one uncorroborated fix may move the anchor; [maxAccuracyM] decides whether a
     * fix inside an already-tracked run is usable at all.
     */
    public val recoveryTrustM: Float
        get() = (
            recoveryTrustMeters ?: when (profile) {
                AccuracyProfile.STRICT -> STRICT_RECOVERY_M
                AccuracyProfile.BALANCED -> BALANCED_RECOVERY_M
                AccuracyProfile.RELAXED -> RELAXED_RECOVERY_M
                AccuracyProfile.CUSTOM -> BALANCED_RECOVERY_M
            }
            ).coerceAtMost(maxAccuracyM)

    internal fun validate(): List<String> = buildList {
        if (profile == AccuracyProfile.CUSTOM) {
            val custom = maxAccuracyMeters
            if (custom == null) {
                add("geolocation.accuracy.maxAccuracyMeters is required with AccuracyProfile.CUSTOM")
            } else if (custom.isNaN() || custom !in MIN_CUSTOM_M..MAX_CUSTOM_M) {
                add(
                    "geolocation.accuracy.maxAccuracyMeters ($custom) must be in " +
                        "$MIN_CUSTOM_M..$MAX_CUSTOM_M m",
                )
            }
        } else if (maxAccuracyMeters != null) {
            // Silently ignoring it is the failure this whole API exists to remove: the host
            // sets a number, nothing changes, and nothing says why.
            add(
                "geolocation.accuracy.maxAccuracyMeters only applies with AccuracyProfile.CUSTOM " +
                    "(profile is $profile)",
            )
        }

        recoveryTrustMeters?.let {
            if (it.isNaN() || it <= 0f) add("geolocation.accuracy.recoveryTrustMeters must be > 0")
        }
    }

    public companion object {
        /**
         * Urban-canyon strict. Below the ~25 m at which a fused fix stops being GNSS-led,
         * so what survives is satellite-quality or nothing.
         */
        public const val STRICT_MAX_M: Float = 20f

        /**
         * The engine default, and set from field data rather than taste: on the reference
         * drive the clean sections ran at 4-8 m and never exceeded 19.4 m at p90, while
         * every direction reversal in it sat above 20 m.
         */
        public const val BALANCED_MAX_M: Float = 30f

        /** For indoor, network-assisted or coverage-first work where a coarse point beats none. */
        public const val RELAXED_MAX_M: Float = 60f

        public const val STRICT_RECOVERY_M: Float = 15f
        public const val BALANCED_RECOVERY_M: Float = 25f
        public const val RELAXED_RECOVERY_M: Float = 40f

        /** Under 5 m nothing consumer-grade qualifies; over 500 m the ceiling is not a filter. */
        internal const val MIN_CUSTOM_M = 5f
        internal const val MAX_CUSTOM_M = 500f
    }
}

/**
 * Device-integrity policy — the second security layer, beside the license gate.
 *
 * **Release-only by construction.** Every probe is skipped and every policy ignored when
 * the host app is debuggable, exactly as the license gate is waived there. Development,
 * emulators and instrumentation runs are therefore unaffected without anyone having to
 * remember to turn something off — and, more importantly, without a "turn it off" switch
 * that could survive into a release build.
 *
 * Each policy is [IntegrityPolicy.WARN] or [IntegrityPolicy.BLOCK]; `WARN` still reports
 * the finding, stamps it on every point and uploads it. Blocking is a product decision
 * with a real cost — a false positive stops a field worker's tracking — so only the two
 * signals that have no innocent explanation block by default.
 *
 * @property accessibility Default [IntegrityPolicy.WARN], deliberately. Accessibility
 *   services are also how blind and motor-impaired users operate a phone; blocking on
 *   them by default would lock those users out of the host app entirely. System services
 *   never raise a finding, and [accessibilityAllowlist] covers the rest.
 * @property clock Default [IntegrityPolicy.WARN]. A traveller crossing time zones with a
 *   briefly stale clock is not an attacker.
 * @property accessibilityAllowlist Package names that never raise
 *   [com.field360.tracker.integrity.IntegritySignal.ACCESSIBILITY_SERVICE_ACTIVE].
 *   Packages installed as part of the
 *   system image are always allowed and need no entry here.
 * @property maxClockSkewMs Tolerated `|GNSS UTC − system clock|`. GNSS time comes from
 *   the satellite signal and cannot be set from the Settings app, which makes it the one
 *   trusted reference the SDK has offline.
 * @property recheckIntervalMs Re-evaluation cadence inside the health loop while a session
 *   is open. `0` disables periodic re-checks; `ready()` and `start()` still evaluate.
 */
@Serializable
public data class SecurityConfig(
    val enabled: Boolean = true,
    val accessibility: IntegrityPolicy = IntegrityPolicy.WARN,
    val developerMode: IntegrityPolicy = IntegrityPolicy.WARN,
    val hooking: IntegrityPolicy = IntegrityPolicy.BLOCK,
    val clock: IntegrityPolicy = IntegrityPolicy.WARN,
    val mockLocation: IntegrityPolicy = IntegrityPolicy.BLOCK,
    val accessibilityAllowlist: Set<String> = emptySet(),
    val maxClockSkewMs: Long = DEFAULT_MAX_CLOCK_SKEW_MS,
    val recheckIntervalMs: Long = DEFAULT_RECHECK_INTERVAL_MS,
) {
    internal fun validate(): List<String> = buildList {
        if (maxClockSkewMs < 0) add("security.maxClockSkewMs must be >= 0")
        if (recheckIntervalMs != 0L && recheckIntervalMs < MIN_RECHECK_INTERVAL_MS) {
            add(
                "security.recheckIntervalMs must be 0 (disabled) or >= $MIN_RECHECK_INTERVAL_MS ms — " +
                    "a tighter loop probes /proc on the service thread for no added signal",
            )
        }
    }

    public companion object {
        /** Two minutes. Wide enough for NTP drift and a slow GNSS lock, narrow enough to catch backdating. */
        public const val DEFAULT_MAX_CLOCK_SKEW_MS: Long = 120_000

        /** Fifteen minutes, matching the cadence at which a health loop can act without cost. */
        public const val DEFAULT_RECHECK_INTERVAL_MS: Long = 15 * 60_000

        internal const val MIN_RECHECK_INTERVAL_MS = 60_000L
    }
}

/** Named points on the accuracy meter. See [AccuracyConfig] for what each one governs. */
public enum class AccuracyProfile {
    /** 20 m moving ceiling, 15 m re-anchor bar. Sparser track, no zigzag. */
    STRICT,

    /** 30 m / 25 m — the engine's shipped defaults. */
    BALANCED,

    /** 60 m / 40 m. More points, visible wander in poor conditions. */
    RELAXED,

    /** Whatever [AccuracyConfig.maxAccuracyMeters] says. */
    CUSTOM,
}
