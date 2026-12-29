package com.field360.tracker.work

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.RestrictTo
import androidx.work.Configuration
import androidx.work.WorkManager

/**
 * The one place the SDK takes a `WorkManager` handle.
 *
 * ### Why this is not just `WorkManager.getInstance`
 *
 * `WorkManager` ships a `ContentProvider` — `androidx.startup.InitializationProvider`
 * hosting `WorkManagerInitializer` — which the platform runs during `Application` attach,
 * *before* `Application.onCreate`, on **every cold start of the process**. It constructs
 * the executors, the schedulers, the constraint trackers and the `WorkDatabase` object.
 * None of that is free, and all of it is loaded and run on the main thread.
 *
 * That cost lands in the worst possible window. `TrackingService` is a
 * `startForegroundService()` target, and the platform's ~10 second start-foreground
 * deadline opens at the *call*, not at `onStartCommand` — so on a sticky restart, a boot
 * start or an OEM revival, every ContentProvider in the merged manifest runs inside the
 * window before the service is even constructed. Overrun is
 * `ForegroundServiceDidNotStartInTimeException`, a fatal crash the SDK cannot catch; see
 * `TrackingService.reportPromotionLatency`.
 *
 * A host can delete that provider from its manifest (INTEGRATION-GUIDE.md §1.7), which moves
 * WorkManager's initialisation off the cold start and onto first use. **Its `Application`
 * must then implement `Configuration.Provider`.** `WorkManager.getInstance` throws when
 * nothing has initialised it, and not every caller is this SDK: to run a scheduled job in a
 * dead process, Android starts WorkManager's own `SystemJobService`, whose `onCreate` asks
 * for the instance and lets that exception end the process.
 *
 * Earlier versions of the guide said the interface was not needed, because [get] initialises
 * WorkManager for the SDK's own calls. It does, and the job service does not wait for one.
 * [initialiseIfAbandoned] is what protects a host that followed that advice.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public object WorkManagerAccess {

    /**
     * Set once this object has driven a successful [WorkManager.initialize].
     *
     * Guards against the second caller re-entering [initialiseOnce] and paying for a
     * `runCatching` over a call that is now guaranteed to throw. It is *not* the
     * correctness barrier — `WorkManager.initialize` is itself synchronized and idempotent
     * in the only way that matters (the second call throws rather than replacing the
     * instance) — which is why the read outside the lock is safe.
     */
    @Volatile
    private var selfInitialised: Boolean = false

    /**
     * @return the process's `WorkManager`, initialising it first if nothing else has.
     *
     * Throws exactly what `WorkManager.getInstance` throws today when initialisation is
     * genuinely impossible, rather than swallowing it into a null: every call site in the
     * SDK already decides for itself whether a failed enqueue is fatal (`HealthLoop`
     * wraps its read, `ServiceRestorer`'s callers let it propagate to the worker), and
     * changing that contract here would silently disarm those decisions.
     */
    public fun get(context: Context): WorkManager {
        val app = context.applicationContext
        return try {
            // The ordinary path in a host that kept the provider, and the path taken after
            // the first SDK call in a host that did not. `getInstance` also handles an
            // `Application` that implements `Configuration.Provider` on its own, so a host
            // that took the documented AndroidX route never reaches the catch either.
            WorkManager.getInstance(app)
        } catch (e: IllegalStateException) {
            initialiseOnce(app)
            WorkManager.getInstance(app)
        }
    }

    /**
     * Initialises WorkManager for a host that removed its initialiser and did not implement
     * `Configuration.Provider`.
     *
     * Posted to the front of the main queue, and the position is the point. Called from
     * `Application.onCreate`, this runs as soon as that method returns: after the host had
     * every chance to initialise WorkManager itself, and before Android creates the job
     * service that would crash without it. Those creations are already queued behind us.
     *
     * Does nothing for a host that kept the initialiser or implements the interface.
     */
    internal fun initialiseIfAbandoned(context: Context, onInitialised: () -> Unit) {
        val app = context.applicationContext
        if (app is Configuration.Provider || WorkManager.isInitialized()) return
        Handler(Looper.getMainLooper()).postAtFrontOfQueue {
            if (!WorkManager.isInitialized()) {
                initialiseOnce(app)
                if (WorkManager.isInitialized()) onInitialised()
            }
        }
    }

    /**
     * Installs the default configuration — byte for byte what `WorkManagerInitializer`
     * would have installed at process attach, just later and off the critical path.
     *
     * The `runCatching` is for the race, not for failure: two SDK threads can reach the
     * catch above at the same moment (a worker enqueueing while the health loop reads),
     * and the loser gets `IllegalStateException("WorkManager is already initialized")`.
     * That loss is a success — the handle it wanted now exists — so it is dropped here and
     * the caller re-reads it through `getInstance`.
     */
    private fun initialiseOnce(app: Context) {
        if (selfInitialised) return
        synchronized(this) {
            if (selfInitialised) return
            runCatching { WorkManager.initialize(app, Configuration.Builder().build()) }
            selfInitialised = true
        }
    }
}
