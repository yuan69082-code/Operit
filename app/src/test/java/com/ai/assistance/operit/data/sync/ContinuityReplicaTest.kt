package com.ai.assistance.operit.data.sync

import android.app.Application
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.ledger.LedgerAccount
import com.ai.assistance.operit.data.ledger.LedgerCodec
import com.ai.assistance.operit.data.ledger.LedgerDocument
import com.ai.assistance.operit.data.ledger.LedgerStore
import java.io.File
import java.util.UUID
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
class ContinuityReplicaTest {
    @Test fun calendarEditsNeverTransferOrEraseAnotherPhonesDeliveryQueue(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val date = "2026-12-24"
        val key = "private_time_plan:$date"
        val fields = listOf("pending_notice", "pending_invitation")
        fun notice(text: String) = JSONObject().put("slot_id", "one").put("key", "wake-one").put("text", text)
        val runner = SubjectSource(context, "runner", "calendar", true)
        val viewer = SubjectSource(context, "viewer", "calendar", false)
        try {
            store.activityWrite("runner", "private_time_plan", date, "calendar") {
                val item = JSONObject().put("id", "one").put("status", "planned").put("activity", "write")
                    .put("start", 1L).put("end", 2L).put("started", true)
                JSONObject().put("id", date).put("date", date).put("parent", "calendar")
                    .put("items", JSONArray().put(item)).put("pending_notice", notice("local"))
            }
            val shared = requireNotNull(runner.read(key))
            assertFalse(shared.has("pending_notice"))
            val legacy = JSONObject(shared.toString()).put("version", 2)
            for (field in fields) legacy.put(field, notice("foreign"))
            viewer.apply(key, null, legacy)
            val copy = requireNotNull(store.activityRead("viewer", "private_time_plan", date))
            assertTrue(fields.none(copy::has))
            val edited = runner.unpack(key, legacy)
            assertTrue(fields.none(edited::has))
            runner.apply(key, shared.toString(), edited)
            fun durable() = requireNotNull(store.activityRead("runner", "private_time_plan", date))
            assertEquals("local", durable().getJSONObject("pending_notice").getString("text"))
            assertFalse(durable().has("pending_invitation"))
            val completed = JSONObject(edited.toString()).put("version", 3)
            completed.getJSONArray("items").getJSONObject(0).put("status", "completed")
            runner.apply(key, edited.toString(), completed)
            assertTrue(fields.none(durable()::has))
        } finally {
            runner.close()
            viewer.close()
        }
    }

    @Test fun walletOfflineAdditionsAreMergedByIdAndStaleWritesFail(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val wallet = WalletReplica(LedgerStore(File(context.filesDir,"wallet-test")))
        val seed = LedgerDocument(revision = 1, accounts = listOf(LedgerAccount(name="现金",openingCents=1200)))
        fun json(doc: LedgerDocument) = JSONObject(LedgerCodec.encode(doc))
        val base = json(seed)
        wallet.apply("wallet",null,base)
        val a = json(seed.copy(revision=2,accounts=seed.accounts+LedgerAccount(name="卡一")))
        val b = json(seed.copy(revision=2,accounts=seed.accounts+LedgerAccount(name="卡二")))
        wallet.apply("wallet",base.toString(),a)
        try { wallet.apply("wallet",base.toString(),b); fail("race") } catch (_: IllegalStateException) {}
        val result = wallet.merge("wallet",base,a,b)
        wallet.apply("wallet",a.toString(),result.value)
        val doc = LedgerCodec.decode(wallet.read("wallet").toString())
        assertEquals(3, doc.accounts.size)
        assertEquals(1200L, doc.accounts.sumOf { it.openingCents })
        assertEquals(3L, doc.revision)
        assertNull(LedgerStore(File(context.filesDir,"wallet-test")).nextNoticeDueAt())
    }

    @Test fun onlyRunnerAcceptsExplicitRemindersAndNeverDuplicatesOrRevivesOne(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val date = "2026-12-22"
        val key = "private_time_plan:$date"
        val request = UUID.randomUUID().toString()
        val slot = JSONObject().put("id","slot").put("activity","writing").put("start",1L).put("end",2L)
            .put("status","paused").put("manual_resume_requested",request).put("manual_resume_by","user")
        val plan = JSONObject().put("id",date).put("date",date).put("parent","calendar").put("version",1)
            .put("items",JSONArray().put(slot))
        fun row(role: String) = store.activityRead(role,"calendar_recovery","$date:slot")
        for (role in listOf("runner","viewer")) {
            val source = SubjectSource(context,role,"calendar",role=="runner")
            try {
                source.apply(key,null,plan)
                val before = row(role)?.toString()
                source.apply(key,source.read(key).toString(),plan)
                assertEquals(before,row(role)?.toString())
            } finally { source.close() }
        }
        assertNull(row("viewer"))
        assertEquals(request, row("runner")!!.getString("manual_request_id"))
        val done = JSONObject(plan.toString())
        done.getJSONArray("items").getJSONObject(0).put("status","completed")
        val merged = CompanionMerge.merge(key,null,done,plan,true).value!!
        assertEquals("completed",merged.getJSONArray("items").getJSONObject(0).getString("status"))
    }
}
