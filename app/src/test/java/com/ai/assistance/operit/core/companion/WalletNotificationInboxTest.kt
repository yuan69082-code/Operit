package com.ai.assistance.operit.core.companion

import android.app.Application
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Check persisted delivery identities, including retries after a notice was already surfaced. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WalletNotificationInboxTest {
    private fun role() = "wallet-test-${UUID.randomUUID()}"
    private fun store() = CompanionPlayStore(RuntimeEnvironment.getApplication())

    @Test fun replayingTheSameBatchDoesNotCreateAnotherNoticeOrSurfaceItAgain() {
        val inbox = store()
        val owner = role()
        inbox.setPreference(owner, "wallet", "next")
        assertTrue(inbox.publishWalletNotification(owner, "batch-1", "钱包有合并变动，请读取实际账目"))
        assertFalse(inbox.publishWalletNotification(owner, "batch-1", "钱包有合并变动，请读取实际账目"))
        assertEquals(1, inbox.notices(owner).getJSONArray("rows").length())
        assertEquals(1, inbox.takeForContext(owner).length())
        assertFalse(inbox.publishWalletNotification(owner, "batch-1", "钱包有合并变动，请读取实际账目"))
        assertEquals(0, inbox.takeForContext(owner).length())
    }

    @Test fun rebindingArchivesOnlyUnseenNoticesForThePreviousAssistant() {
        val inbox = store()
        val previous = role()
        val current = role()
        inbox.setPreference(previous, "wallet", "next")
        inbox.setPreference(current, "wallet", "next")
        inbox.publishWalletNotification(previous, "batch-old", "旧绑定的变动提醒")
        inbox.publishWalletNotification(current, "batch-new", "当前绑定的变动提醒")
        inbox.retainWalletNotifications(current)
        assertEquals(0, inbox.takeForContext(previous).length())
        assertEquals("archived", inbox.notices(previous).getJSONArray("rows").getJSONObject(0).getString("status"))
        assertEquals(1, inbox.takeForContext(current).length())
    }

    @Test fun disablingNewDeliveryKeepsTheHistoryOfAlreadySurfacedReceipts() {
        val inbox = store()
        val owner = role()
        inbox.setPreference(owner, "wallet", "next")
        inbox.publishWalletNotification(owner, "batch-seen", "已进入上一轮的提醒")
        assertEquals(1, inbox.takeForContext(owner).length())
        inbox.publishWalletNotification(owner, "batch-waiting", "尚未投递的提醒")
        inbox.retainWalletNotifications(null)
        assertEquals(0, inbox.takeForContext(owner).length())
        val rows = inbox.notices(owner).getJSONArray("rows")
        assertEquals(2, rows.length())
        val states = (0 until rows.length()).associate {
            rows.getJSONObject(it).getString("reference") to rows.getJSONObject(it).getString("status")
        }
        assertEquals("surfaced", states.getValue("batch-seen"))
        assertEquals("archived", states.getValue("batch-waiting"))
    }

    @Test fun aPreviewAndACancelledRequestNeverConsumeTheNextNotice() {
        val inbox = store()
        val owner = role()
        inbox.setPreference(owner, "wallet", "next")
        assertTrue(inbox.publishWalletNotification(owner, "one", "reminder"))
        val snapshot = inbox.peekForContext(owner)
        assertEquals(snapshot.toString(), inbox.peekForContext(owner).toString())
        assertTrue(inbox.publishWalletNotification(owner, "two", "next reminder"))
        inbox.surfaced(owner, listOf(snapshot.getJSONObject(0).getLong("id")))
        assertEquals(1, inbox.peekForContext(owner).length())
        assertEquals("two", inbox.peekForContext(owner).getJSONObject(0).getString("reference"))
    }
}
