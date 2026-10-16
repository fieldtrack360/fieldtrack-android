package com.field360.tracker.domain.model

import com.field360.traker.geo.model.MotionState

/**
 * Where the battery went over one window of an open session — see
 * `ServiceConfig.powerReportIntervalMin`.
 *
 * Two halves, and the report is only useful because it carries both. The **device** half —
 * level, drain, screen-on time — is the whole phone: every app, the display, the modem. The
 * **SDK** half is what this library itself asked the hardware for over the same window. A
 * complaint of "10 % an hour" reads very differently against forty minutes of screen time
 * than against none, and no stored point can tell those apart.
 *
 * Every device-side figure is nullable and `null` means "not measurable on this window", not
 * zero: the level is unknown, the charge counter is unsupported or reports in the wrong unit,
 * or the device was plugged in for part of the window and any drain figure would be fiction.
 *
 * @property windowMs how long this report covers, on the monotonic clock. Usually
 *   `powerReportIntervalMin`, longer on a device that slept through a supervision tick.
 * @property batteryPercent level at the end of the window.
 * @property batteryPercentDrop level lost over the window; `null` if the device was on
 *   power at any point in it.
 * @property drainMa average current drawn over the window, mA, from the battery's charge
 *   counter. Finer than [batteryPercentDrop] by two orders of magnitude where it exists.
 * @property drainPercentPerHour the window's drain as % of a full battery per hour — from
 *   the charge counter where it is usable, from [batteryPercentDrop] otherwise (coarse on a
 *   short window: 1 % in 15 minutes reads as 4 %/h).
 * @property pluggedDuringWindow the device was on external power at some point in the
 *   window. When true every drain figure is `null`.
 * @property screenOnMs how long the screen was on in the window — the single largest
 *   consumer on any phone, and the user's rather than the SDK's.
 * @property powerSaveMode battery saver was on at the end of the window.
 * @property fixesDelivered raw fixes the OS handed the SDK, stream and one-shot alike.
 * @property wakeLockHeldMs how long the SDK's partial wake lock kept the CPU up.
 * @property oneShotFixes forced high-accuracy fixes requested from the provider.
 * @property remoteWakes `Tracker.wake` calls received — normally one per server push.
 * @property remoteWakeOneShotsSkipped of [remoteWakes], how many found the stream already
 *   delivering and so asked the provider for nothing.
 * @property cadenceMs the stream's request interval at the end of the window; `null` with
 *   no stream registered (`MOTION_ONLY` while parked, or a capture outage).
 * @property parkedTier the request at the end of the window was the parked tier — see
 *   `GeolocationConfig.stationaryIntervalMs`.
 * @property motionState the motion state at the end of the window.
 */
public data class PowerReport(
    val windowMs: Long,
    val batteryPercent: Int?,
    val batteryPercentDrop: Int?,
    val drainMa: Int?,
    val drainPercentPerHour: Float?,
    val pluggedDuringWindow: Boolean,
    val screenOnMs: Long,
    val powerSaveMode: Boolean,
    val fixesDelivered: Int,
    val wakeLockHeldMs: Long,
    val oneShotFixes: Int,
    val remoteWakes: Int,
    val remoteWakeOneShotsSkipped: Int,
    val cadenceMs: Long?,
    val parkedTier: Boolean,
    val motionState: MotionState,
)
