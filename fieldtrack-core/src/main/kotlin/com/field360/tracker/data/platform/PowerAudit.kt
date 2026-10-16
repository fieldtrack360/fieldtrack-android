package com.field360.tracker.data.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.field360.tracker.domain.model.BatteryInfo
import com.field360.tracker.domain.model.PowerReport
import com.field360.tracker.domain.model.PowerSource
import com.field360.traker.geo.model.MotionState
import com.field360.traker.geo.port.Clock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Builds the [PowerReport] windows: the device's battery and screen on one side, what the
 * SDK asked the hardware for on the other — see `ServiceConfig.powerReportIntervalMin`.
 *
 * Passive by construction. It counts what other components already do, reads the battery
 * once per window, and listens for screen and plug broadcasts, which are delivered to a
 * process the user's own screen tap has already woken. Nothing here holds a lock, schedules
 * a wakeup or touches the network: an instrument that moved the reading it exists to take
 * would be worse than none.
 *
 * Session-scoped through `HealthLoop`, which starts it with the supervision loop and stops
 * it with the service. The counters are plain atomics so the capture path can bump them
 * from any thread without contending with the report.
 */
internal class PowerAudit(
    private val context: Context,
    private val battery: BatteryMonitor,
    private val clock: Clock,
    /** `WakeLockController.takeHeldMs` — held time since its previous call. */
    private val wakeLockHeldMs: () -> Long,
    private val cadenceMs: () -> Long?,
    private val parkedTier: () -> Boolean,
    private val motionState: () -> MotionState,
    private val powerSave: () -> Boolean,
) {

    private val fixes = AtomicInteger()
    private val oneShots = AtomicInteger()
    private val remoteWakes = AtomicInteger()
    private val remoteWakeSkips = AtomicInteger()

    /** Guards every field below; written from the main thread's receiver and the loop. */
    private val lock = Any()
    private var started = false
    private var windowStartNanos = 0L
    private var startPercent: Int? = null
    private var startChargeUah: Long? = null
    private var plugged = false
    private var screenOnSinceNanos: Long? = null
    private var screenOnNanos = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val now = clock.elapsedRealtimeNanos()
            synchronized(lock) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> if (screenOnSinceNanos == null) screenOnSinceNanos = now
                    Intent.ACTION_SCREEN_OFF -> screenOnSinceNanos?.let {
                        screenOnNanos += now - it
                        screenOnSinceNanos = null
                    }
                    Intent.ACTION_POWER_CONNECTED -> plugged = true
                }
            }
        }
    }

    fun onFixDelivered() {
        fixes.incrementAndGet()
    }

    fun onOneShot() {
        oneShots.incrementAndGet()
    }

    fun onRemoteWake(oneShotSkipped: Boolean) {
        remoteWakes.incrementAndGet()
        if (oneShotSkipped) remoteWakeSkips.incrementAndGet()
    }

    /**
     * Opens the first window. Idempotent: `HealthLoop` starts on every service start
     * command, and a restart of the loop is not a new window.
     */
    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }

        // System broadcasts only, which is why no export flag is passed — the same footing
        // `BatteryMonitor` registers on. SCREEN_ON/OFF reach only a runtime receiver, so
        // there is no manifest alternative.
        runCatching {
            context.registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                },
            )
        }

        val info = battery.refresh()
        val chargeUah = chargeCounterUah(info.percent)
        val interactive = runCatching {
            context.getSystemService(PowerManager::class.java)?.isInteractive
        }.getOrNull() == true
        // Whatever the counters and the wake-lock clock gathered before a session existed
        // belongs to no window.
        wakeLockHeldMs()
        resetCounters()

        synchronized(lock) {
            val now = clock.elapsedRealtimeNanos()
            screenOnNanos = 0L
            screenOnSinceNanos = if (interactive) now else null
            openWindow(now, info, chargeUah)
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!started) return
            started = false
        }
        runCatching { context.unregisterReceiver(receiver) }
    }

    /**
     * Closes the current window and opens the next, if [intervalMin] has elapsed since it
     * opened; `null` otherwise, when stopped, and when the report is switched off.
     */
    fun reportIfDue(intervalMin: Int): PowerReport? {
        if (intervalMin <= 0) return null
        synchronized(lock) {
            if (!started) return null
            val openForNanos = clock.elapsedRealtimeNanos() - windowStartNanos
            if (openForNanos < intervalMin * NANOS_PER_MINUTE) return null
        }

        // Outside the lock: a binder call each, and the receiver must not wait on them.
        val info = battery.refresh()
        val chargeUah = chargeCounterUah(info.percent)
        val heldMs = wakeLockHeldMs()

        return synchronized(lock) {
            val now = clock.elapsedRealtimeNanos()
            val windowMs = (now - windowStartNanos) / NANOS_PER_MS
            val pluggedInWindow = plugged || isOnPower(info)

            val screenMs = (screenOnNanos + (screenOnSinceNanos?.let { now - it } ?: 0L)) / NANOS_PER_MS
            screenOnNanos = 0L
            if (screenOnSinceNanos != null) screenOnSinceNanos = now

            val measurable = !pluggedInWindow && windowMs >= MIN_DRAIN_WINDOW_MS
            val percentDrop = if (measurable) {
                startPercent?.let { from -> info.percent?.let { to -> from - to } }?.takeIf { it >= 0 }
            } else {
                null
            }
            val drainMa = if (measurable) drainMa(startChargeUah, chargeUah, windowMs) else null

            val report = PowerReport(
                windowMs = windowMs,
                batteryPercent = info.percent,
                batteryPercentDrop = percentDrop,
                drainMa = drainMa,
                drainPercentPerHour = drainPercentPerHour(drainMa, chargeUah, info.percent, percentDrop, windowMs),
                pluggedDuringWindow = pluggedInWindow,
                screenOnMs = screenMs,
                powerSaveMode = powerSave(),
                fixesDelivered = fixes.getAndSet(0),
                wakeLockHeldMs = heldMs,
                oneShotFixes = oneShots.getAndSet(0),
                remoteWakes = remoteWakes.getAndSet(0),
                remoteWakeOneShotsSkipped = remoteWakeSkips.getAndSet(0),
                cadenceMs = cadenceMs(),
                parkedTier = parkedTier(),
                motionState = motionState(),
            )
            openWindow(now, info, chargeUah)
            report
        }
    }

    /** Caller holds [lock]. */
    private fun openWindow(nowNanos: Long, info: BatteryInfo, chargeUah: Long?) {
        windowStartNanos = nowNanos
        startPercent = info.percent
        startChargeUah = chargeUah
        plugged = isOnPower(info)
    }

    private fun resetCounters() {
        fixes.set(0)
        oneShots.set(0)
        remoteWakes.set(0)
        remoteWakeSkips.set(0)
    }

    /**
     * `BATTERY_PROPERTY_CHARGE_COUNTER`, µAh, or `null` where it cannot be trusted.
     *
     * Unsupported devices return `Int.MIN_VALUE` or `0`, and a few report mAh under the µAh
     * name — a thousandfold error that would read as a phone drawing almost nothing. The
     * level is the cross-check: the counter divided by the level is the full capacity it
     * implies, and anything outside a phone's plausible range is discarded.
     */
    private fun chargeCounterUah(percent: Int?): Long? {
        val level = percent?.takeIf { it > 0 } ?: return null
        val counter = runCatching {
            context.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        }.getOrNull()?.toLong()?.takeIf { it > 0L } ?: return null
        return counter.takeIf { fullCapacityUah(it, level) in PLAUSIBLE_CAPACITY_UAH }
    }

    private fun drainMa(startUah: Long?, endUah: Long?, windowMs: Long): Int? {
        val from = startUah ?: return null
        val to = endUah ?: return null
        val usedUah = from - to
        // A counter that rose with nothing plugged in is recalibrating, not charging.
        if (usedUah < 0L) return null
        return (usedUah * MS_PER_HOUR / UAH_PER_MAH / windowMs).toInt()
    }

    private fun drainPercentPerHour(
        drainMa: Int?,
        chargeUah: Long?,
        percent: Int?,
        percentDrop: Int?,
        windowMs: Long,
    ): Float? {
        if (drainMa != null && chargeUah != null && percent != null && percent > 0) {
            val fullMah = fullCapacityUah(chargeUah, percent) / UAH_PER_MAH.toFloat()
            return drainMa / fullMah * PERCENT
        }
        val drop = percentDrop ?: return null
        return drop * MS_PER_HOUR.toFloat() / windowMs
    }

    private fun fullCapacityUah(chargeUah: Long, percent: Int): Long = chargeUah * PERCENT.toLong() / percent

    private fun isOnPower(info: BatteryInfo): Boolean =
        info.isCharging == true || info.powerSource !in OFF_POWER

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val NANOS_PER_MINUTE = 60_000_000_000L
        const val MS_PER_HOUR = 3_600_000L
        const val UAH_PER_MAH = 1_000L
        const val PERCENT = 100f

        /** Below this a level drop or a counter delta is mostly rounding. */
        const val MIN_DRAIN_WINDOW_MS = 5 * 60_000L

        /** 500 mAh to 30 Ah — every phone and tablet, and nothing a unit error produces. */
        val PLAUSIBLE_CAPACITY_UAH = 500_000L..30_000_000L

        val OFF_POWER = setOf(PowerSource.NONE, PowerSource.UNKNOWN)
    }
}
