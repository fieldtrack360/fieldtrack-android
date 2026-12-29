package com.field360.tracker.permission

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * The OEM's own "let this app run in the background" screen — Autostart on MIUI, Startup
 * manager on ColorOS, Background startup on Funtouch, and so on.
 *
 * Exists because field logs show the kills that cost the most track are not Android's:
 * OPPO `o-kill`, MIUI `OneKeyClean` and vivo `LOW_MEMORY` all take the process down with
 * the foreground service running (`importance=125`), every few minutes, on devices that
 * are exempt from battery optimisation and in the EXEMPTED standby bucket. The only
 * remedy is a toggle that lives in the OEM's security app, which no platform intent
 * reaches.
 *
 * None of these activities is public API. Each is resolved before it is returned, and
 * one that is missing, not exported, or guarded by a permission this app does not hold is
 * skipped, so an OEM update that moves a screen yields the next candidate or `null`. The
 * permission check matters on ColorOS, where some builds guard the startup list with
 * `OPPO_COMPONENT_SAFE`: it resolves as exported and then throws `SecurityException` on
 * launch. A ROM can still refuse a launch in its own code, which no resolve can see, so
 * the public KDoc asks the host to catch. Every package below
 * is also listed under `<queries>` in the manifest, without which API 30+ hides it from
 * the resolve.
 */
internal object OemBackgroundSettings {

    fun intent(context: Context): Intent? {
        val pm = context.packageManager
        return candidates(Build.MANUFACTURER)
            .asSequence()
            .map { Intent().setComponent(it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            .firstOrNull { isLaunchable(context, pm, it) }
    }

    private fun isLaunchable(context: Context, pm: PackageManager, intent: Intent): Boolean = runCatching {
        val activity = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        val permission = activity?.permission
        activity?.exported == true &&
            (permission == null || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    }.getOrDefault(false)

    /** Most specific first; OEMs that share a ROM share a list. */
    private fun candidates(manufacturer: String): List<ComponentName> =
        when (manufacturer.lowercase()) {
            "xiaomi", "redmi", "poco" -> XIAOMI
            "oppo", "realme" -> COLOROS
            // OnePlus moved to ColorOS with OxygenOS 12; older builds keep their own.
            "oneplus" -> COLOROS + ONEPLUS
            "vivo", "iqoo" -> VIVO
            "samsung" -> SAMSUNG
            "huawei", "honor" -> HUAWEI
            "asus" -> ASUS
            "tecno", "infinix", "itel" -> TRANSSION
            else -> emptyList()
        }

    private fun c(pkg: String, cls: String) = ComponentName(pkg, cls)

    private val XIAOMI = listOf(
        c("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
    )

    /**
     * The `com.oplus` entries are the `com.coloros` screens under the namespace newer ROMs
     * moved to. Their class names are inferred, not confirmed on a device; a wrong one does
     * not resolve and is skipped. When none resolves the host falls back to the app's own
     * settings page, which is where ColorOS 12+ shows "Allow auto-launch".
     */
    private val COLOROS = listOf(
        c("com.oplus.safecenter", "com.oplus.safecenter.startupapp.view.StartupAppListActivity"),
        c("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
        c("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
        c("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
        c("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
        c("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
        c("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"),
    )

    private val ONEPLUS = listOf(
        c("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
    )

    private val VIVO = listOf(
        c("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
        c("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
        c("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
    )

    private val SAMSUNG = listOf(
        c("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
        c("com.samsung.android.sm_cn", "com.samsung.android.sm.ui.battery.BatteryActivity"),
    )

    private val HUAWEI = listOf(
        c("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        c("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
    )

    private val ASUS = listOf(
        c("com.asus.mobilemanager", "com.asus.mobilemanager.entry.FunctionActivity"),
    )

    /** Phone Master. From third-party integrations, not confirmed on a device. */
    private val TRANSSION = listOf(
        c("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"),
    )
}
