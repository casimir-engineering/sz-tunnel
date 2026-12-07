/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.model

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import org.amnezia.awg.R
import org.amnezia.awg.backend.GoBackend

/**
 * Which apps use the tunnel, for every tunnel: either all apps except a list, or only a list.
 * Each mode keeps its own list. Separately, some apps can have their internet cut off completely
 * (off by default); that works in both modes while a tunnel is connected. And while no tunnel is connected,
 * all apps or a chosen few can be kept off the internet (off by default).
 */
class AppRoutingStore(context: Context) : GoBackend.AppRouting {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences("app_routing", Context.MODE_PRIVATE)

    var onlyChosen: Boolean
        get() = prefs.getString(KEY_MODE, MODE_EXCEPT) == MODE_ONLY
        set(value) = prefs.edit().putString(KEY_MODE, if (value) MODE_ONLY else MODE_EXCEPT).apply()

    var blockEnabled: Boolean
        get() = prefs.getBoolean(KEY_BLOCK_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_BLOCK_ENABLED, value).apply()

    var allowLocalNetwork: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_LOCAL, true)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_LOCAL, value).apply()

    var blockWhenDisconnected: Boolean
        get() = prefs.getBoolean(KEY_BLOCK_DISCONNECTED, false)
        set(value) = prefs.edit().putBoolean(KEY_BLOCK_DISCONNECTED, value).apply()

    /** While disconnected: true blocks every app, false only [LIST_BLOCKED_DISCONNECTED]. */
    var blockAllWhenDisconnected: Boolean
        get() = prefs.getBoolean(KEY_BLOCK_DISCONNECTED_ALL, true)
        set(value) = prefs.edit().putBoolean(KEY_BLOCK_DISCONNECTED_ALL, value).apply()

    fun list(which: String): Set<String> {
        if (which == LIST_EXCEPT) addNewlyInstalledSuggestions()
        return prefs.getStringSet(which, emptySet())!!.toSet()
    }

    fun setList(which: String, packages: Set<String>) = prefs.edit().putStringSet(which, packages.toSet()).apply()

    /** The list the current mode uses. */
    val currentListKey: String get() = if (onlyChosen) LIST_ONLY else LIST_EXCEPT

    /**
     * Suggested apps that are installed join the "except" list once. An app the user later removes stays
     * removed; an app installed later joins the next time the list is read.
     */
    @Synchronized
    fun addNewlyInstalledSuggestions() {
        val seen = prefs.getStringSet(KEY_SEEN_SUGGESTED, emptySet())!!
        val fresh = SuggestedApps.packages.filter { it !in seen && isInstalled(it) }
        if (fresh.isEmpty()) return
        val list = prefs.getStringSet(LIST_EXCEPT, emptySet())!! + fresh
        prefs.edit()
            .putStringSet(LIST_EXCEPT, list.toSet())
            .putStringSet(KEY_SEEN_SUGGESTED, (seen + fresh).toSet())
            .apply()
    }

    fun installedSuggestions(): Set<String> = SuggestedApps.packages.filter { isInstalled(it) }.toSet()

    private fun isInstalled(pkg: String): Boolean = try {
        appContext.packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    // GoBackend.AppRouting, read when a tunnel comes up.
    override fun onlyChosenApps(): Boolean = onlyChosen
    override fun chosenApps(): Set<String> = list(currentListKey)
    override fun blockedApps(): Set<String> = if (blockEnabled) list(LIST_BLOCKED) else emptySet()
    override fun allowLocalNetwork(): Boolean = allowLocalNetwork
    override fun blockWhenDisconnected(): Boolean = blockWhenDisconnected
    override fun blockAllWhenDisconnected(): Boolean = blockAllWhenDisconnected
    override fun appsBlockedWhenDisconnected(): Set<String> = list(LIST_BLOCKED_DISCONNECTED)
    override fun blockingSessionName(allApps: Boolean): String =
        appContext.getString(if (allApps) R.string.blocking_session_all else R.string.blocking_session_chosen)

    companion object {
        const val LIST_EXCEPT = "list_except"
        const val LIST_ONLY = "list_only"
        const val LIST_BLOCKED = "list_blocked"
        const val LIST_BLOCKED_DISCONNECTED = "list_blocked_disconnected"
        private const val KEY_MODE = "mode"
        private const val MODE_EXCEPT = "except"
        private const val MODE_ONLY = "only"
        private const val KEY_BLOCK_ENABLED = "block_enabled"
        private const val KEY_ALLOW_LOCAL = "allow_local_network"
        private const val KEY_BLOCK_DISCONNECTED = "block_disconnected"
        private const val KEY_BLOCK_DISCONNECTED_ALL = "block_disconnected_all"
        private const val KEY_SEEN_SUGGESTED = "seen_suggested"
    }
}
