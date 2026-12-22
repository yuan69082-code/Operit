package com.ai.assistance.operit.data.sync

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.util.CallVisualArchive
import com.ai.assistance.operit.util.MediaPoolManager
import com.ai.assistance.operit.util.VoiceCallMessageText
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CallReplicaTest {
    private class Wire : CompanionWire {
        val blobs = mutableMapOf<String, ByteArray>()
        override suspend fun upload(digest: String, file: File) { blobs[digest] = file.readBytes() }
        override suspend fun download(digest: String, file: File) = file.writeBytes(blobs.getValue(digest))
        override suspend fun post(path: String, data: JSONObject): JSONObject = error("unexpected request")
    }

    @Test fun scopedHistoryPrivateSettingsAndVerifiedOriginals(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val room = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val wire = Wire()
        val replica = CallReplica(app, "role", wire) { room.openHelper.writableDatabase }
        val listened = app.getSharedPreferences("voice_note_listened", 0)
        val settings = app.getSharedPreferences("voice_call_analysis", 0)
        val audio = File(app.getExternalFilesDir(null), "voice_recordings/retained-live-123.wav")
        val photo = File(app.filesDir, "shared_photos/${UUID.randomUUID()}.jpg")
        val data = "RIFF1234WAVE".toByteArray() + ByteArray(48)
        try {
            for (chat in listOf("mine", "other")) {
                room.chatDao().insertChat(ChatEntity(id = chat, title = chat, characterCardId = if (chat == "mine") "role" else "another"))
                listened.edit().putBoolean("$chat/82", true).commit()
            }
            settings.edit().putBoolean("voice_green_bubbles", false).putString("api_key", "private").commit()
            audio.parentFile!!.mkdirs(); audio.writeBytes(data)
            photo.parentFile!!.mkdirs(); photo.writeBytes(byteArrayOf(1, 2))
            MediaPoolManager.initialize(app.filesDir, preloadNow = false)
            val id = MediaPoolManager.addMedia(audio.path, "audio/wav")
            suspend fun insert(chat: String, sender: String, content: String, at: Long) {
                room.messageDao().insertMessage(MessageEntity(chatId = chat, sender = sender, content = content, orderIndex = 1, timestamp = at))
            }
            insert("mine", "user", "[语音通话转写] 【原话】一句话\n【语音文件】$audio", 1)
            insert("mine", "user", VoiceCallMessageText.DIRECT_CALL + "\n<link type=\"audio\" id=\"$id\"></link>", 2)
            insert("mine", "ai", "![通话照片](file://$photo)", 3)
            insert("other", "user", "[语音通话转写] 【原话】另一句\n【语音文件】${audio.parent}/retained-live-999.wav", 4)
            val keys = replica.keys()
            assertTrue(keys.containsAll(listOf("heard:mine:82", "clip:123", "direct:$id", "photo:${photo.nameWithoutExtension}")))
            assertFalse(keys.any { it.contains("other") || it == "clip:999" || it.contains("api_key") })
            assertFalse(requireNotNull(replica.read("pref:green")).getBoolean("value"))
            assertTrue(runCatching { replica.read("clip:../123") }.isFailure)
            val local = requireNotNull(replica.read("clip:123"))
            val packet = replica.pack("clip:123", local)
            assertTrue(audio.delete())
            val hash = wire.blobs.keys.single()
            wire.blobs[hash] = data + 1.toByte()
            assertTrue(runCatching { replica.unpack("clip:123", packet) }.isFailure)
            assertFalse(audio.exists())
            wire.blobs[hash] = data
            replica.unpack("clip:123", packet)
            assertArrayEquals(data, audio.readBytes())
            assertNotNull(replica.read("direct:$id"))
            assertArrayEquals(data, CallVisualArchive.audioFile(id).readBytes())
            val refs = CallReferences(app)
            val original = "[语音通话转写] 【原话】第一段\n【语音文件】$audio"
            assertEquals(original, refs.decode(refs.encode(original)))
            val attachment = "![通话照片](file://$photo)"
            assertEquals(attachment, refs.decode(refs.encode(attachment)))
            assertFalse(refs.encode(attachment).contains(app.filesDir.path))
            val temporary = "[语音通话转写] 【原话】另一段\n【语音文件】${audio.parent}/voice-456.wav"
            assertTrue(refs.clips(temporary).none())
            assertEquals(temporary, refs.encode(temporary))
            listened.edit().remove("mine/82").commit()
            replica.apply("heard:mine:82", null, JSONObject().put("value", true))
            assertTrue(listened.getBoolean("mine/82", false))
            assertTrue(runCatching { replica.apply("heard:other:99", null, JSONObject().put("value", true)) }.isFailure)
            assertFalse(listened.contains("other/99"))
            assertTrue(runCatching { replica.apply("pref:api_key", null, JSONObject().put("value", true)) }.isFailure)
            assertEquals("private", settings.getString("api_key", null))
        } finally {
            listened.edit().clear().commit(); settings.edit().clear().commit()
            audio.delete(); photo.delete(); room.close()
        }
    }

    @Test fun remoteVideoKeepsExpiryAndDoesNotEnqueueAnalysis(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val archive = CallVisualArchive(app)
        val source = File.createTempFile("call", ".mp4", app.cacheDir).apply { writeBytes(byteArrayOf(1,2,3)) }
        val id = archive.retain("role", "mine", source, true, "test", 100)
        val wire = Wire()
        val replica = CallReplica(app, "role", wire)
        val key = "visual:$id"
        val row = requireNotNull(replica.read(key))
        val packet = replica.pack(key, row)
        assertFalse(packet.has("response"))
        assertTrue(app.deleteDatabase("call_visual_archive.db"))
        assertTrue(CallVisualArchive.file(id).delete())
        replica.apply(key, null, replica.unpack(key, packet))
        assertEquals(100 + CallVisualArchive.RETENTION_MS, archive.get(id, "role", "mine").getLong("expires"))
        assertTrue(archive.due(Long.MAX_VALUE).isEmpty())
        assertNull(CallReplica(app, "other", wire).read(key))
        assertArrayEquals(source.readBytes(), CallVisualArchive.file(id).readBytes())
        source.delete()
    }
}
