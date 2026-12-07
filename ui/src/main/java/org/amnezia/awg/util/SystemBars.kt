/*
 * Copyright © 2026 Intuition. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.util

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Android draws apps under the status bar and the navigation buttons. This keeps every screen's content clear of
 * the navigation buttons (on phones that show them) and the keyboard, and of the status bar unless the screen's own
 * toolbar already makes room for it.
 */
object SystemBars : Application.ActivityLifecycleCallbacks {
    override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (activity.window.isFloating) return
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            // Navigation buttons are "tappable"; the gesture bar is not, so with gestures the content still
            // reaches the bottom edge and only phones showing buttons get the space.
            val buttons = insets.getInsets(WindowInsetsCompat.Type.tappableElement())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val status = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val left = maxOf(buttons.left, cutout.left)
            val right = maxOf(buttons.right, cutout.right)
            val top = if (handlesTop(v)) 0 else maxOf(status.top, cutout.top)
            val bottom = maxOf(buttons.bottom, ime.bottom)
            v.setPadding(left, top, right, bottom)
            // What this padding covers is no longer the children's business.
            insets.inset(left, top, right, bottom)
        }
        ViewCompat.requestApplyInsets(content)
    }

    /** true when the screen's layout has a view that already pads itself below the status bar. */
    private fun handlesTop(v: View): Boolean {
        if (v !== v.rootView && v.id != android.R.id.content && v.fitsSystemWindows) return true
        if (v is ViewGroup) for (i in 0 until v.childCount) if (handlesTop(v.getChildAt(i))) return true
        return false
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
