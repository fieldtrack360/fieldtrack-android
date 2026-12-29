package com.field360.traker.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.field360.traker.sync.internal.resumeSyncInBackground

/**
 * Where `fieldtrack-core` tells this module that it resumed a session on its own.
 *
 * After Android kills the app and the tracking service comes back, core is recording again
 * but nothing has called `TrackerSync.configure()`, so nothing uploads. Core cannot call
 * this module: it does not depend on it. A manifest receiver, not exported and addressed by
 * package, is the one way to reach code whose class core cannot name and R8 may rename.
 */
internal class SyncReviveReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESUME_SYNC) return
        resumeSyncInBackground(context.applicationContext, goAsync())
    }

    internal companion object {
        /** Sent by core's `SyncScheduler`. The same literal is in this module's manifest. */
        const val ACTION_RESUME_SYNC = "com.field360.tracker.action.RESUME_SYNC"
    }
}
