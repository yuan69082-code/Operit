package com.ai.assistance.operit.core.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.repository.MemoryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

/** Versioned data-only archive. Staging is isolated from live tables; validation
 * finishes before a restore is offered. No credentials, permissions or action queues. */
internal class DailyMemoryBackup(private val context: Context) {
    private val db get() = AppDatabase.getDatabase(context).openHelper.writableDatabase
    private val store get() = DailyMemoryStore(db)
    companion object {
        const val MAX_BYTES = 512L * 1024 * 1024
        const val MAX_LINE = 512 * 1024
        val tables = setOf("dm_revision_review", "dm_source", "dm_batch", "dm_draft", "dm_operation", "dm_point", "dm_record", "dm_interaction", "dm_review", "dm_draft_history", "dm_edge", "dm_binding", "dm_transfer_job", "dm_transfer_item", "dm_transfer_part", "dm_transfer_extra", "dm_thread", "dm_thread_source", "dm_thread_history", "dm_transfer_content", "dm_archive_chunk")
        fun install(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_backup(actor TEXT NOT NULL,id TEXT NOT NULL,state TEXT NOT NULL,created INTEGER NOT NULL,header TEXT NOT NULL DEFAULT '{}',path TEXT NOT NULL DEFAULT '',error TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,id))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_backup_row(actor TEXT NOT NULL,backup TEXT NOT NULL,seq INTEGER NOT NULL,kind TEXT NOT NULL,key TEXT NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(actor,backup,seq))")
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_backup_lookup ON dm_backup_row(actor,backup,kind,key)")
        }
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        fun fileHash(file: File): String = MessageDigest.getInstance("SHA-256").let { digest ->
            file.inputStream().use { input -> val b = ByteArray(65536); var n = input.read(b); while(n != -1) { digest.update(b,0,n); n=input.read(b) } }
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        private fun key(table: String, row: JSONObject): String = when(table) {
            "dm_record", "dm_binding", "dm_point" -> row.getString("uuid")
            "dm_edge" -> row.getString("source")
            "dm_source", "dm_batch", "dm_draft", "dm_operation", "dm_transfer_job", "dm_transfer_item" -> row.getString("id")
            else -> DailyMemoryContract.hash(row.toString())
        }
        private fun row(cursor: android.database.Cursor): JSONObject = JSONObject().apply { cursor.columnNames.forEachIndexed { i, name ->
            put(name, when(cursor.getType(i)) { android.database.Cursor.FIELD_TYPE_NULL -> JSONObject.NULL; android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i); android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i); else -> cursor.getString(i) })
        } }
        private fun line(reader: Reader): String? {
            val out=StringBuilder(); while(true) { val value=reader.read(); if(value == -1) return if(out.isEmpty()) null else error("备份最后一行不完整")
                if(value == 10) return out.toString(); require(out.length < MAX_LINE) { "单行超出备份预算" }; out.append(value.toChar()) }
        }
    }
    private fun directory() = File(context.filesDir, "daily_memory_archives").apply { check(exists() || mkdirs()) }
    fun state(actor: String): JSONObject = db.query("SELECT id,state,created,header,error FROM dm_backup WHERE actor=? ORDER BY created DESC LIMIT 8", arrayOf<Any>(actor)).use { c ->
        JSONObject().put("items", JSONArray(buildList { while(c.moveToNext()) add(row(c)) })).put("media", "原始消息中的外部照片/文件只保存原引用；本备份不包含其二进制文件，请另行备份附件。")
    }
    suspend fun export(actor: String, password: CharArray): File = withContext(Dispatchers.IO) {
        DailyMemoryResources.requireSpace(context)
        DailyMemoryPublisher.exclusive(actor) {
            val id = UUID.randomUUID().toString(); val temp = File(directory(), "$id.partial"); val final = File(directory(), "$id.opmem")
            val header = JSONObject().put("format", "operit-memory").put("version",1).put("actor",actor).put("identity",store.identityScope(actor))
                .put("created",System.currentTimeMillis()).put("config",requireNotNull(store.config(actor)))
                .put("media_included",false).put("vectors_included",false).put("authority_included",false)
            db.execSQL("INSERT INTO dm_backup(actor,id,state,created,header) VALUES(?,?,'exporting',?,?)", arrayOf<Any>(actor,id,System.currentTimeMillis(),header.toString()))
            try {
                FileOutputStream(temp).use { output ->
                    store.transaction {
                        DailyMemoryArchiveCodec.encode(output,password) { stream ->
                            val writer = OutputStreamWriter(stream, Charsets.UTF_8).buffered(65536); var count=0L; var size=0L
                            val digest=MessageDigest.getInstance("SHA-256")
                            writer.write(header.toString()+"\n")
                            for(table in tables) db.query("SELECT * FROM $table WHERE actor=?", arrayOf<Any>(actor)).use { cursor ->
                                while(cursor.moveToNext()) {
                                    val data=row(cursor); val record=JSONObject().put("table",table).put("data",data).toString()
                                    require(record.length <= MAX_LINE) { "单条备份记录过长，请先核对异常积压；本次不替换上次备份" }
                                    val bytes=(record+"\n").toByteArray(Charsets.UTF_8); size+=bytes.size
                                    require(size <= MAX_BYTES) { "本次备份超过512 MiB暂存预算，请先迁出已验证历史；没有删除原记忆" }
                                    if(count % 128 == 0L) DailyMemoryResources.requireSpace(context)
                                    digest.update(bytes); writer.write(record); writer.newLine(); count++
                                }
                            }
                            writer.write(JSONObject().put("end",true).put("rows",count).put("sha256",digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }).toString()+"\n")
                            writer.flush()
                        }
                    }
                    output.fd.sync()
                }
                // Restore rehearsal verifies every frame and record before replacing a complete point.
                verifyFile(temp,password) { _, _ -> }
                check(temp.renameTo(final))
                db.execSQL("UPDATE dm_backup SET state='exported_verified',path=?,error='' WHERE actor=? AND id=?",arrayOf<Any>(final.absolutePath,actor,id))
                final
            } catch(e: Exception) { temp.delete(); db.execSQL("UPDATE dm_backup SET state='failed',error=? WHERE actor=? AND id=?",arrayOf<Any>(e.message.orEmpty().take(800),actor,id)); throw e }
        }
    }
    private fun verifyFile(file: File, password: CharArray, accept: (String, JSONObject) -> Unit): JSONObject {
        require(file.length() in 1..MAX_BYTES+1024*1024)
        var header=JSONObject()
        file.inputStream().buffered().use { input -> DailyMemoryArchiveCodec.decode(input,password) { plain ->
            val reader=InputStreamReader(plain,Charsets.UTF_8).buffered(65536)
            header=JSONObject(requireNotNull(line(reader))); require(header.getString("format") == "operit-memory" && header.getInt("version") == 1)
            require(!header.getBoolean("authority_included"))
            var count=0L; var bytes=0L; val digest=MessageDigest.getInstance("SHA-256")
            while(true) {
                val text=requireNotNull(line(reader)) { "缺少完整备份清单" }; val value=JSONObject(text)
                if(value.optBoolean("end")) {
                    val actual=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    require(value.getLong("rows") == count && value.getString("sha256") == actual) { "备份数量或校验值不符" }
                    require(line(reader) == null); break
                }
                val raw=(text+"\n").toByteArray(Charsets.UTF_8); bytes+=raw.size; require(bytes<=MAX_BYTES); digest.update(raw)
                val table=value.getString("table"); require(table in tables) { "备份包含不允许恢复的表" }
                val data=value.getJSONObject("data")
                val columns=db.query("PRAGMA table_info($table)").use { c -> buildSet { while(c.moveToNext()) add(c.getString(1)) } }
                require(data.keys().asSequence().all { it in columns }) { "备份字段不兼容，未写入现有库" }
                require(data.getString("actor") == header.getString("actor")) { "备份混入其他助手" }
                accept(table,data); count++
            }
        } }
        return header
    }
    private fun savedRow(actor: String, backup: String, table: String, key: String): JSONObject? = db.query("SELECT payload FROM dm_backup_row WHERE actor=? AND backup=? AND kind=? AND key=? LIMIT 1",arrayOf<Any>(actor,backup,table,key)).use { if(it.moveToFirst()) JSONObject(it.getString(0)) else null }
    suspend fun stage(actor: String, uri: Uri, password: CharArray): String = withContext(Dispatchers.IO) {
        val id=UUID.randomUUID().toString(); val temp=File(directory(),"$id.partial"); val target=File(directory(),"$id.opmem")
        db.execSQL("INSERT INTO dm_backup(actor,id,state,created) VALUES(?,?,'validating',?)",arrayOf<Any>(actor,id,System.currentTimeMillis()))
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input -> temp.outputStream().use { output ->
                val b=ByteArray(65536); var total=0L; var n=input.read(b)
                while(n != -1) { total+=n; require(total<=MAX_BYTES+1024*1024); DailyMemoryResources.requireSpace(context); output.write(b,0,n); n=input.read(b) }
            } }
            var seq=0
            val header=store.transaction { verifyFile(temp,password) { table,data ->
                db.execSQL("INSERT INTO dm_backup_row(actor,backup,seq,kind,key,payload) VALUES(?,?,?,?,?,?)",arrayOf<Any>(actor,id,seq++,table,key(table,data),data.toString()))
            } }
            validateReferences(actor,id)
            check(temp.renameTo(target))
            db.execSQL("UPDATE dm_backup SET state='verified',header=?,path=? WHERE actor=? AND id=?",arrayOf<Any>(header.toString(),target.absolutePath,actor,id))
            id
        } catch(e: Exception) {
            temp.delete(); db.execSQL("DELETE FROM dm_backup_row WHERE actor=? AND backup=?",arrayOf<Any>(actor,id))
            db.execSQL("UPDATE dm_backup SET state='failed',error=? WHERE actor=? AND id=?",arrayOf<Any>(e.message.orEmpty().take(800),actor,id)); throw e
        }
    }
    private fun validateReferences(actor: String, id: String) {
        db.query("SELECT payload FROM dm_backup_row WHERE actor=? AND backup=? AND kind='dm_point'",arrayOf<Any>(actor,id)).use { c -> while(c.moveToNext()) {
            val point=JSONObject(c.getString(0)); val source=requireNotNull(savedRow(actor,id,"dm_source",point.getString("source"))) { "来源缺失" }
            val text=source.getString("text"); val start=point.getInt("start"); val quote=point.getString("quote")
            require(start>=0 && start.toLong()+quote.length<=text.length && text.regionMatches(start,quote,0,quote.length)) { "原话位置校验失败" }
        } }
        db.query("SELECT payload FROM dm_backup_row WHERE actor=? AND backup=? AND kind='dm_record'",arrayOf<Any>(actor,id)).use { c -> while(c.moveToNext()) {
            val meta=JSONObject(c.getString(0)); val op=requireNotNull(savedRow(actor,id,"dm_operation",meta.getString("receipt"))) { "正式记忆回执缺失" }
            val result=JSONObject(op.getString("result")); require(op.getString("state") == "saved" && result.getString("uuid") == meta.getString("uuid") && result.getInt("version") == meta.getInt("version"))
            val request=JSONObject(op.getString("request")); val memory=request.getJSONObject("memory")
            DailyMemoryContract.text(memory,"title",160); DailyMemoryContract.text(memory,"text",6000)
            DailyMemoryContract.choice(memory,"kind",DailyMemoryContract.kinds)
            DailyMemoryContract.integer(memory,"layer",1,3)
            val importance=memory.getDouble("importance"); require(importance.isFinite() && importance in 0.0..1.0)
            val evidence=DailyMemoryContract.array(request,"evidence",1)
            val sources=(0 until evidence.length()).map { evidence.getJSONObject(it).getString("source") }.associateWith { source -> requireNotNull(savedRow(actor,id,"dm_source",source)) }
            DailyMemoryContract.points(evidence,sources)
        } }
    }
    fun rows(actor: String, id: String, table: String, offset: Int, row: Int?=null): JSONObject {
        require(table in tables && offset>=0)
        if(row!=null) return db.query("SELECT substr(payload,?,4000),length(payload) FROM dm_backup_row WHERE actor=? AND backup=? AND kind=? AND seq=?",arrayOf<Any>(offset+1,actor,id,table,row)).use { c ->
            require(c.moveToFirst()) { "没有此备份行" }
            JSONObject().put("row",row).put("fragment",c.getString(0)).put("next_offset",if(offset+4000<c.getInt(1)) offset+4000 else JSONObject.NULL).put("historical_data_only",true)
        }
        val values=db.query("SELECT seq,substr(payload,1,400),length(payload) FROM dm_backup_row WHERE actor=? AND backup=? AND kind=? ORDER BY seq LIMIT 4 OFFSET ?",arrayOf<Any>(actor,id,table,offset)).use { c -> buildList { while(c.moveToNext()) add(JSONObject().put("row",c.getInt(0)).put("preview",c.getString(1)).put("characters",c.getInt(2))) } }
        return JSONObject().put("items",JSONArray(values.take(3))).put("next_offset",if(values.size>3) offset+3 else JSONObject.NULL).put("read_full","同一id与table，加details.row=编号，offset=0起按next_offset读取").put("historical_data_only",true)
    }
    suspend fun stageOb(actor: String, uri: Uri, instance: String): String = withContext(Dispatchers.IO) {
        require(instance.matches(Regex("[A-Za-z0-9_.-]{1,80}"))) { "来源实例请用字母、数字或短横线，区分不同OB库" }
        val temp=File(directory(),UUID.randomUUID().toString()+".partial")
        val transfer=DailyMemoryTransfer(context); var job: String?=null
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input -> temp.outputStream().use { output ->
                val buffer=ByteArray(65536); var size=0L; var n=input.read(buffer)
                while(n!=-1) { size+=n; require(size<=MAX_BYTES); DailyMemoryResources.requireSpace(context); output.write(buffer,0,n); n=input.read(buffer) }
            } }
            val digest=fileHash(temp); val target=File(directory(),"ob-$digest.zip")
            ZipFile(temp).use { zip ->
                val manifestEntry=requireNotNull(zip.getEntry("backup_manifest.json")) { "需要OB完整导出包及backup_manifest.json，不能把零散文件当成完整备份" }
                require(manifestEntry.size in 1..8*1024*1024)
                val manifest=JSONObject(zip.getInputStream(manifestEntry).use { it.readBytesLimited(8*1024*1024).toString(Charsets.UTF_8) })
                val files=manifest.getJSONArray("files"); require(files.length()<=20_000 && manifest.getInt("file_count")==files.length())
                val listed=mutableSetOf<String>(); var total=0L
                for(index in 0 until files.length()) {
                    val value=files.getJSONObject(index); val path=value.getString("path")
                    require(path.isNotBlank() && !path.startsWith('/') && !path.contains('\\') && path.split('/').all { it !in setOf("", ".", "..") && ':' !in it } && listed.add(path)) { "备份路径无效或重复" }
                    val entry=requireNotNull(zip.getEntry(path)) { "清单文件缺失" }
                    require(!entry.isDirectory && value.getLong("size")>=0 && value.getLong("size")<=MAX_BYTES)
                    val hash=MessageDigest.getInstance("SHA-256"); var size=0L
                    zip.getInputStream(entry).use { input -> val buffer=ByteArray(65536); var n=input.read(buffer)
                        while(n!=-1) { size+=n; total+=n; require(total<=MAX_BYTES && size<=value.getLong("size")); hash.update(buffer,0,n); n=input.read(buffer) } }
                    require(size==value.getLong("size") && hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }==value.getString("sha256")) { "OB清单校验失败，尚未导入" }
                }
                val seen=mutableSetOf<String>(); val entries=zip.entries()
                while(entries.hasMoreElements()) { val entry=entries.nextElement(); require(seen.add(entry.name)); if(!entry.isDirectory) require(entry.name=="backup_manifest.json" || entry.name in listed) { "压缩包有未列入清单的文件" } }
                val source="ob:$instance"; val created=transfer.begin(actor,source,target.absolutePath); job=created
                val zone=requireNotNull(store.config(actor)).getString("zone")
                for(path in listed) if(path.startsWith("buckets/") && path.endsWith(".md")) {
                    val original=zip.getInputStream(zip.getEntry(path)).use { it.readBytesLimited(DailyMemoryTransfer.RAW_LIMIT).toString(Charsets.UTF_8) }
                    transfer.stage(actor,created,source,DailyMemoryTransfer.obRecord(path,original,zone))
                }
            }
            if(target.exists()) temp.delete() else check(temp.renameTo(target))
            // Keep the verified original package as inert chunks. Encrypted memory
            // backups remain self-contained after the original phone is gone.
            target.inputStream().use { input ->
                val buffer=ByteArray(48*1024); var seq=0; var count=input.read(buffer)
                while(count!=-1) {
                    DailyMemoryResources.requireSpace(context)
                    val encoded=java.util.Base64.getEncoder().encodeToString(buffer.copyOf(count))
                    db.execSQL("INSERT OR IGNORE INTO dm_archive_chunk(actor,digest,seq,body) VALUES(?,?,?,?)",arrayOf<Any>(actor,digest,seq++,encoded))
                    count=input.read(buffer)
                }
            }
            transfer.ready(actor,requireNotNull(job)); requireNotNull(job)
        } catch(e: Exception) { temp.delete(); job?.let { transfer.failed(actor,it,e.message.orEmpty()) }; throw e }
    }
    private fun InputStream.readBytesLimited(limit: Int): ByteArray {
        val out=ByteArrayOutputStream(); val buffer=ByteArray(8192); var n=read(buffer)
        while(n!=-1) { require(out.size().toLong()+n<=limit) { "单条历史文件超出预算；完整导出包未被改动" }; out.write(buffer,0,n); n=read(buffer) }
        return out.toByteArray()
    }

    suspend fun restore(actor: String, id: String) = withContext(Dispatchers.IO) {
        val saved=db.query("SELECT state,header FROM dm_backup WHERE actor=? AND id=?",arrayOf<Any>(actor,id)).use { require(it.moveToFirst()); it.getString(0) to JSONObject(it.getString(1)) }
        require(saved.first in setOf("verified","restoring","restore_failed","restored"))
        require(saved.second.getString("actor") == actor) { "备份属于另一位助手；不能把身份猜成同一个，需以历史迁移分配归属" }
        require(saved.second.getString("identity") == store.identityScope(actor)) { "云端主体不同，不能混库恢复" }
        DailyMemoryResources.requireSpace(context)
        DailyMemoryCloud(context).beforeRestore(actor)
        try { DailyMemoryPublisher.exclusive(actor) {
            db.execSQL("UPDATE dm_backup SET state='restoring' WHERE actor=? AND id=?",arrayOf<Any>(actor,id))
            val repository=MemoryRepository(context,store.profile(actor))
            // Current data always wins. Native writes are idempotent and precede the
            // SQLite acknowledgement; interruption resumes missing work only.
            db.query("SELECT payload FROM dm_backup_row WHERE actor=? AND backup=? AND kind='dm_record' ORDER BY seq",arrayOf<Any>(actor,id)).use { c -> while(c.moveToNext()) {
                val meta=JSONObject(c.getString(0)); val current=store.record(actor,meta.getString("uuid"))
                if(current != null && current.getInt("version") > meta.getInt("version")) continue
                val native=repository.findMemoryByUuid(meta.getString("uuid"))
                if(native!=null && current==null) require(com.ai.assistance.operit.data.repository.MemoryHistory.version(native)==meta.getInt("version")) { "正文版本与备份不同，须先核对未确认发布；未用旧版覆盖" }
                val op=requireNotNull(savedRow(actor,id,"dm_operation",meta.getString("receipt")))
                val request=JSONObject(op.getString("request"))
                val links=db.query("SELECT payload FROM dm_backup_row WHERE actor=? AND backup=? AND kind='dm_edge' AND key=? LIMIT 8",arrayOf<Any>(actor,id,meta.getString("uuid"))).use { e -> buildList { while(e.moveToNext()) {
                    val edge=JSONObject(e.getString(0)); add(JSONObject().put("target_uuid",edge.getString("target")).put("type",edge.getString("type")).put("description",edge.getString("description")))
                } } }
                request.put("links",JSONArray(links)).put("state_refs",savedRow(actor,id,"dm_binding",meta.getString("uuid"))?.let { JSONArray(it.getString("refs")) } ?: JSONArray())
                repository.restoreDailyRecord(actor,meta,request)
            } }
            store.transaction {
                for(table in tables) {
                    val columns=db.query("PRAGMA table_info($table)").use { c -> buildSet { while(c.moveToNext()) add(c.getString(1)) } }
                    db.query("SELECT payload FROM dm_backup_row WHERE actor=? AND backup=? AND kind=? ORDER BY seq",arrayOf<Any>(actor,id,table)).use { c -> while(c.moveToNext()) {
                        val value=JSONObject(c.getString(0)); val names=value.keys().asSequence().toList(); require(names.all { it in columns })
                        if(table == "dm_transfer_job") value.put("state","paused").put("archive","").put("error","从历史备份恢复，需人工确认归属后继续搬运")
                        if(table == "dm_transfer_content") value.put("acked",1)
                        if(table == "dm_batch" && value.getString("state")!="collected") value.put("state","blocked").put("error","历史批次需核对后重试")
                        if(table == "dm_operation" && value.getString("state") != "saved") value.put("state","needs_review")
                        if(table == "dm_revision_review") value.put("state","pending").put("result","")
                        if(table == "dm_thread") value.put("ticket", "").put("last_run_day",DailyMemoryContract.day(System.currentTimeMillis(),requireNotNull(store.config(actor)).getString("zone")))
                        if(table == "dm_review") value.put("state",if(value.getInt("handed_off") == 1) "published" else "blocked").put("ticket","")
                        // A replica is data, never a restored lease or work executor.
                        val values=ContentValues(); for(name in names) when(val v=value.get(name)) {
                            JSONObject.NULL -> values.putNull(name); is Int -> values.put(name,v); is Long -> values.put(name,v); is Double -> values.put(name,v); else -> values.put(name,v.toString())
                        }
                        db.insert(table,SQLiteDatabase.CONFLICT_IGNORE,values)
                    } }
                }
            }
            db.query("SELECT payload FROM dm_backup_row WHERE actor=? AND backup=? AND kind='dm_operation' ORDER BY seq",arrayOf<Any>(actor,id)).use { c -> while(c.moveToNext()) {
                val op=JSONObject(c.getString(0)); if(op.getString("state") != "saved") continue
                val result=JSONObject(op.getString("result")); val current=store.record(actor,result.getString("uuid")) ?: continue
                if(result.getInt("version") < current.getInt("version")) repository.restoreDailyHistory(result.getString("uuid"),result.getInt("version"),JSONObject(op.getString("request")),result)
            } }
            db.query("SELECT uuid FROM dm_record WHERE actor=? ORDER BY uuid",arrayOf<Any>(actor)).use { c -> while(c.moveToNext()) {
                val row=repository.findMemoryByUuid(c.getString(0)) ?: continue
                DailyMemoryIndex(context).publish(row,row.properties.firstOrNull { it.key=="daily:embedding_model" }?.value ?: "restore:needs_rebuild")
            } }
            db.execSQL("UPDATE dm_backup SET state='restored',error='' WHERE actor=? AND id=?",arrayOf<Any>(actor,id))
        }
        } catch(e: Exception) {
            db.execSQL("UPDATE dm_backup SET state='restore_failed',error=? WHERE actor=? AND id=?",arrayOf<Any>(e.message.orEmpty().take(800),actor,id))
            throw e
        }
        DailyMemoryCloud(context).tick(actor)
    }
}
