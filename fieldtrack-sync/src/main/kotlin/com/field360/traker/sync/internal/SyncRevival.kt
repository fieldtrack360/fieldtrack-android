package com.field360.traker.sync.internal

import android.content.BroadcastReceiver
import android.content.Context
import com.field360.tracker.Tracker
import com.field360.traker.sync.SyncQueue
import com.field360.traker.sync.TrackerSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Two coroutine bodies that belong to `TrackerSync` and `SyncReviveReceiver` but are written
 * here. A suspend lambda compiles to a class in the package that writes it, and in the
 * published API package R8 renames that class but cannot move it. See `LogWiring.kt`.
 */

/** Reads the saved config off the main thread, then lets the broadcast finish. */
internal fun resumeSyncInBackground(context: Context, pending: BroadcastReceiver.PendingResult) {
    CoroutineScope(Dispatchers.IO).launch {
        try {
            runCatching { TrackerSync.getInstance(context).resumeFromSavedConfig() }
        } finally {
            pending.finish()
        }
    }
}

/**
 * The destructive half of a `401`: end the session, then drop its unsent rows.
 *
 * Not cancellable. By now the config is already gone, so nothing would run this a second
 * time, and a caller's scope ending between the two steps would leave one user's positions
 * queued for the next login.
 */
internal suspend fun endSessionAndClearQueue(tracker: Tracker, queue: SyncQueue) {
    withContext(NonCancellable) {
        runCatching { tracker.stop() }
        queue.clearOnAuthExpiry()
    }
}
