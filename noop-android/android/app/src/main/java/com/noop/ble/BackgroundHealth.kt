package com.noop.ble

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Android background-survival helpers (#386). NOOP already runs a foreground service + exact alarms,
 * but aggressive OEM battery managers kill even those, so the reliable lever is a USER action:
 * whitelist NOOP from battery optimisation (and, on the worst vendors, enable auto-start). This
 * centralises the detection and the intents that fix it, so the Settings "Keep NOOP alive overnight"
 * row and the Test Centre diagnostics share ONE source of truth for the vendor set + exempt check.
 *
 * POPUP DISCIPLINE: nothing here ever fires a system dialog on its own. [batteryExemptionIntent] and
 * [oemAutostartIntent] only build Intents — the caller starts one exactly when the user taps, and the
 * row reflects live [isBatteryExempt] state so an already-exempt user is never prompted again.
 *
 * That row is a one-way PROMPT, not a setting, and it is gated on [isAggressiveVendor] — it appears
 * only on a ROM that actually kills background work, and only while [isBatteryExempt] is false.
 *
 * The shape is forced by the permission. Android lets an app ASK for the exemption and gives it no way
 * to hand the grant back, so a bidirectional control could never honour half its input: as a switch it
 * was reported broken ("I can enable it but can't disable it"), and as a "Manage"/"Allow" action it
 * read as the control having been taken away. Both readings were fair. A one-way grant gets a one-way
 * control — state the problem, offer the single action that works, then disappear once it is done, so
 * nothing on screen implies an off that does not exist. Revoking lives in Android's own battery
 * settings, and the Test Centre reports the exempt state for anyone diagnosing a lost night.
 *
 * The whitelist adds NO battery cost of its own: it removes a premature kill, it does not add work.
 * The real cost is the existing "Keep connected in the background" / "Continuous HRV" / "Overnight only"
 * toggles; this only makes the overnight work the user already enabled actually survive the night.
 */
object BackgroundHealth {

    /**
     * Manufacturers whose proprietary battery managers kill background work regardless of the AOSP
     * foreground-service contract (the dontkillmyapp.com set; Samsung's One UI puts unused apps to sleep, and
     * its "Never sleeping apps" deep link is `ui/device/SamsungBackgroundSettings`). ONE canonical list — [AndroidDiagnostics]
     * and the Settings toggle both read it here so the two can never drift. Pure.
     */
    val AGGRESSIVE_VENDORS: List<String> =
        listOf("xiaomi", "oppo", "vivo", "huawei", "oneplus", "realme", "meizu", "samsung")

    /** True when [manufacturer] is one whose ROM aggressively kills background apps. Pure + Context-free
     *  so it unit-tests without Robolectric. Defaults to this device's manufacturer. */
    fun isAggressiveVendor(manufacturer: String = Build.MANUFACTURER): Boolean {
        val m = manufacturer.lowercase()
        return AGGRESSIVE_VENDORS.any { m.contains(it) }
    }

    /** Standby buckets that ration background work (RARE 40, RESTRICTED 45). Pure. */
    fun isStandbyRationed(bucket: Int?): Boolean = bucket != null && bucket >= 40

    /** True when the user (or One UI) set this app to "Restricted" battery use. API 28+; false below. */
    fun isBackgroundRestricted(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 28 &&
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)
                ?.isBackgroundRestricted == true

    /** This app's App Standby bucket (10 active, 20 working set, 30 frequent, 40 rare, 45 restricted). Null below API 28. */
    fun standbyBucket(context: Context): Int? =
        if (Build.VERSION.SDK_INT < 28) null
        else runCatching {
            (context.getSystemService(Context.USAGE_STATS_SERVICE) as? android.app.usage.UsageStatsManager)
                ?.appStandbyBucket
        }.getOrNull()

    /** False when the phone's "Automatic date & time" is off; the strap clock is set from the phone clock. */
    fun isAutoTimeOn(context: Context): Boolean =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 1) != 0 }
            .getOrDefault(true)

    /**
     * B1-B3: every OS lever that rations goose in the background, read at once. Read-only, no permission, no
     * prompt; the Test Centre prints it and a Today/Settings banner can gate on [needsAttention].
     */
    data class Restrictions(
        val batteryExempt: Boolean,
        val backgroundRestricted: Boolean,
        val standbyBucket: Int?,
        val autoTimeOn: Boolean,
    ) {
        val needsAttention: Boolean get() = !batteryExempt || backgroundRestricted || isStandbyRationed(standbyBucket)

        val line: String get() =
            "exempt=$batteryExempt restricted=$backgroundRestricted bucket=${standbyBucket ?: "n/a"} autoTime=$autoTimeOn"
    }

    fun restrictions(context: Context): Restrictions = Restrictions(
        batteryExempt = isBatteryExempt(context),
        backgroundRestricted = isBackgroundRestricted(context),
        standbyBucket = standbyBucket(context),
        autoTimeOn = isAutoTimeOn(context),
    )

    /** True when NOOP is exempt from Doze / battery optimisation — the #1 predictor of overnight survival. */
    fun isBatteryExempt(context: Context): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true

    /**
     * The one-tap system dialog to whitelist NOOP from battery optimisation. Sideload-only intent
     * (Play restricts it; NOOP doesn't ship there). Build-only — the caller starts it on a user tap and
     * falls back to [appBatterySettingsIntent] if a ROM hides this action.
     */
    fun batteryExemptionIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${context.packageName}"))

    /** Always-resolvable fallback: NOOP's per-app system settings page (Battery lives under it). */
    fun appBatterySettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${context.packageName}"))

    /**
     * Best-effort deep-link to the OEM's proprietary auto-start / protected-app screen — the setting the
     * generic exemption can't reach on these ROMs. Component names DRIFT per ROM version, so each is tried
     * with [packageManager.resolveActivity] and the first that resolves wins; null → the caller uses the
     * generic battery screen. This is a SECOND, separate action (never chained onto the exemption dialog),
     * so a single user tap never spawns two popups. Never throws.
     */
    fun oemAutostartIntent(context: Context): Intent? {
        val m = Build.MANUFACTURER.lowercase()
        val candidates: List<Pair<String, String>> = when {
            m.contains("xiaomi") -> listOf(
                "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity")
            m.contains("oppo") || m.contains("realme") -> listOf(
                "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
                "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity")
            m.contains("vivo") -> listOf(
                "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
            m.contains("huawei") -> listOf(
                "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
            m.contains("meizu") -> listOf(
                "com.meizu.safe" to "com.meizu.safe.permission.SmartBGActivity")
            // OnePlus / recent OxygenOS honours the standard exemption → no dedicated screen.
            else -> emptyList()
        }
        for ((pkg, cls) in candidates) {
            val intent = Intent().setClassName(pkg, cls)
            if (context.packageManager.resolveActivity(intent, 0) != null) return intent
        }
        return null
    }
}
