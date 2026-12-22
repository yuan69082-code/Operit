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
