package com.fabian.player.utils

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.os.Bundle

/** Smallest screen width at which Android treats a display as a tablet or unfolded foldable. */
private const val LargeScreenSmallestWidthDp = 600

/**
 * Keeps phones and tablets in portrait mode. When the user rotates to landscape,
 * the system will allow it, but the UI should adapt to show a phone-style layout
 * in portrait and a tablet layout in landscape.
 * 
 * Note: Android 16+ ignores orientation requests on large screens anyway,
 * so this mainly affects older tablets and ensures consistent behavior.
 */
object PhoneOrientationPolicy : Application.ActivityLifecycleCallbacks {

    @SuppressLint("SourceLockedOrientationActivity")
    fun apply(activity: Activity) {
        val orientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (activity.requestedOrientation != orientation) {
            activity.requestedOrientation = orientation
        }
    }

    // Applied before onCreate so a phone held sideways never lays out in landscape first.
    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) = apply(activity)

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}