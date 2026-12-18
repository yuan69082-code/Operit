package com.ai.assistance.operit.ui.main

import android.content.pm.ActivityInfo
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/** Keep the current rotation while the system lock is on, including when toggled in Quick Settings. */
internal fun ComponentActivity.followSystemRotation() {
    val key = Settings.System.ACCELEROMETER_ROTATION
    fun sync() {
        val target = if (Settings.System.getInt(contentResolver, key, -1) == 0) {
            ActivityInfo.SCREEN_ORIENTATION_LOCKED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_USER
        }
        if (requestedOrientation != target) requestedOrientation = target
    }

    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) sync()
        }
    }
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            contentResolver.registerContentObserver(Settings.System.getUriFor(key), false, observer)
            sync()
        }

        override fun onStop(owner: LifecycleOwner) {
            contentResolver.unregisterContentObserver(observer)
        }
    })
}
