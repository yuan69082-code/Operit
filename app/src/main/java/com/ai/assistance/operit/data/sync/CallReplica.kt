package com.ai.assistance.operit.data.sync

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.util.CallVisualArchive
import com.ai.assistance.operit.util.MediaPoolManager
import com.ai.assistance.operit.util.VoiceCallMessageText
import org.json.JSONObject
import java.io.File

/** Only committed call material travels. The microphone, playback, live captions, queued
 * analyses and the current call controller never have a representation in this domain. */
internal class CallReplica(
    private val context: Context, private val role: String, private val client: CompanionWire,
    private val database: () -> SupportSQLiteDatabase = { AppDatabase.getDatabase(context).openHelper.writableDatabase },
) : CompanionSource {
    override val domain = "calls"
    private val archive = CallVisualArchive(context)
    private val assets = CloudSyncAssets(context)
    private val refs = CallReferences(context)
    private val heard = context.getSharedPreferences("voice_note_listened", Context.MODE_PRIVATE)
    private val analysis = context.getSharedPreferences("voice_call_analysis", Context.MODE_PRIVATE)
    private val preferences = mapOf(
        "pref:green" to (analysis to "voice_green_bubbles"),
        "pref:tap" to (analysis to "voice_message_tap_to_record"),
        "pref:manual" to (context.getSharedPreferences("voice_call_input", Context.MODE_PRIVATE) to "manual")
    )

    private var through = 0L
    private var visuals = -1L
    private var photos = -1L
    private fun latest() = database().query("SELECT IFNULL(MAX(messageId),0) FROM messages").use {
        it.moveToFirst(); it.getLong(0)
    }
    override fun generation(): Long {
        val flags = preferences.values.fold(1L) { bits, (prefs, name) ->
            bits * 3 + if (!prefs.contains(name)) 0 else if (prefs.getBoolean(name, false)) 1 else 2
        }
        return (((latest() * 31 + CallVisualArchive.revision.get()) * 31 + heard.all.hashCode()) * 31 + flags) * 31 + CallReferences.edits.get()
    }
    override fun rescan() { through = 0; visuals = -1; photos = -1 }

    override fun keys(): List<String> {
        val keys = linkedSetOf<String>()
        keys.addAll(preferences.keys)
        val chats = database().query("SELECT id FROM chats WHERE characterCardId=? AND characterGroupId IS NULL",
            arrayOf(role)).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        for ((key, value) in heard.all) {
            val chat = key.substringBeforeLast('/')
            val at = key.substringAfterLast('/')
            if (value == true && chat in chats && chatId.matches(chat) && timestamp.matches(at)) keys.add("heard:$chat:$at")
        }
        val revision = CallVisualArchive.revision.get()
        if (visuals != revision) {
            for (id in archive.replicaIds(role)) keys.add("visual:$id")
        }
        // Backfill still available originals even for messages whose chat outbox was
        // acknowledged by an older version. Subsequent polls only inspect new rows.
        val end = latest()
        // A streamed reply can gain a photo after insertion without changing messageId.
        val edits = CallReferences.edits.get()
        if (end < through || photos != edits) through = 0
        if (end > through) {
            database().query("""SELECT m.sender,substr(m.content,1,160000) FROM messages m
                JOIN chats c ON m.chatId=c.id WHERE c.characterCardId=? AND c.characterGroupId IS NULL
                AND m.messageId>? AND m.messageId<=?
                AND ((m.sender='user' AND m.content LIKE '[语音通话%')
                  OR (m.sender='ai' AND instr(m.content,'![通话照片](')>0)) ORDER BY m.messageId""",
                arrayOf(role, through, end)).use { c ->
                while (c.moveToNext()) {
                    val text = c.getString(1)
                    if (c.getString(0) == "ai") refs.photos(text).forEach { keys.add("photo:$it") }
                    else {
                        directId(text)?.let { id ->
                            MediaPoolManager.archiveCallAudio(id)
                            keys.add("direct:$id")
                        }
                        refs.clips(text).forEach { keys.add("clip:$it") }
                    }
                }
            }
            through = end
        }
        if (photos != edits) {
            database().query("""SELECT substr(v.content,1,160000) FROM message_variants v JOIN chats c ON v.chatId=c.id
                WHERE c.characterCardId=? AND c.characterGroupId IS NULL AND instr(v.content,'![通话照片](')>0""",
                arrayOf(role)).use { c ->
                while (c.moveToNext()) refs.photos(c.getString(0)).forEach { keys.add("photo:$it") }
            }
            photos = edits
        }
        visuals = revision
        return keys.toList()
    }

    private fun heardKey(key: String): String {
        val parts = key.split(':')
        require(parts.size == 3 && parts[0] == "heard" && chatId.matches(parts[1]) && timestamp.matches(parts[2]))
        return parts[1] + "/" + parts[2]
    }

    private fun file(key: String): File {
        val id = key.substringAfter(':')
        val path = when (key.substringBefore(':')) {
            "visual" -> CallVisualArchive.file(id)
            "direct" -> CallVisualArchive.audioFile(id)
            "clip" -> refs.clip(id)
            "photo" -> refs.photo(id)
            else -> error("invalid_call_asset")
        }
        require(path.canonicalFile == File(requireNotNull(path.parentFile).canonicalFile, path.name))
        return path
    }

    override fun read(key: String): JSONObject? {
        preferences[key]?.let { (prefs, name) ->
            return if (prefs.contains(name)) JSONObject().put("value", prefs.getBoolean(name, false)) else null
        }
        if (key.startsWith("heard:")) return if (heard.getBoolean(heardKey(key), false))
            JSONObject().put("value", true) else null
        val source = file(key)
        val id = key.substringAfter(':')
        if (!source.isFile || source.length() !in 1..MAX) return null
        return if (key.startsWith("visual:")) archive.replicaRow(role, id) else JSONObject().put("bytes", source.length())
    }

    override suspend fun pack(key: String, row: JSONObject): JSONObject {
        if (key in preferences || key.startsWith("heard:")) return row
        val source = file(key)
        require(source.length() in 1..MAX)
        val hash = assets.hash(source)
        client.upload(hash, source)
        return JSONObject(row.toString()).put("sha256", hash)
    }

    override suspend fun unpack(key: String, row: JSONObject): JSONObject {
        if (key in preferences || key.startsWith("heard:")) return row
        val target = file(key)
        val hash = row.getString("sha256")
        require(hash.matches(Regex("[0-9a-f]{64}")))
        if (target.exists()) {
            // Immutable ids must never overwrite a different local photo or recording.
            check(target.isFile && target.length() in 1..MAX && assets.hash(target) == hash)
        } else {
            val dir = requireNotNull(target.parentFile)
            check(dir.isDirectory || dir.mkdirs())
            val tmp = File.createTempFile("receiving-", ".tmp", dir)
            try {
                client.download(hash, tmp)
                check(tmp.length() in 1..MAX && assets.hash(tmp) == hash)
                if (target.extension == "wav") assets.requireWave(tmp)
                check(!target.exists() && tmp.renameTo(target))
            } finally { tmp.delete() }
        }
        return JSONObject(row.toString()).apply { remove("sha256") }
    }

    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        requireNotNull(row)
        if (key.startsWith("visual:")) {
            archive.receive(role, key.substringAfter(':'), expected, row)
            return
        }
        if (key.startsWith("heard:")) {
            require(row.get("value") == true)
            val target = heardKey(key)
            // An incoming receipt may precede its chat. A pre-existing chat with the
            // same id in another assistant or a group must never be marked as heard.
            database().query("SELECT characterCardId,characterGroupId FROM chats WHERE id=?",
                arrayOf(target.substringBefore('/'))).use { c ->
                require(!c.moveToFirst() || (c.getString(0) == role && c.isNull(1)))
            }
            check(heard.edit().putBoolean(target, true).commit())
            return
        }
        preferences[key]?.let { (prefs, name) ->
            check(read(key)?.toString() == expected) { "companion_changed_locally" }
            check(prefs.edit().putBoolean(name, row.get("value") as Boolean).commit())
            return
        }
        check(read(key)?.toString() == row.toString())
    }

    companion object {
        private const val MAX = 64L shl 20
        private val chatId = Regex("[A-Za-z0-9_-]{1,128}")
        private val timestamp = Regex("[0-9]{1,19}")
        private fun directId(text: String): String? {
            if (!text.startsWith(VoiceCallMessageText.DIRECT_CALL)) return null
            return MediaLinkParser.extractMediaLinkTags(text).singleOrNull { it.type == "audio" }
                ?.id?.takeIf(CallVisualArchive.audioId::matches)
        }
    }
}

/** Match only the exact paths produced by the call recorder and archive_send. Paths
 * transmitted by a peer are never used to choose a local source or destination. */
internal class CallReferences(context: Context) {
    companion object { val edits = java.util.concurrent.atomic.AtomicLong() }
    private val recordings = context.getExternalFilesDir(null)?.resolve("voice_recordings")
    private val shared = context.filesDir.resolve("shared_photos")
    private val digits = Regex("[0-9]{1,20}")
    private val photos = Regex("""!\[通话照片]\(file://${Regex.escape(shared.path)}/(${CallVisualArchive.audioId.pattern})\.jpg\)""")
    private val clips = recordings?.let { Regex("""(?m)^【语音文件】${Regex.escape(it.path)}/retained-live-([0-9]{1,20})\.wav$""") }
    private val wirePhoto = Regex("""!\[通话照片]\(operit-call://photo/(${CallVisualArchive.audioId.pattern})\)""")
    private val wireClip = Regex("""(?m)^【语音文件】operit-call://clip/([0-9]{1,20})$""")

    fun clip(id: String): File {
        require(digits.matches(id))
        return requireNotNull(recordings).resolve("retained-live-$id.wav")
    }
    fun photo(id: String): File {
        require(CallVisualArchive.audioId.matches(id))
        return shared.resolve("$id.jpg")
    }
    fun photos(text: String) = photos.findAll(text).map { it.groupValues[1] }
    fun clips(text: String) = if (text.startsWith("[语音通话转写]"))
        clips?.findAll(text).orEmpty().map { it.groupValues[1] } else emptySequence()
    fun encode(text: String): String {
        if (text.startsWith("[语音通话转写]") && clips != null)
            return clips.replace(text) { "【语音文件】operit-call://clip/${it.groupValues[1]}" }
        return photos.replace(text) {
            edits.incrementAndGet()
            "![通话照片](operit-call://photo/${it.groupValues[1]})"
        }
    }
    fun decode(text: String): String {
        if (text.startsWith("[语音通话转写]"))
            return wireClip.replace(text) { "【语音文件】${clip(it.groupValues[1])}" }
        return wirePhoto.replace(text) { "![通话照片](file://${photo(it.groupValues[1])})" }
    }
}
