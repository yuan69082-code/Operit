package com.ai.assistance.operit.ui.features.settings.screens

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.memory.DailyMemoryStore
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
class DailyPoolDraftPagesTest {
    private lateinit var database: AppDatabase
    private val db get() = database.openHelper.writableDatabase
    private val day = "2026-12-20"

    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
        for (actor in listOf("a", "b")) DailyMemoryStore(db).activate(actor, "Asia/Shanghai", 1)
        repeat(13) { add("d" + it.toString().padStart(2, '0')) }
        add("other", actor = "b")
    }

    @After fun close() = database.close()

    private fun add(id: String, date: String = day, actor: String = "a") {
        db.execSQL("""INSERT INTO dm_draft(actor,id,batch,day,payload,version,state)
            VALUES(?,?,'batch',?,'{"title":"蓝伞店改了打烊时间"}',1,'pending')""", arrayOf<Any>(actor, id, date))
    }

    private fun PoolRows.ids() = items.map { it.getString("id") }

    @Test fun newerDraftDoesNotRepeatThePreviousPageOrChangeTheBackTarget() {
        val reader = DailyPoolReader(db, "a")
        val pages = reader.DraftPages(null, "pending")
        val first = pages.read(0)
        assertTrue(first.more)
        assertEquals("d11", first.ids().last())
        add("new", "2026-12-21")
        val next = pages.read(12)
        assertEquals(listOf("d12"), next.ids())
        assertFalse(next.more)
        assertEquals(first.ids(), pages.read(0).ids())
        assertEquals("new", reader.DraftPages(null, "pending").read(0).ids().first())
        assertEquals(listOf("other"), DailyPoolReader(db, "b").DraftPages(day, "pending").read(0).ids())
    }

    @Test fun leavingTheFilterCannotHideTheThirteenthDraftOrResurrectStaleRows() {
        val reader = DailyPoolReader(db, "a")
        val pages = reader.DraftPages(day, "pending")
        assertEquals("d11", pages.read(0).ids().last())
        db.execSQL("UPDATE dm_draft SET state='deferred' WHERE id='d00'")
        assertEquals(listOf("d12"), pages.read(12).ids())
        db.execSQL("UPDATE dm_draft SET version=2 WHERE id='d11'")
        val back = pages.read(0)
        assertFalse("d00" in back.ids())
        assertEquals("d11", back.ids().last())
        assertEquals(2, back.items.last().getInt("version"))
        assertEquals("d12", reader.DraftPages(day, "pending").read(0).ids().last())
        assertEquals(listOf("d00"), reader.DraftPages(day, "deferred").read(0).ids())
    }
}
