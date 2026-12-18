package com.ai.assistance.operit.ui.main

import android.app.Application
import android.content.pm.ActivityInfo
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SystemRotationTest {
    @Test fun respectsLockOnLaunchAndQuickSettingsChangesOnlyWhileStarted() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val activity = controller.get()
        val resolver = activity.contentResolver
        val key = Settings.System.ACCELEROMETER_ROTATION
        fun rotateSetting(value: Int) {
            Settings.System.putInt(resolver, key, value)
            resolver.notifyChange(Settings.System.getUriFor(key), null)
            shadowOf(Looper.getMainLooper()).idle()
        }
        rotateSetting(0)
        activity.followSystemRotation()
        controller.start().resume()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, activity.requestedOrientation)
        rotateSetting(1)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, activity.requestedOrientation)
        rotateSetting(0)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, activity.requestedOrientation)
        controller.pause().stop()
        rotateSetting(1)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, activity.requestedOrientation)
        controller.start().resume()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, activity.requestedOrientation)
        controller.pause().stop().destroy()
    }
}
