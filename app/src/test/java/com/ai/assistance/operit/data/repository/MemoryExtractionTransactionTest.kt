package com.ai.assistance.operit.data.repository

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.model.CloudEmbeddingConfig
import com.ai.assistance.operit.data.preferences.MemorySearchSettingsPreferences
import java.net.ServerSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MemoryExtractionTransactionTest {
    private fun repo(id: String = UUID.randomUUID().toString()) = MemoryRepository(RuntimeEnvironment.getApplication(), id)
    private val source = MemoryHistory.SourceWindow("chat", 100, 100, listOf(
        MemoryHistory.SourceMessage(100, "user", 0, "四点绕路买了肠粉，加了鸡蛋")))
    private val keys get() = source.messages.map { it.key(source.chatId) }
    private fun node(title: String) = MemoryChangePlan.Node(title, "今天吃了早餐", reason = "保存早餐经历", evidence = keys)

    @Test fun transactionRollsBackNodesWhenItsLinkIsInvalid(): Unit = runBlocking {
        val r = repo()
        val plan = MemoryChangePlan(listOf(node("早餐")), listOf(MemoryChangePlan.Link("早餐", "missing", "related", "", 1f)), emptyMap(), "rollback")
        try { r.applyExtraction(plan, source); fail("invalid edge") } catch (_: IllegalArgumentException) { }
        assertNull(r.findMemoryByTitle("早餐"))
        assertFalse(r.extractionApplied("rollback"))
    }

    @Test fun retryAfterRestartDoesNotRecreateAndOriginalVersionSurvivesEditing(): Unit = runBlocking {
        val id = UUID.randomUUID().toString()
        val r = repo(id)
        val plan = MemoryChangePlan(listOf(node("早餐")), emptyList(), emptyMap(), "once")
        val saved = r.applyExtraction(plan, source).single()
        assertTrue(repo(id).applyExtraction(plan, source).isEmpty())
        val copy = repo(id).findMemoryByUuid(saved.uuid)!!
        assertEquals("message_versions_preserved", MemoryHistory.provenanceStatus(copy))
        assertTrue(MemoryHistory.sourcePage(copy, keys.single(), 0).toString().contains("四点绕路"))
        assertTrue(r.searchMemories("肠粉", semanticWeight = 0f, automaticRecall = true).any { it.uuid == saved.uuid })
        val updated = node("早餐").copy(content = "最近吃腻了", replaceTitles = listOf("早餐"), reason = "用户说明最近吃得太频繁", change = "development")
        r.applyExtraction(MemoryChangePlan(listOf(updated), emptyList(), mapOf(saved.uuid to 1), "change"), source)
        val current = r.findMemoryByUuid(saved.uuid)!!
        assertEquals("最近吃腻了", current.content)
        assertEquals("用户说明最近吃得太频繁", MemoryHistory.revisions(current).single().getString("reason"))
        assertTrue(MemoryHistory.sourcePage(current, keys.single(), 0).toString().contains("鸡蛋"))
    }

    @Test fun staleWholePlanCannotOverwriteConcurrentToolEdit(): Unit = runBlocking {
        val r = repo(); val memory = Memory(title = "偏好", content = "喜欢")
        r.saveMemory(memory)
        val stale = r.findMemoryByUuid(memory.uuid)!!
        r.updateMemory(memory, memory.title, "不喜欢")
        val plan = MemoryChangePlan(listOf(node("偏好").copy(replaceTitles = listOf("偏好"))), emptyList(), mapOf(memory.uuid to 1), "stale")
        try { r.applyExtraction(plan, source); fail("stale extraction") } catch (_: IllegalArgumentException) { }
        try { r.updateMemory(stale, stale.title, "错误覆盖"); fail("stale tool") } catch (_: IllegalArgumentException) { }
        assertEquals("不喜欢", r.findMemoryByUuid(memory.uuid)!!.content)
        assertFalse(r.extractionApplied("stale"))
    }

    @Test fun missingOrInventedSourceRejectsWholeWrite(): Unit = runBlocking {
        val r = repo()
        for (evidence in listOf(emptyList(), listOf("invented"))) {
            try { r.applyExtraction(MemoryChangePlan(listOf(node("早餐").copy(evidence = evidence)), emptyList(), emptyMap(), "bad"), source); fail("source") }
            catch (_: IllegalArgumentException) { }
        }
        assertNull(r.findMemoryByTitle("早餐"))
        assertEquals("legacy_source_unverified", MemoryHistory.provenanceStatus(Memory(title = "旧记录", content = "资料")))
    }

    @Test fun legacyBackfillNeedsBothOriginalWindowAndExactText(): Unit = runBlocking {
        val r = repo()
        val text = source.messages.single().text
        val known = Memory(title = "有范围", content = text)
        val unknown = Memory(title = "没有范围", content = text)
        r.saveMemory(known, source.copy(messages = emptyList())); r.saveMemory(unknown)
        r.backfillVerifiedSources(listOf(known, unknown), source.copy(chatId = "another-chat"))
        assertTrue(MemoryHistory.sourceKeys(r.findMemoryById(known.id)!!).isEmpty())
        r.backfillVerifiedSources(listOf(known, unknown), source)
        assertEquals(keys, MemoryHistory.sourceKeys(r.findMemoryById(known.id)!!))
        assertEquals("legacy_source_unverified", MemoryHistory.provenanceStatus(r.findMemoryById(unknown.id)!!))
        assertEquals(1, MemoryHistory.version(r.findMemoryById(known.id)!!))
    }

    @Test fun mergeRetainsExactSourcesReasonsAndLinksAndCorrectionIsNotAChangedPreference(): Unit = runBlocking {
        val r = repo()
        val first = r.applyExtraction(MemoryChangePlan(listOf(node("肠粉"), node("早餐")),
            listOf(MemoryChangePlan.Link("肠粉", "早餐", "part_of", "同一次饭", 1f)), emptyMap(), "start"), source)
        val merged = r.applyExtraction(MemoryChangePlan(listOf(node("早餐经历").copy(
            replaceTitles = first.map { it.title }, reason = "两个条目都描述原话中的同一次早餐")), emptyList(),
            first.associate { it.uuid to 1 }, "merge"), source).single()
        for (original in first) assertEquals(merged.uuid, r.resolveMemoryUuidForRead(original.uuid)!!.uuid)
        assertEquals(2, MemoryHistory.revisions(merged).size)
        assertTrue(MemoryHistory.revisions(merged).all { it.getString("reason").contains("同一次早餐") })
        val corrected = r.applyExtraction(MemoryChangePlan(listOf(node("早餐经历").copy(
            replaceTitles = listOf("早餐经历"), content = "原话明确加了鸡蛋，之前遗漏了", reason = "原句有鸡蛋", change = "correction")),
            emptyList(), mapOf(merged.uuid to 1), "correct"), source).single()
        val revision = MemoryHistory.revisions(corrected).single { it.getString("uuid") == merged.uuid }
        assertEquals("correction", revision.getString("replaced_by_kind"))
        assertTrue(MemoryHistory.sourcePage(corrected, keys.single(), 0).getString("text").contains("四点"))
    }

    @Test fun cancellationDuringPreparationCreatesNeitherDataNorReceipt(): Unit = runBlocking {
        val id = UUID.randomUUID().toString()
        val r = repo(id)
        val prefs = MemorySearchSettingsPreferences(RuntimeEnvironment.getApplication(), id)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 10000
        val response = launch(Dispatchers.IO) {
            server.accept().use { socket ->
                socket.soTimeout = 10000
                val input = socket.getInputStream().buffered()
                val headers = StringBuilder()
                while (!headers.endsWith("\r\n\r\n")) {
                    val byte = input.read()
                    check(byte >= 0 && headers.length < 8192)
                    headers.append(byte.toChar())
                }
                val length = Regex("(?im)^Content-Length: *([0-9]+)").find(headers)!!.groupValues[1].toInt()
                repeat(length) { check(input.read() >= 0) }
                arrived.countDown()
                release.await(10, TimeUnit.SECONDS)
                val bytes = "{\"data\":[{\"embedding\":[0.1,0.2,0.3]}]}".toByteArray()
                socket.getOutputStream().use { output ->
                    output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    output.write(bytes)
                }
            }
        }
        prefs.saveCloudEmbedding(CloudEmbeddingConfig(true, "http://127.0.0.1:${server.localPort}", "test", "test"))
        try {
            val task = launch(Dispatchers.IO) {
                r.applyExtraction(MemoryChangePlan(listOf(node("早餐")), emptyList(), emptyMap(), "cancel"), source)
            }
            try {
                assertTrue("must cancel real preparation, not an unstarted coroutine", arrived.await(10, TimeUnit.SECONDS))
            } finally {
                task.cancel(); release.countDown(); task.join()
            }
            assertNull(r.findMemoryByTitle("早餐")); assertFalse(r.extractionApplied("cancel"))
        } finally {
            release.countDown(); server.close(); response.join(); prefs.resetCloudEmbedding()
        }
    }

    @Test fun concurrentRetriesCommitTheBatchOnce(): Unit = runBlocking {
        val id = UUID.randomUUID().toString()
        val plan = MemoryChangePlan(listOf(node("早餐")), emptyList(), emptyMap(), "concurrent")
        val results = (1..8).map { async(Dispatchers.IO) { repo(id).applyExtraction(plan, source) } }.awaitAll()
        assertEquals(1, results.sumOf { it.size })
        assertEquals(1, repo(id).findMemoriesByTitle("早餐").size)
        assertEquals(1, MemoryHistory.version(repo(id).findMemoryByTitle("早餐")!!))
    }

    @Test fun sourceSearchDoesNotTreatInjectedContextAsUserSpeech(): Unit = runBlocking {
        val r = repo()
        val raw = "今天四点吃饭<attachment>旧记忆里有秘密甜甜圈</attachment>然后去买水果"
        val from = source.copy(messages = listOf(MemoryHistory.SourceMessage(100, "user", 0, raw)))
        val record = r.applyExtraction(MemoryChangePlan(listOf(node("吃饭").copy(evidence = listOf(from.messages.single().key("chat")))),
            emptyList(), emptyMap(), "plain"), from).single()
        assertFalse(MemoryHistory.searchableText(record).contains("秘密甜甜圈"))
        assertTrue(MemoryHistory.searchableText(record).contains("然后去买水果"))
        assertTrue(MemoryHistory.sourcePage(record, from.messages.single().key("chat"), 0).getString("text").contains("<attachment>"))
    }

    @Test fun manualCorrectionPreservesReasonAndDoesNotPresentTheErrorAsAPastFact(): Unit = runBlocking {
        val r = repo()
        val memory = Memory(title = "肠粉", content = "五点吃饭")
        r.saveMemory(memory)
        r.updateMemory(memory, memory.title, "四点吃饭", changeReason = "用户指出时间记错，原话是四点", changeKind = "correction")
        val saved = r.findMemoryById(memory.id)!!
        assertEquals("correction", MemoryHistory.revisions(saved).single().getString("replaced_by_kind"))
        assertEquals("用户指出时间记错，原话是四点", MemoryHistory.revisions(saved).single().getString("reason"))
        assertTrue(MemoryHistory.recall(saved, listOf("五点"), 700).contains("已纠正的错误记录"))
    }
}
