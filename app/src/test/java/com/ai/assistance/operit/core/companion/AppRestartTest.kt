package com.ai.assistance.operit.core.companion

import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.util.ProcessExitDiagnostics
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppRestartTest {
    private val role = "restart-test"
    private val chat = "original"
    private lateinit var context: Context
    private val prefs get() = context.getSharedPreferences("assistant_restart_local", Context.MODE_PRIVATE)
    private val now = 1_800_000_000_000L

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        CompanionStore(context).preferences.edit().putBoolean("internal_state:$role", true)
            .putBoolean("autonomous_enabled", true).remove("autonomous_pause_until").commit()
        prefs.edit().clear().commit()
        AssistantWindowRouter.selected(context, role, chat)
    }

    private fun previousProcess() {
        prefs.edit().putString("role", role).putInt("version", BuildConfig.VERSION_CODE)
            .putString("session", "prior").putInt("pid", 42).putLong("since", now - 30_000).commit()
    }

    private fun exit(reason: Int = ApplicationExitInfo.REASON_CRASH_NATIVE) =
        ProcessExitDiagnostics.Exit(now, 42, reason, "安卓记录的原因")

    @Test fun defaultOffAndPausedRemainOff() {
        assertFalse(AppRestart.register(context, AppRestart.EXIT, now))
        previousProcess()
        CompanionStore(context).preferences.edit().putLong("autonomous_pause_until", Long.MAX_VALUE).commit()
        assertFalse(AppRestart.register(context, AppRestart.REMOVED, now))
        assertFalse(prefs.contains("id"))
    }

    @Test fun nativeDeathIsHandledOnlyOnceAcrossServiceRecreation() {
        previousProcess()
        AppRestart.reconcile(context, exit(), now + 100)
        assertEquals("安卓记录的原因", prefs.getString("cause", null))
        val ticket = requireNotNull(prefs.getString("id", null))
        AppRestart.reconcile(context, exit(), now + 150)
        assertEquals(ticket, prefs.getString("id", null))
        assertEquals(1, prefs.getInt("crashes", 0))
    }

    @Test fun missingSystemHistoryLeavesTheReasonUnknownAndDoesNotRepeat() {
        previousProcess()
        AppRestart.reconcile(context, null, now)
        assertTrue("无法确认" in prefs.getString("cause", "").orEmpty())
        assertTrue(AppRestart.consume(context, requireNotNull(prefs.getString("id", null))))
        AppRestart.reconcile(context, null, now + 10)
        assertFalse(prefs.contains("id"))
    }

    @Test fun oldSubmissionCannotConsumeANewerExit() {
        previousProcess()
        AppRestart.register(context, AppRestart.BACK, now)
        val old = requireNotNull(prefs.getString("id", null))
        AppRestart.register(context, AppRestart.EXIT, now + 20)
        assertFalse(AppRestart.consume(context, old))
        assertEquals(AppRestart.EXIT, prefs.getString("cause", null))
        assertTrue(prefs.contains("id"))
    }

    @Test fun unknownPidStaleRecordAndUpgradeDoNotBlameTheUser() {
        previousProcess()
        val user = exit(ApplicationExitInfo.REASON_USER_REQUESTED)
        assertFalse(AppRestart.matches(user, 71, now - 1, now))
        assertFalse(AppRestart.matches(user, 42, now + 1, now + 2))
        assertFalse(AppRestart.matches(user, 42, now - 5, now - 1))
        assertFalse(AppRestart.matches(exit(ApplicationExitInfo.REASON_PACKAGE_UPDATED), 42, now - 1, now))
        prefs.edit().putInt("version", -1).commit()
        AppRestart.reconcile(context, user, now + 1)
        assertFalse(prefs.contains("id"))
    }

    @Test fun explicitExitTakesPriorityOverSystemKillAndTaskCallbacks() {
        previousProcess()
        assertTrue(AppRestart.register(context, AppRestart.EXIT, now))
        val ticket = requireNotNull(prefs.getString("id", null))
        AppRestart.register(context, AppRestart.REMOVED, now + 5)
        previousProcess()
        AppRestart.reconcile(context, exit(ApplicationExitInfo.REASON_SIGNALED), now + 20)
        assertEquals(ticket, prefs.getString("id", null))
        assertEquals(AppRestart.EXIT, prefs.getString("cause", null))
    }

    @Test fun crashReportsOnlyTheExceptionType() {
        previousProcess()
        AppRestart.register(context, AppRestart.CRASH, now, IllegalStateException("private request"))
        val cause = prefs.getString("cause", "").orEmpty()
        assertTrue("IllegalStateException" in cause)
        assertFalse("private request" in cause)
    }

    @Test fun repeatedCrashStopsSchedulingButUserExitsDoNotCountAsCrashes() {
        previousProcess()
        AppRestart.register(context, AppRestart.BACK, now)
        assertEquals(0, prefs.getInt("crashes", 0))
        repeat(3) { index ->
            previousProcess()
            AppRestart.register(context, AppRestart.CRASH, now + index * 10_000)
        }
        assertTrue(AppRestart.blocked(context))
        assertFalse(AppRestart.active(context))
        assertFalse(prefs.contains("id"))
    }
}
