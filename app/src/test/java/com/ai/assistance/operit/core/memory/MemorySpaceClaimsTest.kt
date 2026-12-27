package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MemorySpaceClaimsTest {
    private lateinit var database: AppDatabase
    private val db get() = database.openHelper.writableDatabase
    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
    }
    @After fun close() = database.close()

    private fun register(id: String, old: String) {
        db.execSQL("""INSERT INTO dm_config(actor,profile,zone,enabled,activated,legacy_profile)
            VALUES(?,?,'UTC',0,1,?)""", arrayOf<Any>(id, DailyMemoryContract.profile(id), old))
    }

    @Test fun ordinaryHandoffAndExclusiveDailyHistory() {
        val p = "memory_P"
        val before = MemorySpaceClaims.read(db, mapOf("A" to p))
        assertFalse(before.allows("B", p))
        assertTrue(MemorySpaceClaims.read(db, mapOf("A" to "assistant_A")).unclaimed(p))
        register("A", p)
        val active = MemorySpaceClaims.read(db, mapOf("A" to DailyMemoryContract.profile("A"), "B" to "assistant_B"))
        assertFalse(active.unclaimed(p))
        assertTrue(active.allows("A", p))
        assertFalse(active.allows("B", p))
        assertTrue(active.unclaimed("memory_Q"))
        assertFalse(active.allows("B", "assistant_A"))
        assertFalse(active.allows("A", DailyMemoryContract.profile("B")))
    }

    @Test fun mixedBeforeUpgradeRemainsBlockedWhenTheCurrentCardMoves() {
        register("A", "memory_P")
        val mixed = MemorySpaceClaims.read(db, mapOf("B" to "memory_P"))
        for (id in listOf("A", "B")) assertFalse(mixed.allows(id, "memory_P"))
        val after = MemorySpaceClaims.read(db, mapOf("B" to "assistant_B"))
        assertFalse(after.allows("A", "memory_P"))
        assertTrue(after.allows("B", "assistant_B"))
        assertTrue(after.allows("A", DailyMemoryContract.profile("A")))
    }

    @Test fun bothHistoricalOwnersAndExistingLocalPreviewsAreBlockedWithoutErasingThem() {
        register("A", "memory_P")
        register("B", "memory_P")
        db.execSQL("INSERT INTO dm_transfer_job(actor,id,source,state,created) VALUES('A','local','operit:memory_P','ready',1),('A','zip','ob:blue','ready',2)")
        db.execSQL("""INSERT INTO dm_transfer_item(actor,id,job,origin,digest,raw,title,body,at,importance,protected,tags)
            VALUES('A','row','local','loc','digest','{}','蓝伞','B-only-903 芒果',1,0,0,'[]')""")
        val claims = MemorySpaceClaims.read(db, emptyMap())
        for (role in listOf("A", "B")) assertFalse(claims.allows(role, "memory_P"))
        assertThrows(IllegalArgumentException::class.java) { MemorySpaceClaims.requireJob(db, "A", "local") }
        assertThrows(IllegalArgumentException::class.java) { MemorySpaceClaims.requireItem(db, "A", "row") }
        MemorySpaceClaims.requireJob(db, "A", "zip")
        db.query("SELECT body FROM dm_transfer_item WHERE id='row'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("B-only-903 芒果", c.getString(0))
        }
    }
}
