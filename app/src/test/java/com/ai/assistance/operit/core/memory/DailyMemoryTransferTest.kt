package com.ai.assistance.operit.core.memory

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.db.ObjectBoxManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryTransferTest {
    private val context get()=RuntimeEnvironment.getApplication()
    private val actor=UUID.randomUUID().toString()
    private lateinit var store: DailyMemoryStore
    @Before fun open() { AppDatabase.closeDatabase(); store=DailyMemoryStore(context); store.activate(actor,"Asia/Shanghai",1_800_000_000_000) }
    @After fun close() { ObjectBoxManager.close(store.profile(actor)); AppDatabase.closeDatabase() }
    @Test fun longLegacyBodyResumesWithoutNewExperiencesAndRepeatedImportIsDeduplicated(): Unit=runBlocking {
        val transfer=DailyMemoryTransfer(context)
        val raw=JSONObject().put("id","bucket-1").put("title","旧牛奶经历").put("content","牛奶".repeat(2300)).put("createdAt",1_700_000_000_000).put("importance",.8).put("protected",true).put("unknown_original_field","kept")
        val job=transfer.begin(actor,"ob:one"); val id=transfer.stage(actor,job,"ob:one",raw); transfer.ready(actor,job); transfer.adopt(actor,job)
        transfer.tick(actor)
        val db=AppDatabase.getDatabase(context).openHelper.writableDatabase
        db.execSQL("UPDATE dm_transfer_item SET position=0 WHERE actor=? AND id=?",arrayOf<Any>(actor,id)) // publication succeeded but progress acknowledgement was lost
        repeat(5) { transfer.tick(actor) }
        val count=db.query("SELECT count(*) FROM dm_record WHERE actor=?",arrayOf<Any>(actor)).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(3,count); assertEquals(0,store.effectiveDays(actor)); assertEquals(0,store.status(actor).getInt("pool_pending"))
        val part=transfer.original(actor,id,0)
        val remainder=transfer.original(actor,id,part.getInt("next_offset"))
        assertTrue((part.getString("original_fragment")+remainder.getString("original_fragment")).contains("unknown_original_field"))
        val duplicate=transfer.begin(actor,"ob:one"); assertEquals(id,transfer.stage(actor,duplicate,"ob:one",raw)); transfer.ready(actor,duplicate); transfer.adopt(actor,duplicate); transfer.tick(actor)
        assertEquals(count,db.query("SELECT count(*) FROM dm_record WHERE actor=?",arrayOf<Any>(actor)).use { it.moveToFirst(); it.getInt(0) })
        assertTrue(db.query("SELECT min(source_at) FROM dm_record WHERE actor=?",arrayOf<Any>(actor)).use { it.moveToFirst(); it.getLong(0)==1_700_000_000_000 })
    }
    @Test fun batchImportsMultipleRecordsAndRespectsPauseWithoutReimport(): Unit=runBlocking {
        val transfer=DailyMemoryTransfer(context)
        val job=transfer.begin(actor,"ob:batch")
        repeat(5) { n -> transfer.stage(actor,job,"ob:batch",JSONObject()
            .put("id","bucket-$n").put("content","历史记录$n").put("createdAt",1_700_000_000_000)) }
        transfer.ready(actor,job); transfer.adopt(actor,job); transfer.pause(actor,job)
        assertEquals(0,transfer.runBatch(actor))
        transfer.adopt(actor,job)
        assertEquals(5,DailyMemoryTransferBatch.run(now={0L}) { transfer.tick(actor) })
        assertEquals(0,transfer.runBatch(actor))
        val db=AppDatabase.getDatabase(context).openHelper.writableDatabase
        assertEquals(5,db.query("SELECT count(*) FROM dm_record WHERE actor=?",arrayOf<Any>(actor)).use { it.moveToFirst(); it.getInt(0) })
        assertEquals(5,db.query("SELECT count(*) FROM dm_transfer_item WHERE actor=? AND state='done'",arrayOf<Any>(actor)).use { it.moveToFirst(); it.getInt(0) })
        assertEquals(0,store.effectiveDays(actor))
    }
    @Test fun obUnknownMetadataAndUnknownDateAreNotInvented() {
        val raw=DailyMemoryTransfer.obRecord("buckets/old.md","---\nid: old\nimportance: 9\npinned: true\ncustom: keep-me\ncreated_at: unknown\n---\n当时的摘要","Asia/Shanghai")
        assertEquals(0,raw.getLong("createdAt")); assertTrue(raw.getBoolean("protected")); assertEquals(.9,raw.getDouble("importance"),.0001)
        assertTrue(raw.getString("original_markdown").contains("custom: keep-me"))
    }
}
