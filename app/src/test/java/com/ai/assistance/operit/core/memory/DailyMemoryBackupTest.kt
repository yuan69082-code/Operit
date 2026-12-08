package com.ai.assistance.operit.core.memory

import android.app.Application
import android.net.Uri
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.db.ObjectBoxManager
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.repository.MemoryHistory
import com.ai.assistance.operit.data.repository.MemoryRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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
class DailyMemoryBackupTest {
    private val context get()=RuntimeEnvironment.getApplication<Application>()
    private val actor=UUID.randomUUID().toString()
    private lateinit var store: DailyMemoryStore
    private val db get()=AppDatabase.getDatabase(context).openHelper.writableDatabase
    private val password="separate-recovery-password".toCharArray()
    @Before fun open() { AppDatabase.closeDatabase(); store=DailyMemoryStore(context); store.activate(actor,"Asia/Shanghai",1_800_000_000_000)
        store.putSource(actor,JSONObject().put("id","src-$actor").put("chat","chat-$actor").put("message",1).put("generation",1).put("variant",0)
            .put("author","user").put("at",1_800_000_000_000).put("start",0).put("text","昨天的账目已经结清，今天只是找回记录。"))
    }
    @After fun close() { ObjectBoxManager.close(store.profile(actor)); AppDatabase.closeDatabase() }
    private fun request(id: String="old")=JSONObject().put("operation_id",id).put("reason","记录已结清账目").put("change","development")
        .put("memory",JSONObject().put("title","已结清的账目").put("text","昨天已结清；恢复记录不能再次付款").put("kind","account").put("layer",3)
            .put("importance",.9).put("protected",true).put("state","resolved").put("tags",JSONArray().put("账目")))
        .put("evidence",JSONArray().put(JSONObject().put("source","src-$actor").put("start",0).put("quote","昨天的账目已经结清，今天只是找回记录。")))
    @Test fun restoringDeletedRecordPreservesCurrentPermissionsAndCompletedActions(): Unit=runBlocking {
        val result=DailyMemoryPublisher(context).save(actor,request()); val uuid=result.getString("uuid")
        val authority=context.getSharedPreferences("memory-backup-test-$actor",0)
        authority.edit().putString("permission","allowed").putInt("payments_executed",1).commit()
        val backup=DailyMemoryBackup(context); val file=backup.export(actor,password)
        authority.edit().putString("permission","revoked").putInt("payments_executed",2).commit()
        val repo=MemoryRepository(context,store.profile(actor)); val old=requireNotNull(repo.findMemoryByUuid(uuid))
        ObjectBoxManager.get(context,store.profile(actor)).boxFor(Memory::class.java).remove(old.id)
        for(table in listOf("dm_record","dm_search","dm_operation","dm_point")) db.execSQL("DELETE FROM $table WHERE actor=?",arrayOf<Any>(actor))
        val id=backup.stage(actor,Uri.fromFile(file),password)
        assertNull(store.record(actor,uuid)) // validation itself changes no live memory
        backup.restore(actor,id); backup.restore(actor,id)
        assertEquals(uuid,requireNotNull(repo.findMemoryByUuid(uuid)).uuid)
        assertEquals(1,store.record(actor,uuid)?.getInt("version"))
        assertEquals("revoked",authority.getString("permission",null)); assertEquals(2,authority.getInt("payments_executed",0))
        assertEquals(1,repo.findMemoriesByTitle("已结清的账目").size)
        assertEquals(0,store.effectiveDays(actor))
        assertTrue(DailyMemoryIndex(context).detail(actor,uuid,0).getBoolean("protected"))
    }
    @Test fun oldBackupCannotOverwriteANewerMemoryOrAnotherAssistant(): Unit=runBlocking {
        val publisher=DailyMemoryPublisher(context); val first=publisher.save(actor,request())
        val backup=DailyMemoryBackup(context); val file=backup.export(actor,password)
        val update=request("new").put("target_uuid",first.getString("uuid")).put("expected_version",1)
        update.getJSONObject("memory").put("text","今天补充了更完整的结清说明")
        publisher.save(actor,update)
        val id=backup.stage(actor,Uri.fromFile(file),password); backup.restore(actor,id)
        val row=requireNotNull(MemoryRepository(context,store.profile(actor)).findMemoryByUuid(first.getString("uuid")))
        assertEquals(2,MemoryHistory.version(row)); assertEquals("今天补充了更完整的结清说明",row.content)
        val other=UUID.randomUUID().toString(); store.activate(other,"Asia/Shanghai",1_800_000_000_000)
        val otherId=backup.stage(other,Uri.fromFile(file),password)
        try { backup.restore(other,otherId); fail("foreign assistant") } catch(_: IllegalArgumentException) { }
        assertNull(store.record(other,first.getString("uuid")))
    }
}
