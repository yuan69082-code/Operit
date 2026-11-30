package com.ai.assistance.operit.util

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkBuilder
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.photos.PhonePhotoTools
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CallVisualArchiveTest {
    private lateinit var context: Context
    private lateinit var source: File
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("call_visual_archive.db")
        File(context.filesDir, "call_visual_archive").deleteRecursively()
        source = File(context.cacheDir, "camera.jpg")
        val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
    }
    private fun retain(now: Long = 1000) = CallVisualArchive(context).retain("role", "chat", source, false, "用户展示了桌上的杯子", now)

    @Test fun hangupPoolEvictionAndRestartDoNotDeleteDeliveredOriginal() {
        val id = retain()
        assertEquals(id, retain(2000))
        source.delete()
        ImagePoolManager.initialize(context.filesDir, preloadNow = false)
        MediaPoolManager.initialize(context.filesDir, preloadNow = false)
        CallVisualArchive.initialize(context.filesDir)
        val loaded = ImagePoolManager.getImage(id)
        assertNotNull(loaded)
        assertEquals(16, loaded!!.width)
        assertEquals("image/jpeg", loaded.mimeType)
        assertEquals(1, CallVisualArchive(context).search("role", "chat", "").getJSONArray("photos").length())
        assertEquals(1000L, CallVisualArchive(context).get(id, "role", "chat").getLong("at"))
    }

    @Test fun twelveHourBoundaryRemovesRoutinePixelsButPreservesSearchableNoteAndOriginal() {
        val archive = CallVisualArchive(context)
        val id = retain()
        archive.remember(id, "role", "chat", "桌上有蓝色杯子，杯身文字看不清", "杯子 蓝色")
        val tag = MediaLinkBuilder.image(context, id)
        val deadline = 1000 + CallVisualArchive.RETENTION_MS
        assertEquals(tag, archive.project(tag, "role", "chat", deadline - 1))
        val projected = archive.project(tag, "role", "chat", deadline)
        assertFalse(projected.contains("<link"))
        assertTrue(projected.contains("蓝色杯子"))
        assertTrue(projected.contains(id))
        for (alternate in listOf("<link id='$id' type='image'/>", "<link id=\"$id\" type=\"image\">image</link>", "<link type=\\\"image\\\" id=\\\"$id\\\"></link>")) {
            assertFalse(archive.project(alternate, "role", "chat", deadline).contains("<link"))
        }
        val ordinary = "<link id='ordinary-image' type='image'>still valid</link>"
        assertEquals(ordinary, archive.project(ordinary, "role", "chat", deadline))
        assertEquals("", archive.recentIndex("role", "chat", deadline))
        assertTrue(CallVisualArchive.file(id).exists())
        assertNotNull(ImagePoolManager.getImage(id))
        assertEquals(id, archive.search("role", "chat", "杯子").getJSONArray("photos").getJSONObject(0).getString("id"))
    }

    @Test fun archiveReadsAndNotesAreScopedToHostAssistantAndWindow() {
        val archive = CallVisualArchive(context)
        val id = retain()
        assertThrows(IllegalStateException::class.java) { archive.get(id, "someone-else", "chat") }
        assertThrows(IllegalStateException::class.java) { archive.get(id, "role", "other-chat") }
        assertThrows(IllegalStateException::class.java) { archive.remember(id, "other", "chat", "forged", "") }
        assertEquals(0, archive.search("other", "chat", "").getJSONArray("photos").length())
        assertFalse(archive.project(MediaLinkBuilder.image(context, id), "other", "chat").contains("<link"))
        assertThrows(IllegalArgumentException::class.java) { CallVisualArchive.file("../../other") }
    }

    @Test fun sameTurnNotePreventsAnotherModelCallAndCannotWriteAnotherImage() {
        val archive = CallVisualArchive(context)
        val id = retain()
        val note = JSONObject().put("id", id).put("note", "看见蓝色杯子，印字不清").put("keywords", "杯子").toString()
        archive.completeTurn(id, "role", "chat", "杯子挺好看。\n<photo_memory>$note</photo_memory>")
        val row = archive.get(id, "role", "chat")
        assertEquals("ready", row.getString("state"))
        assertEquals("杯子挺好看。", row.getString("response"))
        assertTrue(archive.due(Long.MAX_VALUE).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            archive.completeTurn(id, "role", "chat", "<photo_memory>${JSONObject(note).put("id", "wrong")}</photo_memory>")
        }
        assertEquals("看见蓝色杯子，印字不清", archive.get(id, "role", "chat").getString("note"))
    }

    @Test fun missingNotesBecomeDueBeforeExpiryAndFailedItemDoesNotBlockNext() {
        val archive = CallVisualArchive(context)
        val first = retain()
        source.setLastModified(source.lastModified() + 1000)
        val next = retain(2000)
        assertTrue(archive.due(1000 + CallVisualArchive.NOTE_AFTER_MS - 1).isEmpty())
        assertEquals(first, archive.due(1000 + CallVisualArchive.NOTE_AFTER_MS).single().getString("id"))
        archive.failed(first)
        assertEquals(next, archive.due(2000 + CallVisualArchive.NOTE_AFTER_MS).single().getString("id"))
        assertTrue(CallVisualArchive.file(first).exists())
        assertEquals("failed", archive.get(first, "role", "chat").getString("state"))
    }

    @Test fun videoRetainsBytesAndExpiresFromRoutineInput() {
        val archive = CallVisualArchive(context)
        val video = File(context.cacheDir, "camera.mp4").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
        val id = archive.retain("role", "chat", video, true, "短片", 10)
        video.delete()
        assertEquals("mp4", CallVisualArchive.file(id).extension)
        assertEquals("video/mp4", MediaPoolManager.getMedia(id)!!.mimeType)
        assertNull(ImagePoolManager.getImage(id))
        assertFalse(archive.project(MediaLinkBuilder.video(context, id), "role", "chat", 10 + CallVisualArchive.RETENTION_MS).contains("<link"))
    }

    @Test fun replyPhotoIsIndependentOfTemporaryScreenshotOrCallCapture() {
        val shared = PhonePhotoTools.materialize(context, source.absolutePath)
        source.delete()
        assertTrue(shared.isFile)
        assertTrue(shared.parentFile!!.name == "shared_photos")
        assertTrue(shared.extension == "jpg")
        assertThrows(IllegalArgumentException::class.java) { PhonePhotoTools.materialize(context, "https://example.invalid/image.jpg") }
    }

    @Test fun archivePaginationUsesSupportedAndroidSqlAndRecentIndexIsBounded() {
        val archive = CallVisualArchive(context)
        repeat(14) { source.setLastModified(10000L + it * 1000L); retain(1000L + it) }
        assertEquals(12, archive.search("role", "chat", "").getJSONArray("photos").length())
        assertEquals(2, archive.search("role", "chat", "", 12).getJSONArray("photos").length())
        assertEquals(4, Regex("callvisual_[iv]_[a-f0-9]{64}").findAll(archive.recentIndex("role", "chat", 2000)).count())
    }
}
