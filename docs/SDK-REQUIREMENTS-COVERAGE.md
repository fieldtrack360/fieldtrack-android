# FieldTrack SDK: requirement coverage

How the FieldTrack Android SDK meets each requirement, the advantages and disadvantages of each approach, and what to build where a requirement is not met yet.

**Status key:** ✅ Supported today · ⚠️ Supported with gaps · ❌ Not available yet

| # | Requirement | Status |
|---|---|---|
| 1 | Background location tracking | ✅ |
| 2 | Battery optimization during tracking | ✅ |
| 3 | Motion detection | ✅ |
| 4 | Stationary vs moving detection | ✅ |
| 5 | Screen locked / sleeping | ✅ (some OEM limits) |
| 6 | App swiped away | ✅ (some OEM limits) |
| 7 | Device reboot recovery | ✅ |
| 8 | Offline location storage | ⚠️ |
| 9 | Automatic synchronization | ✅ |
| 10 | React Native SDK | ❌ |
| 11 | React Native 0.87 compatibility | ⚠️ Not verified |
| 12 | Location data sent directly to client infrastructure | ✅ (small hardening items) |

---

## 1. Background location tracking ✅

**How it works**

- Tracking runs inside a **foreground service** with `foregroundServiceType="location"` (`TrackingService`). Android treats this as user-visible work and does not apply the background location limits to it.
- The service is declared with `stopWithTask="false"`, so it stays alive when the app UI is closed.
- Location comes from the Google Play Services fused provider by default (`LocationProviderType.FUSED`). `GPS_ONLY` and `NETWORK_ONLY` are available for devices without Play Services.
- Capture, filtering and storage all run natively inside the service. Tracking does not depend on the app's UI or JavaScript layer being alive.
- Several recovery layers bring tracking back if the OS interrupts it:
  - **Health loop and watchdog** inside the service (every 2 min / 1 min). They detect a dead tracker or a silent location stream.
  - **StreamStallGuard** re-registers a location request that stops delivering while the device is moving, with 2 → 4 → 8 → 15 min backoff.
  - **AlarmManager heartbeat** using `setAndAllowWhileIdle`, which fires through Doze. It uses exact timing if the host declares `SCHEDULE_EXACT_ALARM`.
  - **WorkManager backstop** every 15 min, plus a restore worker.
  - **PipelineResumeGuard / RemoteWake** restart capture when the service is running but capture is not.
- `PermissionManager` drives the full permission ladder: foreground location, then "Allow all the time" (background), notifications and physical activity.

**Advantages**

- Android explicitly permits location work in a location foreground service, so this approach keeps working as Android tightens background rules.
- Tracking is independent of the UI. Closing screens or losing the JS runtime does not stop capture.
- Independent recovery layers mean most interruptions heal within minutes without user action.
- Works on devices without Google Play Services through `GPS_ONLY` / `NETWORK_ONLY`.
- Every failure has a named error or diagnostic event (`FGS_START_REFUSED`, `TRACKER_DEAD`, `CaptureSuspended`…), so gaps can be explained afterwards.

**Disadvantages**

- Android requires a **persistent notification** for the whole time tracking runs.
- "Allow all the time" location needs a Google Play background-location declaration and review, and some users refuse the permission.
- OEM battery managers (Xiaomi, OPPO, Vivo, Huawei, Samsung) can still kill the service. The user has to change settings; the SDK can only guide them.
- A **force stop** by the user cannot be recovered until the app is opened again.

**What the host app must do**

- Request every permission in the ladder. Without "Allow all the time", tracking cannot recover after the OS kills it.
- Keep `service.foregroundService = true` (the default).
- Show an OEM setup screen using `PermissionManager.oemBackgroundSettingsIntent()` and `batteryOptimizationSettingsIntent()`.

---

## 2. Battery optimization during tracking ✅

**How it works**

- **Adaptive cadence** (`TrackingMode.ADAPTIVE`, the default) changes the GPS request rate to match what the device is doing:

  | Tier | Interval | When |
  |---|---|---|
  | Parked | 5 min (`stationaryIntervalMs`) | Device stationary for `stopTimeoutMin` |
  | Base | 60 s (`intervalMs`) | Walking / slow movement |
  | Vehicular | 12 s (`vehicularIntervalMs`) | Vehicle speed detected |
  | Turn burst | 4 s (`turnBurstIntervalMs`) | Actively turning (gives accurate corners) |
  | Navigation | 1 s | Only when the host opts in with `navigationMode` |

- `TrackingMode.MOTION_ONLY` turns GPS off completely while stationary, for the lowest battery use.
- **Zero-power wake:** the significant-motion hardware sensor wakes tracking from the stationary state without polling GPS.
- The **gyroscope** is opened only at vehicle speed and released within a minute of stopping.
- **Wake locks are capped** at one third of the current cadence interval (minimum 2 s), so the CPU is not held awake between fixes.
- On the parked tier, the fastest-interval floor equals the parked interval. Location requests from other apps therefore cannot pull the SDK into high-frequency fixes.
- The **heartbeat** (every 15 min) only keeps the filter warm and stores nothing. A device parked for two hours produces one point.
- **Uploads are batched** (100 points per request) and can be limited to Wi-Fi only or gzip-compressed.
- **Battery Saver awareness:** the SDK reads `PowerManager.locationPowerSaveMode`. When Battery Saver throttles GPS with the screen off, the tracking notification shows a warning and a button that opens Battery Saver settings.
- **Power reporting:** a `TrackerEvent.PowerReported` event every 15 min reports battery drop, charge current, screen-on time and the SDK's own resource use, so real drain can be measured in the field.

**Advantages**

- GPS is used heavily only while it is needed: during drives and turns. Parked devices cost very little.
- The hardware significant-motion sensor detects trip start without polling GPS.
- Wake-lock caps and the parked-tier floor stop the CPU and other apps from silently draining battery.
- Battery use is **measurable** per device through `PowerReported`, not guessed.
- Every tier is configurable, so battery against route detail can be tuned per use case.

**Disadvantages**

- Slower cadences mean coarser data. With a 60 s base interval, short walks have fewer points, and the 5 min parked tier delays the first point of a new trip.
- `MOTION_ONLY` has the coarsest stop and start timing.
- Long drives in the 12 s vehicular tier with frequent turn bursts use noticeably more battery than walking or parked time.
- Actual drain varies by device model, GPS chip and signal conditions. The SDK cannot guarantee a fixed % per hour.
- The Battery Saver warning can only inform the user; it cannot switch Battery Saver off.

**Suggestions**

- Run a pilot on the target device models and collect `PowerReported` data to agree a battery budget (for example, % per hour of tracking).
- If battery matters more than route detail, use `MOTION_ONLY` or raise `vehicularIntervalMs`.

---

## 3. Motion detection ✅

**How it works**

- `MotionController` combines several inputs:
  - **Google Activity Recognition** transitions (`IN_VEHICLE`, `ON_BICYCLE`, `WALKING`, `STILL`…), accepted at ≥ 75 % confidence.
  - **Significant-motion sensor:** a permission-free hardware trigger for "device started moving".
  - **Step counter / detector:** confirms walking, including indoors.
  - **Accelerometer:** rejects fake "movement" caused by GPS drift when the device is not physically moving.
  - **Gyroscope:** predicts turns before GPS heading changes.
  - **GPS speed and displacement** as the final signal.
- The SDK checks the device's sensors on start (`getSensors()` → `MotionQuality`):
  - `FULL`: normal behaviour.
  - `DEGRADED`: some sensors missing; the stop timeout is widened.
  - `POOR`: motion gating is not trustworthy, so the SDK forces `CONTINUOUS` mode and reports `MOTION_DETECTION_DEGRADED`.
- Without the `ACTIVITY_RECOGNITION` permission, the SDK falls back to speed and displacement only.
- The host receives `TrackerEvent.MotionChange`. Every uploaded point carries `detected_activity_type` and `detected_activity_start_time`.

**Advantages**

- Several independent signals cross-check each other, so one bad signal (for example a GPS jump) does not flip the motion state.
- Keeps working without the Activity Recognition permission or Play Services, with reduced precision.
- Adapts automatically to the sensors each device has, instead of failing silently on budget phones.
- The activity type travels with every point, which helps reporting (walking vs driving).

**Disadvantages**

- The best results need Play Services **and** the physical-activity permission, which is one more prompt for the user.
- Budget phones without a gyroscope or significant-motion sensor fall to `DEGRADED` or `POOR`. That means slower trip-start detection or, for `POOR`, continuous GPS and more battery use.
- Since Android 9, sensors stop delivering to an app whose foreground service has died, so motion detection pauses until the service recovers.
- Activity Recognition can lag by several seconds and occasionally misclassifies, for example slow traffic as walking.

---

## 4. Stationary vs moving detection ✅

**How it works**

- A motion state machine moves through `MOVING` → `STOP_PENDING` → `STATIONARY`.
- **Stop:** no movement beyond `stationaryRadiusM` (150 m) for `stopTimeoutMin` (5 min) → `STATIONARY`.
- **While stationary:**
  - A 150 m **stationary geofence** is registered around the parked position.
  - The GPS stream drops to the parked tier (5 min), or turns off in `MOTION_ONLY`.
  - The significant-motion sensor stays armed.
- **Start moving:** a geofence exit, significant motion or an Activity Recognition transition switches the state to `MOVING` and restores the faster cadence.
- **Drift protection:** GPS points that "move" while the device is still are rejected. The checks use step corroboration and an accelerometer veto, plus optional `suppressWhileStationary`.
- The vehicular tier lapses automatically after the device stays inside the stationary radius for `stopTimeoutMin`, for example a vehicle parked with the engine idling.
- Each point carries the movement status in `activity_status` in the upload payload.

**Configurable:** `stopTimeoutMin`, `stationaryRadiusM`, `motionTriggerDelayMs`, `heartbeatIntervalSec`.

**Advantages**

- Parked periods produce clean data: no clusters of jittering points around a stop.
- The geofence and significant-motion sensor wake tracking without polling GPS, which saves battery while parked.
- Stop and start events give clear visit and trip boundaries for reports.
- Thresholds can be tuned per use case (for example a short timeout for delivery stops).

**Disadvantages**

- A stop is confirmed only after `stopTimeoutMin` (5 min by default), so recorded stop times lag the real stop.
- Movement inside the 150 m radius (for example moving between buildings on one campus) may not register until the device leaves the radius.
- The stationary geofence needs Play Services. It also shares Android's limit of 100 geofences per app with any geofences the host app registers.
- On devices without a significant-motion sensor and without Play Services, the next trip may be noticed only by the 15 min backstop, which delays the first points of that trip.

---

## 5. Screen locked / sleeping ✅ (some OEM limits)

**How it works**

- A location foreground service keeps receiving fixes in Doze. Each fix is processed under a short partial wake lock.
- The heartbeat alarm uses `setAndAllowWhileIdle`, which wakes the device through Doze about every 9 min, or on exact timing when `SCHEDULE_EXACT_ALARM` is granted.
- StreamStallGuard detects when the OS silently stops delivering fixes with the screen off and re-registers the request.
- **Battery Saver with screen off:** on Samsung, OPPO and others, Battery Saver can switch GPS off while the screen is locked. The SDK detects this (`LocationPowerSaveMode`), shows a warning in the notification and links to Battery Saver settings.

**Advantages**

- Tracking continues through Doze with no user interaction.
- Silent provider stalls are detected and repaired automatically rather than leaving straight-line gaps.
- When Battery Saver restricts GPS, the user is told why and given a one-tap path to fix it.

**Disadvantages**

- When Battery Saver turns GPS off with the screen off, only low-accuracy network fixes arrive, and many are rejected. The SDK cannot override this.
- On Android 14+ the exact-alarm permission is denied by default, so recovery after a kill is slower unless the user grants it.
- OEM battery managers (Xiaomi, OPPO, Vivo, Samsung "Deep sleeping apps") need the app to be exempted by the user. See `docs/DEVICE-TRACKING-FAILURE-MATRIX.md` §2 for the menu path on each OEM.

**What the host app must do**

- Ask for the battery-optimization exemption (`batteryOptimizationSettingsIntent()`).
- Declare `SCHEDULE_EXACT_ALARM` if the Play listing qualifies, for faster recovery.
- Show `PermissionManager.backgroundRestrictions()` status on a settings screen.

---

## 6. App swiped away ✅ (some OEM limits)

**How it works**

- `service.stopOnTerminate = false` by default. Swiping the app away does **not** end tracking.
- `stopWithTask="false"` keeps the foreground service running on stock Android, Pixel and most Samsung devices.
- On ROMs that kill the process on swipe (MIUI, ColorOS, Funtouch, EMUI), `TrackingService.onTaskRemoved` moves the heartbeat alarm up to about 5 s. The service then restarts and `ResumeCaptureUseCase` resumes the **same session**.
- When Android 12+ refuses a background service start, the SDK posts a **"Tap to resume"** notification (`showRecoveryNotification`). Tapping it restarts tracking in the same session.

**Advantages**

- Safe default: a swipe never silently ends tracking.
- The same session continues after a restart, so one working day is not split into several sessions.
- On stock Android there is no gap at all.
- The tap-to-resume notification gives the user a one-tap recovery when Android blocks automatic restart.

**Disadvantages**

- On aggressive OEM ROMs there is a gap of seconds to minutes while the process restarts. The gap is longer if exact alarms are not allowed.
- **Force stop** (App info → Force stop, or "Active apps → Stop" on Android 13+) cancels everything until the user opens the app again. No app can recover from this. The SDK reports `SessionInterrupted` on the next launch so the host can prompt the user to resume.
- Some OEMs need the user to lock the app in Recents, which depends on user cooperation.

**What the host app must do**

- On Xiaomi, OPPO, Vivo and Huawei, ask the user to **lock the app in Recents** and enable **Autostart**.
- Handle `SessionInterrupted` with a "resume tracking" prompt.

---

## 7. Device reboot recovery ✅

**How it works**

- `BootReceiver` listens for `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` (app update).
- With `service.startOnBoot = true` (the default), the open session resumes automatically after a reboot or app update. No user action is needed.
- Filter state and clock guards carry across the reboot, so the first points after boot are validated correctly.

**Advantages**

- Fully automatic. The user does not need to open the app after a reboot.
- App updates are covered the same way, so a Play Store update during a shift does not end tracking.
- The session continues instead of starting a new one.

**Disadvantages**

- Resume happens only after the user **first unlocks** the device, because storage is file-based encrypted until then.
- On Xiaomi, OPPO, Vivo and Huawei, the boot broadcast is blocked unless **Autostart** is enabled for the app.
- No points are recorded while the device is off or still booting.

**Optional enhancement**

- Mark the boot receiver `directBootAware` and listen for `LOCKED_BOOT_COMPLETED`, buffering fixes in device-protected storage until unlock. This only helps devices that stay locked for a long time after a reboot, and it adds complexity.

---

## 8. Offline location storage ⚠️

**How it works**

- Every accepted point is written to a local **Room (SQLite) database** (`TrackerDatabase`) first. `fieldtrack-core` contains no upload code at all.
- Points stay in the database until the sync module receives a 2xx response for them, so tracking works with no network for any length of time.
- Retention is configurable with `PersistenceConfig`: `maxDaysToPersist` (default 7 days) and `maxRecords`. `PruneWorker` cleans up old data.
- A full disk is reported as `TrackerEvent.Error(STORAGE_FULL)`.

**Advantages**

- Offline-first: no network is needed to track, and nothing is lost while the device has no signal.
- An app that does not need uploads gets a fully local SDK with no network code linked.
- Points survive app kills and reboots because they are on disk, not in memory.
- Retention and row caps keep storage use bounded.

**Disadvantages**

- **Pruning ignores upload status.** `prune()` deletes points older than `maxDaysToPersist` from *closed* sessions whether or not they were uploaded. A device offline for more than 7 days can lose points that were never synced.
- **The database is not encrypted at rest.** It sits in the app's private storage, which protects it on a non-rooted device, but the SQLite file itself is plain. Upload credentials are already stored encrypted.
- "Clear data" or uninstall deletes points that were never uploaded.
- Long offline periods grow the database. Optional debug layers (`persistRawFixes`, `persistRawPoints`) add a lot of extra writes when enabled.

**Suggestions**

- Change the prune query to skip rows still in the upload queue. Interim workaround: set `maxDaysToPersist` above the longest expected offline period, or `0` for no expiry.
- Add an optional encrypted database: SQLCipher through Room's `SupportFactory`, with the key held in Android Keystore.

---

## 9. Automatic synchronization ✅

**How it works** (module `fieldtrack-sync`)

- `autoSync = true` uploads points automatically as they arrive, in batches of `batchSize` (default 100, maximum 1000).
- Uploads run through **WorkManager** with a network constraint, so they survive app kills and reboots and resume when connectivity returns.
- **Retry:** failed batches stay queued and retry with linear backoff (30 s base). A server `Retry-After` header is honoured.
- Options: `requiresUnmeteredNetwork` (Wi-Fi only), `gzipRequestBody`, custom timeouts, and manual `syncNow()` / `requestSync()`.
- Monitoring: `pendingCount()` and the `SyncEvent.HttpResponse` stream report every upload result.
- **Server response contract:**
  - `2xx`: batch marked as synced.
  - `401`: credentials expired. The SDK stops tracking and clears the queue, so one user's data never uploads under the next user's login.
  - `403`: uploads pause, rows are kept and tracking continues. Calling `configure()` with a valid credential resumes uploads.
  - Any other status: retried.
- **Diagnostic logs** upload on a separate channel (`/v1/logs/batch`) to the same host as the points (`syncLogs = true`). They explain tracking gaps after the fact.

**Advantages**

- No sync code needed in the app: uploads start, retry and resume on their own.
- WorkManager keeps uploads going across app kills, reboots and network changes.
- Batching and optional gzip reduce requests, data use and battery.
- Clear status contract (2xx / 401 / 403 / other), with `Retry-After` support so the server can control load.
- A custom `SyncTransport` lets the app reuse its own HTTP client and payload format.
- The diagnostic log channel explains *why* a track has a gap, not just *that* it has one.

**Disadvantages**

- **A 401 is destructive:** tracking stops and unsynced points are deleted. An access token that expires mid-shift ends tracking and loses that device's pending data.
- Not real-time. In Doze, WorkManager waits for maintenance windows, so uploads can arrive minutes late.
- The default wire format is fixed. A different payload shape needs a custom transport.
- Only `POST`, `PUT` and `PATCH` are supported.
- gzip is off by default because the server must accept gzip-encoded request bodies.
- The backend must implement the points and logs endpoints and the status contract.

**What the backend must do**

- Implement the points endpoint (`POST`, JSON, format in README §14.5) and the 2xx / 401 / 403 semantics above.
- Rotate tokens **before** expiry by calling `TrackerSync.configure()` with new headers. A 401 during a shift ends tracking on that device.

---

## 10. React Native SDK ❌

**Current state**

- FieldTrack is a native Android library (Kotlin, with Java interop). There is no React Native package today.
- `docs/PLAN.md` plans a `fieldtrack-bridge` module and an npm package (`@devstree/react-native-traker`), but neither has been built.
- A React Native app can already add the Android AAR through Gradle and write its own native module, but that puts the bridge work on the app team.

**Suggestion: build `fieldtrack-bridge` as a thin transport over the existing engine**

- **Architecture**
  - Build a **TurboModule** (React Native New Architecture, Codegen spec in TypeScript). Recent React Native versions run on the New Architecture only.
  - Keep all tracking in native code. JavaScript only sends commands and receives events, so tracking keeps working when the JS runtime is dead and no "headless JS" task is needed.
  - Android only. The iOS side returns an `UNSUPPORTED_PLATFORM` error.
- **JS API surface** (maps 1:1 to `Tracker` and `TrackerSync`)
  - `ready(config)`: a JSON config mapped to `TrackerConfig.builder()`.
  - `start()`, `stop()`, `getState()`, `getCurrentLocation()`, `getPoints(query)`.
  - Permission helpers: `PermissionManager` intents launched from `currentActivity`, with results returned as promises.
  - `configureSync(config)`, `syncNow()`, `pendingCount()`.
  - Events: `Tracker.events` / `TrackerSync.events` collected in a module-scoped coroutine and emitted through the Codegen `EventEmitter` (`onLocation`, `onMotionChange`, `onError`, `onSync`, …).
- **Packaging**
  - Publish to npm with the same version as the Android artifacts (enforced by a build check). Ship TypeScript types.
  - Add an optional **Expo config plugin** for the manifest and permissions.
  - Add a sample React Native app to CI that builds and runs a smoke test on each release.
- **Suggested phases**
  1. Core control: ready, start, stop, state, events.
  2. Permission and OEM setup helpers.
  3. Sync configuration and data queries.
  4. Expo plugin, documentation, sample app.

**Advantages of this approach**

- One native engine: Kotlin apps and React Native apps get identical tracking behaviour and fixes.
- Tracking does not depend on the JS runtime, so a killed or reloaded JS context cannot stop capture.
- No headless JS tasks, so there is less to break.
- TypeScript types and a Codegen spec catch API misuse at build time.

**Disadvantages of this approach**

- **Android only.** There is no iOS support, so a cross-platform app still needs another solution on iOS.
- One more package to build, version-lock, test and release with every SDK version.
- New Architecture only, so apps still on the old bridge cannot use it without upgrading.
- Until it is built, each React Native app has to write and maintain its own native module.

---

## 11. React Native SDK compatibility with RN 0.87 ⚠️ Not verified

**Current state**

- The SDK is built and documented against the **React Native 0.81 baseline**: AGP 8.11, Kotlin 2.1.20, compileSdk/targetSdk 36, **minSdk 26**, Java 11 bytecode.
- A known React Native conflict is already fixed. React Native ships `okhttp-urlconnection` 4.x while the SDK uses OkHttp 5, and the SDK now publishes a dependency constraint that aligns them.

**What changes in RN 0.87** (released 11 Aug 2026; confirm details against the official release notes)

- **AGP 9** is required, Kotlin 2.0+ (bundled 2.2.0), and New Architecture only.
- React Native's default `minSdk` is 24, but the SDK needs **26**. The host app must raise `minSdkVersion` to 26.
- A third-party summary reports a compileSdk 37 bump. Not confirmed.

**Advantages (current SDK in an RN 0.87 app)**

- No Hilt, annotation processor or Gradle plugin is needed, so the SDK drops into a React Native `MainApplication` without changes.
- Java 11 bytecode and Kotlin 2.0+ metadata are compatible with RN 0.87's Kotlin 2.2 toolchain.
- The main known React Native conflict (OkHttp 4 vs 5) is already handled by a published constraint.

**Disadvantages / risks**

- Using the AAR from an **AGP 9** host has not been built or tested.
- minSdk 26 is above React Native's default of 24, so the app drops support for Android 7.x devices.
- Kotlin metadata: the SDK is compiled with Kotlin 2.1.20 and read by a Kotlin 2.2 host. This is expected to work but has not been tested.
- If React Native's Gradle plugin forces OkHttp versions, the app must align the OkHttp family itself: `implementation(platform("com.squareup.okhttp3:okhttp-bom:5.1.0"))`.
- R8 consumer rules have not been checked in a release build of an RN 0.87 app.

**Suggestions**

- Create a React Native 0.87 sample host (`npx @react-native-community/cli init` at 0.87) that consumes the SDK AAR. Build **debug and release** in CI.
- Run the device smoke suite on it: start, screen-off drive, swipe-away, reboot, offline period then sync.
- Optionally move the SDK's own toolchain to AGP 9 and Kotlin 2.2 once the 0.87 host passes.
- Publish a compatibility table (RN version → tested SDK version) in `INTEGRATION-GUIDE.md`.

---

## 12. Location data sent directly to client infrastructure ✅ (small hardening items)

**How it works**

- `fieldtrack-core` **never sends location anywhere**. Points stay on the device until the optional `fieldtrack-sync` module uploads them.
- `fieldtrack-sync` sends batches **directly from the device to the URL the client configures**. There is no FieldTrack relay or vendor server in between.

  ```kotlin
  TrackerSync.getInstance(context).configure(
      SyncConfig.builder()
          .baseUrl("https://<client-host>")
          .path("v1/location/batch")
          .header("Authorization", "Bearer $token")
          .build()
  )
  ```

- **HTTPS is enforced.** `http://` is rejected unless `allowCleartext` is set, which is meant for local development only.
- Headers carrying credentials are never exposed back through the API, and they are stored encrypted on the device.
- **Custom transport** (`SyncTransport`): the client can supply its own OkHttp client. That allows certificate pinning, mTLS, a corporate proxy, custom auth, payload remapping or payload encryption. With a custom transport the SDK's own HTTP stack is not used.
- **Diagnostic logs** go to the same client host by default. They can be pointed elsewhere with `configureLogs()` or turned off with `syncLogs(false)`.

**The only call to the vendor**

- License verification (`POST /verify` on the FieldTrack licence server, set by `FIELDTRACK_LICENSE_URL`).
- It sends **only** the package name, SDK type/version and the licence access key. It sends **no location and no user data**.
- It fails open: when the server is unreachable, tracking continues.

**Advantages**

- Full data ownership: location goes from the device straight to the client's servers, with no vendor relay.
- Easier compliance and data-residency answers, because the client chooses where the data is hosted.
- HTTPS by default, encrypted credential storage, and credentials never exposed through the API.
- The custom transport supports the client's own security stack (pinning, mTLS, proxy, payload encryption).
- Diagnostic logs stay on the client's infrastructure too.

**Disadvantages**

- The client must build and run the backend: points endpoint, logs endpoint, authentication, storage and any dashboard.
- The licence check still contacts a vendor domain, which may need a firewall or security approval.
- There is no built-in certificate pinning. It requires writing a custom transport.
- Token rotation is the client's responsibility, and a 401 stops tracking (see §9).
- There is no built-in payload encryption beyond TLS.

**Suggestions (hardening)**

- **Licence call:** offer a build with an on-prem licence URL, or an offline signed licence (the Ed25519 signed verdict already exists), so the device never contacts a vendor domain.
- **Built-in certificate pinning:** add a `SyncConfig.certificatePins(...)` option so pinning does not require a custom transport.
- **Encrypted local database** (see §8) so data is protected both at rest and in transit.
- **Data residency:** host the points and log endpoints in the region the client's data rules require. Confirm this in the integration checklist.
- Share the backend contract (`docs/SYNC-BACKEND-AND-DASHBOARD.md`, `docs/APP-LOG-API.md`) so the client can build both endpoints on their side.

---

## Summary of recommended work

| Priority | Item | Requirement |
|---|---|---|
| High | Build the React Native bridge (TurboModule plus npm package) | 10 |
| High | Verify on an RN 0.87 / AGP 9 sample host in CI | 11 |
| High | Make pruning skip unsynced points | 8 |
| High | Make a 401 keep unsynced points, or give a clear token-refresh path | 9 |
| Medium | Optional encrypted database (SQLCipher plus Keystore) | 8, 12 |
| Medium | On-prem or offline licence option | 12 |
| Medium | Built-in certificate pinning option in `SyncConfig` | 12 |
| Low | Direct-boot (`LOCKED_BOOT_COMPLETED`) capture before first unlock | 7 |
| Process | Battery pilot on target device models using `PowerReported` | 2 |
