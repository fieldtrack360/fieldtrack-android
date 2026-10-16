package com.field360.tracker.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import com.field360.tracker.ServiceConfig
import com.field360.tracker.di.TrackerGraph
import com.field360.tracker.domain.model.TrackerEvent

/**
 * The one revival path the platform cannot refuse: asking the user.
 *
 * ### The gap this closes
 *
 * After an OEM kill on API 31+ the app is not eligible to start a foreground service from
 * the background, and every automatic path the SDK has — [ServiceRestorer] and the
 * `RestoreWorker` behind it, `BackstopWorker`, an inexact [ServiceHeartbeat] alarm — is a
 * background start. Each is refused exactly like the first, so the counted retries run out
 * and the session stays open with nothing recording it until the user opens the app on
 * their own. On a MIUI device after "OneKeyClean" the field logs show that taking 41
 * minutes, with `FGS_START_REFUSED` as the only trace.
 *
 * ### Why a notification, and why it starts the service directly
 *
 * A user tapping a notification is on the API 31+ allowlist for starting a foreground
 * service, so the tap's [PendingIntent.getForegroundService] is a legal start where every
 * retry before it was not. It targets [TrackingService] with
 * [TrackingService.ACTION_RESUME] — the same command a sticky restart reconstructs — rather
 * than the host's launcher activity. Opening the app would hand the decision back to host
 * code, and a host that calls `start()` on launch opens a *new* session over the one being
 * recovered; resuming the service keeps the open session and its id.
 *
 * ### Lifetime
 *
 * Posted on any refusal ([TrackingService.start] and `promoteToForeground` both report
 * here), removed by a successful promotion from any route — so a heartbeat or FCM wake
 * that gets through first also clears it — and by `SessionTeardown`. Posting is
 * idempotent: one fixed id, replaced in place.
 *
 * **A swipe is final for the session.** The notification's delete intent reaches
 * [RecoveryDismissedReceiver], which records the dismissal on disk — the process that posted
 * this is usually dead by the time the user looks at it — and every later refusal in the
 * same session skips the post. The slower automatic paths keep running. Cleared by
 * [cancel] with `clearDismissal` at session teardown, so the next session prompts again.
 *
 * Never throws. A missing `POST_NOTIFICATIONS` grant or a blocked channel makes the post a
 * no-op, which degrades to exactly the behaviour before this existed.
 */
internal object RecoveryNotification {

    fun show(context: Context, config: ServiceConfig) {
        if (!config.showRecoveryNotification || !config.foregroundService) return
        val appContext = context.applicationContext
        if (isDismissed(appContext)) return
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return

        val posted = runCatching {
            // Re-created on every post, like the ongoing channel: a user-deleted channel
            // would otherwise make this invisible (EC-76). DEFAULT, not HIGH — it needs to
            // be seen in the shade, not to interrupt with a heads-up.
            manager.createNotificationChannel(
                NotificationChannel(
                    config.recoveryNotificationChannelId,
                    config.recoveryNotificationChannelName,
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )

            val resume = PendingIntent.getForegroundService(
                appContext,
                REQUEST_CODE,
                Intent(appContext, TrackingService::class.java)
                    .setAction(TrackingService.ACTION_RESUME),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notification = NotificationCompat.Builder(
                appContext,
                config.recoveryNotificationChannelId,
            )
                .setContentTitle(config.recoveryNotificationTitle)
                .setContentText(config.recoveryNotificationText)
                .setSmallIcon(resolveSmallIcon(appContext, config.notificationSmallIconResName))
                .setContentIntent(resume)
                // Fires on a swipe or "clear all" only — not on the auto-cancel after a tap,
                // and not on our own [cancel] — which is exactly the set that means "no".
                .setDeleteIntent(dismissed(appContext))
                // Not ongoing: a user who dismisses it has made a choice, and the slower
                // automatic paths are still running behind it.
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build()

            manager.notify(NOTIFICATION_ID, notification)
        }.isSuccess

        if (posted) {
            TrackerGraph.get(appContext).events.tryEmit(
                TrackerEvent.Diagnostic(
                    "foreground service start refused; posted tap-to-resume notification",
                ),
            )
        }
    }

    /**
     * @param clearDismissal true at session teardown only. A promotion that removes the
     *   prompt mid-session must not forget the user's swipe, or the next refusal in the
     *   same session would bring it straight back.
     */
    fun cancel(context: Context, clearDismissal: Boolean = false) {
        val appContext = context.applicationContext
        runCatching {
            appContext.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
        if (clearDismissal) setDismissed(appContext, false)
    }

    internal fun setDismissed(context: Context, value: Boolean) {
        runCatching {
            // commit, not apply: the receiver that writes `true` runs in a process the OS
            // may reclaim the moment onReceive returns.
            prefs(context).edit(commit = true) { putBoolean(KEY_DISMISSED, value) }
        }
    }

    private fun isDismissed(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(KEY_DISMISSED, false) }.getOrDefault(false)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun dismissed(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, RecoveryDismissedReceiver::class.java).setAction(ACTION_DISMISSED),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun resolveSmallIcon(context: Context, resName: String?): Int =
        resName?.takeIf { it.isNotBlank() }?.let { resolveHostIcon(context, it) }
            ?: TrackingService.DEFAULT_SMALL_ICON

    /** Next to [TrackingService.NOTIFICATION_ID] (8_301) and the heartbeat's 8_302. */
    internal const val NOTIFICATION_ID = 8_303
    private const val REQUEST_CODE = 8_303

    internal const val ACTION_DISMISSED = "com.field360.tracker.RECOVERY_DISMISSED"
    private const val PREFERENCES_NAME = "fieldtrack_recovery_notification"
    private const val KEY_DISMISSED = "dismissed"
}

/** Records a swipe on the tap-to-resume prompt; see [RecoveryNotification]. */
public class RecoveryDismissedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RecoveryNotification.ACTION_DISMISSED) return
        RecoveryNotification.setDismissed(context, true)
    }
}
