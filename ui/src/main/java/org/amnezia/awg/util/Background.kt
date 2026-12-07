/*
 * Copyright © 2026 Intuition. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.util

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/** What lets the tunnel keep running when the app isn't on screen, and the screens where people allow it. */
object Background {
    private const val TAG = "SZTunnel/Background"

    fun batteryAllowed(c: Context): Boolean =
        c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName)

    /** Android's own "let this app run in the background?" question; if already allowed, the battery list. */
    @SuppressLint("BatteryLife")
    fun askBattery(a: Activity) {
        val i = if (batteryAllowed(a)) Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        else Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${a.packageName}"))
        open(a, i)
    }

    /** Asks once, the first time the app opens, if Android may still stop the app to save battery. */
    fun askBatteryOnce(a: Activity) {
        val prefs = a.getSharedPreferences("background", Context.MODE_PRIVATE)
        if (batteryAllowed(a) || prefs.getBoolean("asked_battery", false)) return
        prefs.edit().putBoolean("asked_battery", true).apply()
        askBattery(a)
    }

    val isXiaomi: Boolean
        get() = Build.MANUFACTURER.lowercase().let { it == "xiaomi" || it == "redmi" || it == "poco" }

    /** Xiaomi's Autostart list, which decides whether the app may restart after being cleared. */
    fun openAutostart(a: Activity) {
        val miui = Intent().setComponent(ComponentName("com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity"))
        if (!open(a, miui))
            open(a, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}")))
    }

    /** Android's VPN list, where Always-on VPN is set for an app. */
    fun openAlwaysOn(a: Activity) {
        open(a, Intent(Settings.ACTION_VPN_SETTINGS))
    }

    private fun open(a: Activity, i: Intent): Boolean = try {
        a.startActivity(i)
        true
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't open $i: $e")
        false
    }
}
