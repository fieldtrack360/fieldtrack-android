package com.field360.tracker.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import com.field360.tracker.ServiceConfig
import com.field360.tracker.domain.model.LocationPowerSaveMode

/**
 * The battery-saver warning on the ongoing tracking notification; see
 * [ServiceConfig.showBatterySaverWarning].
 *
 * Not a notification of its own. A second notification would be one more thing to swipe
 * away, and a swipe would silence the only reason the track has gaps. The ongoing one
 * cannot be swiped while the service runs, and it is already where the user looks to see
 * whether tracking is on.
 */
internal object BatterySaverWarning {

    /**
     * Battery Saver's settings page, or the Settings root on a device that has none.
     *
     * An activity `PendingIntent`, not a broadcast or service that starts one: from API 31
     * a notification tap may not trampoline into an activity. The page is resolved against
     * the `<queries>` entry in the manifest, because an intent nothing answers would make
     * the button do nothing, and Settings itself is present on every device.
     */
    fun settingsIntent(context: Context): PendingIntent {
        val saver = Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
        val resolvable = runCatching {
            context.packageManager.resolveActivity(saver, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull() != null
        val target = if (resolvable) saver else Intent(Settings.ACTION_SETTINGS)
        return PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** One past [RecoveryNotification.NOTIFICATION_ID] (8_303). */
    private const val REQUEST_CODE = 8_304
}

/**
 * The ongoing notification's text slots for one state.
 *
 * @property warning whether the battery-saver warning is what [text] says; the caller adds
 *   the button, the tap target and the expanded text only then.
 */
internal data class OngoingNotificationContent(
    val text: String,
    val subText: String?,
    val warning: Boolean,
)

/**
 * What the ongoing notification says, in priority order: the battery-saver warning, then
 * the upload status line, then the host's own text. The title is never part of this; it is
 * always [ServiceConfig.notificationTitle].
 *
 * The warning outranks the status line because the status line is a diagnostic for a test
 * the developer is running, while the warning is the one thing a user can act on. The
 * subtitle belongs to the status line, so it goes with it.
 *
 * @param powerSaveMode the mode currently reported, or null when none applies. A mode that
 *   does not limit screen-off tracking, or a host that turned the warning off, gives the
 *   ordinary content.
 */
internal fun ongoingNotificationContent(
    config: ServiceConfig,
    statusLine: String?,
    powerSaveMode: LocationPowerSaveMode?,
): OngoingNotificationContent {
    if (config.showBatterySaverWarning && powerSaveMode?.limitsScreenOffTracking == true) {
        return OngoingNotificationContent(
            text = config.batterySaverWarningText,
            subText = null,
            warning = true,
        )
    }
    return OngoingNotificationContent(
        text = statusLine ?: config.notificationText,
        subText = statusLine?.let { config.syncNotificationSubText },
        warning = false,
    )
}
