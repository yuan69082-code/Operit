package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.companion.SubjectLife
import com.ai.assistance.operit.data.db.AppDatabase
import org.json.JSONArray
import org.json.JSONObject

/** A cross-day conversation/review bookmark, not another goal or action engine. */
internal class DailyMemoryThreads(private val db: SupportSQLiteDatabase) {
    constructor(context: Context): this(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    private val store=DailyMemoryStore(db)
    companion object {
        const val PREFIX="memory-thread:"
        fun install(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_thread(actor TEXT NOT NULL,id TEXT NOT NULL,version INTEGER NOT NULL,payload TEXT NOT NULL,state TEXT NOT NULL,review_date TEXT NOT NULL,carry_date TEXT NOT NULL,last_run_day TEXT NOT NULL DEFAULT '',ticket TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,id))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_thread_history(actor TEXT NOT NULL,id TEXT NOT NULL,version INTEGER NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(actor,id,version))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_thread_source(actor TEXT NOT NULL,thread TEXT NOT NULL,kind TEXT NOT NULL,target TEXT NOT NULL,PRIMARY KEY(actor,thread,kind,target))")
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_thread_run(actor TEXT NOT NULL,day TEXT NOT NULL,count INTEGER NOT NULL,PRIMARY KEY(actor,day))")
        }
        val rules="""[跨日未结事项]
            上下文是最新有效摘要、近期原话和少量话题衔接；记忆池仍按自然日期。23:59开始、00:09结束的同一话题用同一thread_id关联两日来源/池条目，不另造一次经历，也不等结束才保存原话。
            thread_list分页查未结，thread_get读一张卡和分页原文/池索引。先核对后续原话或上下文，不能把用户暂时没回复自动认定为没聊完；不反复问已经能查到的事。
            thread_save按固定格式提交。kind=conversation是话未聊完，affair是事未解决；affair的目标、便签、安排仍走原工具，用state_refs关联已有记录，不在这里执行/替换它们。
            state=open|waiting|ready|closed：open继续中，waiting等待用户/外部，ready这一段已结束待一起筛选，closed本轮已妥当收尾。关闭前关联池条目必须都有明确处理决定。不同日期来源保留原时间。
            horizon=short|long只是复核节奏，不是重要度和保留期限。review_date必须为明确YYYY-MM-DD；凌晨整理昨日时，今天就是本次整理日期，不能反复写模糊的明天。可以几天、几个月、几年后核对，但到期不代表解决，断联不扣记忆权重。
            carry_today=true只把简短衔接加入今天上下文；不是把整件事置顶。每轮最多3张简况，其余按索引读取。长期强目标仍由已有常驻便签维持。需要用户时在合适时机接话，不为清空队列追问或自动完成。
        """.trimIndent()
    }
    private fun today(actor: String, now: Long)=DailyMemoryContract.day(now,requireNotNull(store.config(actor)).getString("zone"))
    private fun current(actor: String,id: String): JSONObject? = db.query("SELECT version,payload,last_run_day,ticket FROM dm_thread WHERE actor=? AND id=?",arrayOf<Any>(actor,id)).use {
        if(!it.moveToFirst()) null else JSONObject(it.getString(1)).put("version",it.getInt(0)).put("last_run_day",it.getString(2)).put("ticket",it.getString(3))
    }
    fun list(actor: String, offset: Int=0, dueOnly: Boolean=false, now: Long=System.currentTimeMillis()): JSONObject {
        require(offset>=0)
        val day=today(actor,now)
        val rows=db.query("SELECT id,version,payload FROM dm_thread WHERE actor=? AND state!='closed' AND (?=0 OR review_date<=?) ORDER BY review_date,id LIMIT 13 OFFSET ?",arrayOf<Any>(actor,if(dueOnly) 1 else 0,day,offset)).use { c -> buildList { while(c.moveToNext()) {
            val value=JSONObject(c.getString(2)); add(JSONObject().put("id",c.getString(0)).put("version",c.getInt(1)).put("title",value.getString("title"))
                .put("summary",value.getString("summary").take(160)).put("kind",value.getString("kind")).put("state",value.getString("state")).put("horizon",value.getString("horizon")).put("review_date",value.getString("review_date")))
        } } }
        return JSONObject().put("items",JSONArray(rows.take(12))).put("next_offset",if(rows.size>12) offset+12 else JSONObject.NULL).put("today",day)
    }
    fun get(actor: String,id: String,offset: Int): JSONObject {
        require(offset>=0)
        val row=current(actor,id) ?: throw DailyMemoryContract.Issue("id", "没有本助手的该未结事项，先查 thread_list")
        val refs=db.query("SELECT kind,target FROM dm_thread_source WHERE actor=? AND thread=? ORDER BY kind,target LIMIT 13 OFFSET ?",arrayOf<Any>(actor,id,offset)).use { c -> buildList { while(c.moveToNext()) add(JSONObject().put("kind",c.getString(0)).put("id",c.getString(1))) } }
        return row.put("id",id).put("references",JSONArray(refs.take(12))).put("next_offset",if(refs.size>12) offset+12 else JSONObject.NULL).put("rules",rules)
    }
    internal fun validate(actor: String,id: String,input: JSONObject, now: Long): JSONObject {
        require(id.length in 1..160)
        DailyMemoryContract.keys(input,setOf("expected_version","title","summary","kind","state","horizon","review_date","carry_today","state_refs","source_ids","draft_ids","reason"))
        val expected=DailyMemoryContract.integer(input,"expected_version",0,Int.MAX_VALUE.toLong()-1).toInt()
        DailyMemoryContract.text(input,"title",160); DailyMemoryContract.text(input,"summary",600); DailyMemoryContract.text(input,"reason",800)
        DailyMemoryContract.choice(input,"kind",setOf("conversation","affair")); DailyMemoryContract.choice(input,"horizon",setOf("short","long"))
        val state=DailyMemoryContract.choice(input,"state",setOf("open","waiting","ready","closed"))
        DailyMemoryContract.date(input, "review_date")
        if (input.opt("carry_today") !is Boolean) throw DailyMemoryContract.Issue("carry_today", "请填布尔值 true 或 false")
        val sources=DailyMemoryContract.array(input,"source_ids",max=12); val drafts=DailyMemoryContract.array(input,"draft_ids",max=12)
        require(sources.length()+drafts.length()>0 || current(actor,id)!=null) { "创建未结卡要关联实际来源或池条目，不能凭空制造未完成事项" }
        for(i in 0 until sources.length()) store.source(actor,sources.getString(i))
        for(i in 0 until drafts.length()) store.draft(actor,drafts.getString(i))
        DailyMemoryContract.array(input,"state_refs",max=8)
        if(state=="closed") {
            val pending=db.query("SELECT 1 FROM dm_thread_source s JOIN dm_draft d ON d.actor=s.actor AND d.id=s.target WHERE s.actor=? AND s.thread=? AND s.kind='draft' AND d.state='pending' LIMIT 1",arrayOf<Any>(actor,id)).use { it.moveToFirst() }
            require(!pending && (0 until drafts.length()).all { store.draft(actor,drafts.getString(it)).getString("state")!="pending" }) { "关联池条目仍未处理；先核对入库回执或明确暂存，不能把未结直接划掉" }
        }
        val old=current(actor,id)
        require((old?.getInt("version") ?: 0)==expected) { "未结卡已更新，先thread_get读取最新版本" }
        return JSONObject().put("id",id).put("version",expected+1).put("details",JSONObject(input.toString())).put("carry_date",if(input.getBoolean("carry_today")) today(actor,now) else "")
    }
    suspend fun save(context: Context, actor: String,id: String,input: JSONObject,now: Long=System.currentTimeMillis()): JSONObject {
        val cloud=DailyMemoryCloud(context); cloud.ensureWriter(actor)
        val expected=DailyMemoryContract.integer(input,"expected_version",0,Int.MAX_VALUE.toLong()-1).toInt()
        val old=current(actor,id)
        if(old?.getInt("version")==expected+1) {
            val clean=JSONObject(old.toString()); listOf("version","last_run_day","ticket").forEach(clean::remove)
            if(store.canonical(clean)==store.canonical(input)) return get(actor,id,0).put("saved",true).put("replayed",true)
        }
        val operation="thread:$id:$expected"
        val original=cloud.originalPayload(actor,"import",operation)
        val packet=if(original!=null) {
            require(store.canonical(original.getJSONObject("details"))==store.canonical(input)) { "原提交已经固定，先核对原回执" }; original
        } else validate(actor,id,input,now).put("type","thread").also { value ->
            val ids=input.getJSONArray("source_ids")
            value.put("sources",JSONArray((0 until ids.length()).map { DailyMemoryCloud.source(store.source(actor,ids.getString(it))) }))
        }
        if(input.getJSONArray("state_refs").length()>0) DailyMemoryBindings(context).validate(actor,input.getJSONArray("state_refs"))
        val accepted=cloud.commit(actor,"import",operation,packet)?.getJSONObject("payload") ?: packet
        receive(actor,accepted)
        return get(actor,id,0).put("saved",true)
    }
    fun receive(actor: String, packet: JSONObject) = store.transaction {
        val id=packet.getString("id"); val version=packet.getInt("version"); val data=packet.getJSONObject("details")
        val sources=packet.getJSONArray("sources"); require(sources.length()<=12)
        for(i in 0 until sources.length()) store.putSource(actor,sources.getJSONObject(i))
        val old=current(actor,id)
        if(old!=null && old.getInt("version")>=version) return@transaction
        require((old?.getInt("version") ?: 0)==version-1) { "未结卡版本缺失，先同步前序数据" }
        db.execSQL("INSERT OR IGNORE INTO dm_thread_history(actor,id,version,payload) SELECT actor,id,version,payload FROM dm_thread WHERE actor=? AND id=?",arrayOf<Any>(actor,id))
        db.execSQL("INSERT OR REPLACE INTO dm_thread(actor,id,version,payload,state,review_date,carry_date) VALUES(?,?,?,?,?,?,?)",arrayOf<Any>(actor,id,version,data.toString(),data.getString("state"),data.getString("review_date"),packet.getString("carry_date")))
        for((field,kind) in listOf("source_ids" to "source","draft_ids" to "draft")) {
            val values=data.getJSONArray(field)
            for(i in 0 until values.length()) db.execSQL("INSERT OR IGNORE INTO dm_thread_source(actor,thread,kind,target) VALUES(?,?,?,?)",arrayOf<Any>(actor,id,kind,values.getString(i)))
        }
    }
    fun carry(actor: String,now: Long): JSONObject {
        val day=today(actor,now)
        val rows=db.query("SELECT id,payload FROM dm_thread WHERE actor=? AND state!='closed' AND carry_date=? ORDER BY review_date,id LIMIT 4",arrayOf<Any>(actor,day)).use { c -> buildList { while(c.moveToNext()) {
            val value=JSONObject(c.getString(1)); add(JSONObject().put("id",c.getString(0)).put("kind",value.getString("kind")).put("summary",value.getString("summary").take(160)).put("state",value.getString("state")))
        } } }
        return JSONObject().put("items",JSONArray(rows.take(3))).put("more",rows.size>3).put("lookup","companion_memory thread_list/thread_get")
    }
    fun next(actor: String, chat: String,now: Long): SubjectLife.Work? = store.transaction {
        if(!store.enabled(actor) || !DailyMemoryCloud.mayWork(db,actor)) return@transaction null
        val day=today(actor,now)
        val count=db.query("SELECT count FROM dm_thread_run WHERE actor=? AND day=?",arrayOf<Any>(actor,day)).use { if(it.moveToFirst()) it.getInt(0) else 0 }
        if(count>=3) return@transaction null
        val id=db.query("SELECT id FROM dm_thread WHERE actor=? AND state!='closed' AND review_date<=? AND last_run_day!=? AND ticket='' ORDER BY review_date,id LIMIT 1",arrayOf<Any>(actor,day,day)).use { if(it.moveToFirst()) it.getString(0) else null } ?: return@transaction null
        val ticket=PREFIX+java.util.UUID.randomUUID().toString()
        db.execSQL("UPDATE dm_thread SET ticket=?,last_run_day=? WHERE actor=? AND id=?",arrayOf<Any>(ticket,day,actor,id))
        db.execSQL("INSERT OR REPLACE INTO dm_thread_run(actor,day,count) VALUES(?,?,?)",arrayOf<Any>(actor,day,count+1))
        SubjectLife.Work(actor,chat,ticket,rules+"\n本次核对thread_id=$id；先thread_get。今天=$day。核对后续来源，已结束就连同跨日片段筛选；需要继续等待则写明确复核日期，不重复打扰用户。")
    }
    fun finish(actor: String,ticket: String) = db.execSQL("UPDATE dm_thread SET ticket='' WHERE actor=? AND ticket=?",arrayOf<Any>(actor,ticket))
    fun recover(actor: String) = db.execSQL("UPDATE dm_thread SET ticket='' WHERE actor=?",arrayOf<Any>(actor))
}
