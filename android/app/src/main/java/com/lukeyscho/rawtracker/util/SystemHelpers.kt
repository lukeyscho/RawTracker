package com.lukeyscho.rawtracker.util

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.CombinedVibration
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Handles the modern (Android 10+ / Pixel) permission choreography.
 *
 * KEY RULE for background location:
 *   You CANNOT request ACCESS_BACKGROUND_LOCATION in the same dialog as
 *   fine location. On Android 11+ the system will not even show a dialog —
 *   requesting it routes the user to the app's location settings page,
 *   where they must manually choose "Allow all the time".
 *
 * Flow implemented here:
 *   Step 1: request FINE (+ COARSE) location            -> runtime dialog
 *   Step 2: request POST_NOTIFICATIONS (13+), BT (12+)  -> runtime dialogs
 *   Step 3: if background location not granted, show a rationale dialog
 *           explaining WHY ("Allow all the time" keeps GPS alive when the
 *           screen is off), then fire the request that lands the user in
 *           Settings.
 */
object PermissionHelper {

    const val REQ_FOREGROUND = 100
    const val REQ_BACKGROUND = 101
    const val REQ_AUX = 102

    fun hasFineLocation(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasBackgroundLocation(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else true

    fun hasBluetooth(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else true

    fun hasNotifications(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else true

    fun allGranted(ctx: Context): Boolean =
        hasFineLocation(ctx) && hasBackgroundLocation(ctx) &&
            hasBluetooth(ctx) && hasNotifications(ctx)

    /** Step 1 */
    fun requestForegroundLocation(activity: Activity) {
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            REQ_FOREGROUND
        )
    }

    /** Step 2 */
    fun requestAuxiliaryPermissions(activity: Activity) {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(activity, perms.toTypedArray(), REQ_AUX)
        }
    }

    /**
     * Step 3: guide user to "Allow all the time".
     * Explains first, because after the Settings page opens we have no
     * further chance to communicate.
     */
    fun requestBackgroundLocation(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (hasBackgroundLocation(activity)) return

        AlertDialog.Builder(activity)
            .setTitle("Allow location \"All the time\"")
            .setMessage(
                "To keep recording your run when the screen is off or you " +
                "switch apps, Android requires location access set to " +
                "\"Allow all the time\".\n\n" +
                "On the next screen tap Permissions → Location → " +
                "Allow all the time."
            )
            .setPositiveButton("Open settings") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // On 11+ this request cannot show a dialog; the system
                    // treats it as a deep-link into the settings page.
                    ActivityCompat.requestPermissions(
                        activity,
                        arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                        REQ_BACKGROUND
                    )
                } else {
                    // Android 10 can still show "Allow all the time" in-dialog
                    ActivityCompat.requestPermissions(
                        activity,
                        arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                        REQ_BACKGROUND
                    )
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    /** Last-resort deep link if the user permanently denied something. */
    fun openAppSettings(ctx: Context) {
        ctx.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", ctx.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

/**
 * Pixel devices (Adaptive Battery + Doze) will throttle background work for
 * apps in the default "Optimized" bucket. For a sports tracker the user
 * should set battery usage to "Unrestricted":
 *   Settings → Apps → RunTracker → App battery usage → Unrestricted
 */
object BatteryHelper {

    /** True if the app is exempt from Doze/App Standby ("Unrestricted"). */
    fun isUnrestricted(ctx: Context): Boolean {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    /**
     * Prompt the user to lift battery restrictions.
     *
     * Primary path: the direct request dialog (requires
     * REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in the manifest). If you ship on
     * the Play Store, Google may reject that permission for this app
     * category — the fallback opens the system list where the user selects
     * the app manually.
     */
    fun promptDisableOptimizations(activity: Activity) {
        if (isUnrestricted(activity)) return

        AlertDialog.Builder(activity)
            .setTitle("Battery: set to Unrestricted")
            .setMessage(
                "Pixel battery optimization can pause GPS and heart-rate " +
                "recording during long runs.\n\n" +
                "Set this app's battery usage to \"Unrestricted\" so " +
                "nothing is lost when the screen is off."
            )
            .setPositiveButton("Fix now") { _, _ ->
                try {
                    activity.startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:${activity.packageName}"))
                    )
                } catch (e: Exception) {
                    // Fallback: system-wide list (always permitted)
                    activity.startActivity(
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    )
                }
            }
            .setNegativeButton("Later", null)
            .show()
    }
}

object HapticHelper {
    /**
     * Triggers a "big" (strong) short vibration.
     */
    fun vibrate(ctx: Context, durationMs: Long = 200) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            val vibrator = vibratorManager.defaultVibrator
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            val vibrator = ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        }
    }
}
