package com.ai.assistance.operit.core.companion

import android.app.Application
import com.ai.assistance.operit.core.companion.SurpriseSide.ASSISTANT
import com.ai.assistance.operit.core.companion.SurpriseSide.USER
import com.ai.assistance.operit.data.preferences.AssistantScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SurpriseStoreTest {
    private fun store() = SurpriseStore(RuntimeEnvironment.getApplication())

    @Test fun roleAndCallerAreCheckedBeforeAccessAndWakeCannotReadTheGift() {
        val first = store()
        val egg = JSONObject().put("kind", "egg").put("body", "contents").put("trigger", "wake")
        val id = first.execute("one", ASSISTANT, "create", egg).getString("id")
        val request = JSONObject().put("id", id)
        val other = store()
        other.signal("two", USER, "wake")
        assertEquals("", other.hint("one", USER))
        assertThrows(IllegalStateException::class.java) { other.execute("two", USER, "get", request) }
        runBlocking(AssistantScope.executionContext("one")) {
            assertThrows(IllegalArgumentException::class.java) { first.execute("two", ASSISTANT, "list") }
            assertThrows(IllegalArgumentException::class.java) { first.hint("two", ASSISTANT) }
            assertThrows(IllegalArgumentException::class.java) { first.signal("two", USER, "wake") }
            assertThrows(IllegalArgumentException::class.java) { first.execute("one", USER, "open", request) }
            first.signal("one", USER, "wake")
        }
        assertTrue(other.hint("one", USER).contains(id))
        assertFalse(other.execute("one", USER, "get", request).has("body"))
        assertEquals("contents", other.execute("one", USER, "open", request).getString("body"))
        assertEquals("", store().hint("one", USER))
        assertEquals(0, store().execute("two", ASSISTANT, "list").getJSONArray("items").length())
    }

    @Test fun concurrentAnswersCannotOverwriteEachOtherOrExposeTheFirstAnswer() {
        val first = store()
        val second = store()
        val q = JSONObject().put("kind", "question").put("title", "question").put("body", "sealed")
        val id = first.execute("one", USER, "create", q).getString("id")
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = listOf(first, second).mapIndexed { index, writer ->
                pool.submit<Boolean> {
                    check(start.await(5, TimeUnit.SECONDS))
                    val answer = JSONObject().put("id", id).put("body", "answer-$index")
                    try {
                        val receipt = writer.execute("one", ASSISTANT, "contribute", answer)
                        assertFalse(receipt.has("body"))
                        true
                    } catch (failure: IllegalStateException) {
                        assertEquals("现在不能再添加内容。", failure.message)
                        false
                    }
                }
            }
            start.countDown()
            val accepted = results.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, accepted.count { it })
            val parts = store().execute("one", USER, "open", JSONObject().put("id", id)).getJSONArray("parts")
            assertEquals(1, parts.length())
            assertEquals("answer-${accepted.indexOf(true)}", parts.getJSONObject(0).getString("body"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun attachmentCleanupFollowsSuccessfulCommitsAndChecksRemainingReferences() {
        val media = SurpriseMedia(RuntimeEnvironment.getApplication(), "artist")
        fun draw() = media.draw(JSONArray("[[[1,2],[5,5]]]"))
        val first = draw()
        val second = draw()
        val oldFile = media.file(first)
        val newFile = media.file(second)
        val mailbox = store()
        assertThrows(IllegalStateException::class.java) {
            mailbox.execute("other", USER, "create", JSONObject().put("kind", "draft").put("media", first))
        }
        assertEquals(0, store().execute("other", USER, "list").getJSONArray("items").length())
        fun draft() = mailbox.execute("artist", USER, "create", JSONObject()
            .put("kind", "draft").put("media", first)).getString("id")
        val a = draft()
        val b = draft()
        assertThrows(IllegalArgumentException::class.java) {
            mailbox.execute("artist", USER, "send", JSONObject().put("id", a)
                .put("kind", "capsule").put("media", second))
        }
        assertTrue(oldFile.isFile)
        mailbox.execute("artist", USER, "edit", JSONObject().put("id", a).put("media", second))
        assertTrue(oldFile.isFile)
        mailbox.execute("artist", USER, "send", JSONObject().put("id", b)
            .put("kind", "letter").put("body", "text").put("media", ""))
        assertFalse(oldFile.exists())
        assertTrue(newFile.isFile)
        mailbox.execute("artist", USER, "cancel", JSONObject().put("id", a))
        assertFalse(newFile.exists())
    }

    @Test fun deliveryAcknowledgementAndOpenAreSeparateAcrossRestarts() {
        val context = RuntimeEnvironment.getApplication()
        val role = "mail-" + java.util.UUID.randomUUID()
        val row = store().execute(role, USER, "create", JSONObject().put("body", "PRIVATE").put("kind", "letter"))
        val now = System.currentTimeMillis()
        val work = requireNotNull(SurpriseNotices.next(context, role, "chat", now))
        assertTrue(work.id.startsWith(SurpriseNotices.PREFIX))
        assertFalse(work.text.contains("PRIVATE"))
        assertNull(SurpriseNotices.next(context, role, "chat", now))
        assertNull(SurpriseNotices.prepare(context, role + "-other", now, true))
        runBlocking(AssistantScope.executionContext(role)) {
            assertThrows(IllegalArgumentException::class.java) {
                SurpriseNotices.prepare(context, role + "-other", now, true)
            }
            val batch = requireNotNull(SurpriseNotices.prepare(context, role, now, true))
            assertFalse(batch.text.contains("PRIVATE"))
            SurpriseNotices.delivered(context, batch)
        }
        assertNull(SurpriseNotices.prepare(context, role, now, true))
        val request = JSONObject().put("id", row.getString("id"))
        assertTrue(store().execute(role, ASSISTANT, "get", request).getBoolean("can_open"))
        assertEquals("PRIVATE", store().execute(role, ASSISTANT, "open", request).getString("body"))
    }

    @Test fun failedWakeWaitsForChatWithoutConsumingTheUnopenedLetter() {
        val context = RuntimeEnvironment.getApplication()
        val role = "mail-" + java.util.UUID.randomUUID()
        store().execute(role, USER, "create", JSONObject().put("body", "PRIVATE").put("kind", "letter"))
        val now = System.currentTimeMillis()
        fun dispatch(offset: Long): SubjectLife.Work? {
            // Force a scan as on a subsequent scheduler pass.
            CompanionStore.privateChanges.incrementAndGet()
            return SurpriseNotices.next(context, role, "chat", now + offset)
        }
        assertNotNull(dispatch(0L))
        assertNull(dispatch(119_999L))
        assertNotNull(dispatch(120_000L))
        assertNull(dispatch(719_999L))
        assertNotNull(dispatch(720_000L))
        assertNull(dispatch(1_320_000L))
        assertFalse(CompanionStore(context).preferences.getBoolean("surprise_pending:$role", false))
        assertEquals(1, requireNotNull(SurpriseNotices.prepare(context, role, now, true)).entries.size)
        store().execute(role, USER, "create", JSONObject().put("body", "SECOND").put("kind", "letter"))
        assertTrue(CompanionStore(context).preferences.getBoolean("surprise_pending:$role", false))
        assertNotNull(dispatch(1_321_000L))
    }
}
