package com.ai.assistance.operit.util

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.StringWriter

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BugNotebookTest {
    private lateinit var context: Context
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("bug-notebook.db")
    }
    @Test fun acceptedCorrectionClosesOnlyItsOwnFrameAndPreservesManualReopen() {
        val book = BugNotebook(context)
        fun failFrame(event: String) = book.report("internal_state_report", "报告未采用", "same field",
            "role", "chat", event = event, feedback = true).getString("id")
        val first = failFrame("frame-a")
        val second = failFrame("frame-b")
        assertNotEquals(first, second)
        book.dismissStateFeedback("role", "chat", "frame-a")
        val fixed = book.page().single { it.getString("id") == first }
        assertTrue(fixed.getBoolean("auto_repaired"))
        assertEquals("resolved", fixed.getString("status"))
        assertEquals(second, book.page(openOnly = true).single().getString("id"))
        assertEquals(second, book.pendingFeedback("role", "chat", false).single().getString("id"))
        book.resolve(first, false)
        book.dismissStateFeedback("role", "chat", "frame-a")
        assertEquals(2, book.page(openOnly = true).size)
    }

    @Test fun repeatPersistsCountAndReopensResolvedIssueWithoutLosingFirstOccurrence() {
        val first = BugNotebook(context).report("test", "保存失败", "disk error", "r", "c", now = 10)
        val id = first.getString("id")
        BugNotebook(context).report("test", "保存失败", "disk error", "r", "c", now = 20)
        BugNotebook(context).resolve(id, true)
        assertEquals(0, BugNotebook(context).page(openOnly = true).size)
        val again = BugNotebook(context).report("test", "保存失败", "disk error", "r", "c", now = 30)
        assertEquals(id, again.getString("id"))
        assertEquals(3, again.getInt("count"))
        assertEquals(10L, again.getLong("first_at"))
        assertEquals(30L, again.getLong("last_at"))
        assertEquals("open", again.getString("status"))
        assertEquals(1, BugNotebook(context).page().size)
    }
    @Test fun modelReadCannotCrossAssistantOrChatAndExportIncludesAllPages() {
        val book = BugNotebook(context)
        repeat(25) { book.report("model", "bug-$it", "details", "r", "c", now = it.toLong()) }
        val id = book.page().first().getString("id")
        val firstPage = book.page(role = "r", chat = "c")
        val secondPage = book.page(20, role = "r", chat = "c")
        assertEquals((24 downTo 5).map { "bug-$it" }, firstPage.map { it.getString("title") })
        assertEquals((4 downTo 0).map { "bug-$it" }, secondPage.map { it.getString("title") })
        assertTrue(book.page(25, role = "r", chat = "c").isEmpty())
        assertTrue(book.page(role = "other", chat = "c").isEmpty())
        assertNull(book.get(id, "other", "c"))
        assertNull(book.get(id, "r", "another-chat"))
        val exported = StringWriter().also { book.export(it) }
        assertEquals(25, JSONObject(exported.toString()).getJSONArray("items").length())
    }
    @Test fun equalMessagesAtDifferentThrowSitesRemainSeparateProblems() {
        val book = BugNotebook(context)
        val first = book.report("runtime", "事件失败", "Check failed.", stack = "IllegalStateException\n at feature.A(A.kt:10)")
        val second = book.report("runtime", "事件失败", "Check failed.", stack = "IllegalStateException\n at feature.B(B.kt:20)")
        assertNotEquals(first.getString("id"), second.getString("id"))
        assertEquals(2, book.page().size)
    }
    @Test fun credentialsAreRemovedBeforeStorageAndExport() {
        val secret = "Authorization: Bearer very-secret-bearer\napi_key=private-query-key&x=1\n" +
            "{\"password\":\"private-password\",\"refresh_token\":\"private-refresh\"}\nCookie: session-private; next=also-private\n?token=query-secret&x=1"
        BugNotebook(context).report("test", secret, secret, stack = secret)
        val text = StringWriter().also { BugNotebook(context).export(it) }.toString()
        for (value in listOf("very-secret-bearer", "private-query-key", "private-password", "private-refresh", "session-private", "also-private", "query-secret")) {
            assertFalse("Leaked $value", text.contains(value))
        }
        assertTrue(text.contains("REDACTED"))
    }
    @Test fun cancellationIsNotABugAndRecordFailureDoesNotThrow() {
        assertNull(BugNotebook.capture(context, "test", "cancel", CancellationException("user stopped")))
        assertTrue(BugNotebook(context).page().isEmpty())
        context.deleteDatabase("bug-notebook.db")
        val blocked = context.getDatabasePath("bug-notebook.db")
        assertTrue(blocked.mkdirs())
        try {
            assertNull(BugNotebook.capture(context, "test", "ordinary error", IllegalStateException("problem")))
        } finally { blocked.deleteRecursively() }
    }
}
