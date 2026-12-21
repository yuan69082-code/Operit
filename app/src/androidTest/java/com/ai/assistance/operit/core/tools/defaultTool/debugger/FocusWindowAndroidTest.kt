package com.ai.assistance.operit.core.tools.defaultTool.debugger

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

// Exercise Android's regex implementation. Desktop Java accepts the unescaped closing brace.
@RunWith(AndroidJUnit4::class)
class FocusWindowAndroidTest {
    @Test fun parsesNotificationShadeAndBothShellWindowFormatsOnDevice() {
        val tools = DebuggerUITools(InstrumentationRegistry.getInstrumentation().targetContext)
        val parse = DebuggerUITools::class.java.getDeclaredMethod("extractFocusInfoFromShell", String::class.java)
            .apply { isAccessible = true }
        fun owner(dump: String): String? {
            val info = requireNotNull(parse.invoke(tools, dump))
            return info.javaClass.getDeclaredField("packageName").apply { isAccessible = true }.get(info) as String?
        }
        assertEquals("com.android.systemui", owner("mCurrentFocus=Window{123 u0 NotificationShade}"))
        assertEquals("com.example.first", owner("mCurrentFocus=Window{123 u0 com.example.first/.Main}"))
        assertEquals("com.example.second", owner("mFocusedApp=ActivityRecord{456 u0 com.example.second/.Main t7}"))
    }
}
