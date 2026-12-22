package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import org.json.JSONArray
import org.json.JSONObject

/** A derived review inbox. Completed decisions sync by memory revision;
 * review never restores state authority or replays the actions described by history. */
internal class DailyMemoryRevisionReview(private val db: SupportSQLiteDatabase) {
    constructor(context: Context):this(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    companion object {
        const val rules="记忆修订后的关联复核：revision_reviews分页看待办，revision_review用id取原关联及当前记忆。revision_dependencies用id及offset分页查实际采用过此记忆来源的记录；先读取相关理解/便签/精华的现版本，判断是否受影响；需要改时沿原状态报告或原工具提交，不能从记忆直接改人格或重放动作。revision_decision用id及details:{memory_version:刚读到的最新记忆版本,reason:核对说明,results:[{kind,id,decision:keep|changed,version:原模块当前版本,reason}]}关闭复核。changed须已经在原模块保存成功；keep说明为何仍成立。每轮只带3个索引，原文按需读；双机共享已完成的复核回执，后续修订仍须单独复核，旧备份不恢复已核对资格。"
        fun install(db:SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_revision_review (actor TEXT NOT NULL,id TEXT NOT NULL,uuid TEXT NOT NULL,version INTEGER NOT NULL,refs TEXT NOT NULL,links TEXT NOT NULL,state TEXT NOT NULL DEFAULT 'pending',result TEXT NOT NULL DEFAULT '',PRIMARY KEY(actor,id))")
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_revision_pending ON dm_revision_review(actor,state,uuid,version)")
        }
    }
    fun enqueue(actor:String,uuid:String,version:Int,refs:JSONArray,links:JSONArray) {
        if(version<2) return
        require(refs.length()<=16 && links.length()<=16)
        db.execSQL("INSERT OR IGNORE INTO dm_revision_review(actor,id,uuid,version,refs,links) VALUES(?,?,?,?,?,?)",
            arrayOf<Any>(actor,"$uuid:$version",uuid,version,refs.toString(),links.toString()))
    }
    fun page(actor:String,offset:Int=0,limit:Int=12):JSONObject {
        require(offset>=0 && limit in 1..12)
        val rows=db.query("SELECT q.id,q.uuid,q.version,r.version FROM dm_revision_review q JOIN dm_record r ON r.actor=q.actor AND r.uuid=q.uuid AND r.version>=q.version WHERE q.actor=? AND q.state='pending' ORDER BY q.uuid,q.version LIMIT ? OFFSET ?",arrayOf<Any>(actor,limit+1,offset)).use { c ->
            buildList { while(c.moveToNext()) add(JSONObject().put("id",c.getString(0)).put("uuid",c.getString(1)).put("changed_version",c.getInt(2)).put("current_version",c.getInt(3))) }
        }
        return JSONObject().put("items",JSONArray(rows.take(limit))).put("next_offset",if(rows.size>limit) offset+limit else JSONObject.NULL)
    }
    fun get(actor:String,id:String,chat:String?=null):JSONObject = db.query("SELECT uuid,version,refs,links,state,result FROM dm_revision_review WHERE actor=? AND id=?",arrayOf<Any>(actor,id)).use { c ->
        if (!c.moveToFirst()) throw DailyMemoryContract.Issue("id", "没有本助手的该复核项，先查 revision_reviews")
        val current=requireNotNull(DailyMemoryStore(db).record(actor,c.getString(0)))
        require(current.getInt("version")>=c.getInt(1)) { "该次修订尚未确认发布" }
        JSONObject().put("id",id).put("uuid",c.getString(0)).put("changed_version",c.getInt(1)).put("current_version",current.getInt("version"))
            .apply {
                if (chat != null && c.getString(4) == "pending" && c.getInt(1) == current.getInt("version")) {
                    val index = DailyMemoryIndex(db)
                    index.row(actor, c.getString(0))?.let { put("comparison", index.comparison(actor, chat, it)) }
                }
            }
            .put("related_state",JSONArray(c.getString(2))).put("historical_outgoing_links",JSONArray(c.getString(3))).put("state",c.getString(4))
            .put("result",c.getString(5)).put("next","用get/history读修订，用links分页查相关记忆（含入向）；用原模块读取关联状态和便签、精华。此列表是复核线索，不断言它们已经过时。")
    }
    fun dependencies(context:Context,actor:String,id:String,offset:Int):JSONObject {
        val item=get(actor,id)
        val rows=com.ai.assistance.operit.core.companion.CompanionStore(context).memoryDependencyPage(actor,item.getString("uuid"),offset)
        return JSONObject().put("items",JSONArray(rows.take(8))).put("next_offset",if(rows.size>8) offset+8 else JSONObject.NULL)
            .put("meaning","当前记录中实际保存了该记忆标识或来源；只代表需要核对，不自动判定过时。精华用companion_life essence_get，其余用companion_internal_state get对应section。")
    }
    fun decide(context:Context,actor:String,id:String,details:JSONObject):JSONObject = DailyMemoryStore(db).transaction {
        DailyMemoryContract.keys(details,setOf("memory_version","reason","results"))
        val item=get(actor,id)
        val latest=DailyMemoryContract.integer(details,"memory_version",1,Int.MAX_VALUE.toLong()).toInt()
        if (item.getString("state") == "reviewed") {
            val store = DailyMemoryStore(db)
            if (store.canonical(JSONObject(item.getString("result"))) != store.canonical(details))
                throw DailyMemoryContract.Issue("id", "该复核已完成，不能覆盖原回执。请查 revision_review。")
            return@transaction JSONObject().put("saved", true).put("id", id).put("memory_version", latest).put("replayed", true)
        }
        if (latest != item.getInt("current_version")) throw DailyMemoryContract.Issue("memory_version", "记忆又更新了，请读取最新版本后复核")
        DailyMemoryContract.text(details,"reason",1200)
        val results=DailyMemoryContract.array(details,"results",max=32)
        val supplied=mutableSetOf<String>()
        for(i in 0 until results.length()) {
            val r=results.getJSONObject(i)
            DailyMemoryContract.keys(r,setOf("kind","id","decision","version","reason"))
            val kind=DailyMemoryContract.choice(r,"kind",DailyMemoryBindings.kinds+"memory"+"essence"+"feedback")
            val target=DailyMemoryContract.text(r,"id",200)
            require(supplied.add("$kind:$target")) { "同一关联只填写一次" }
            DailyMemoryContract.text(r,"reason",800)
            val decision=DailyMemoryContract.choice(r,"decision",setOf("keep","changed"))
            val version=DailyMemoryContract.integer(r,"version",1,Int.MAX_VALUE.toLong()).toInt()
            val actual=when(kind) {
                "memory" -> DailyMemoryStore(db).record(actor,target)?.optInt("version")
                "essence" -> { require(target=="current"); com.ai.assistance.operit.core.companion.PrivateTime(context).essence(actor).optInt("version") }
                else -> DailyMemoryBindings(context).current(actor,kind,target)?.optInt("version")
            }
            require(actual==version) { "关联记录未保存成功或版本已变，请查原模块回执" }
            val refs=item.getJSONArray("related_state")
            val previous=(0 until refs.length()).map { refs.getJSONObject(it) }.filter { it.getString("kind")==kind && it.getString("id")==target }.maxOfOrNull { it.getInt("version") }
            if(decision=="changed" && previous!=null) require(version>previous) { "changed必须对应原模块的新版本；没改时填写keep及理由" }
        }
        val refs=item.getJSONArray("related_state")
        for(i in 0 until refs.length()) {
            val ref=refs.getJSONObject(i)
            require("${ref.getString("kind")}:${ref.getString("id")}" in supplied) { "还有明确关联的原状态未核对" }
        }
        // Explicit receipt is data only. A later revision receives its own pending item.
        db.execSQL("UPDATE dm_revision_review SET state='reviewed',result=? WHERE actor=? AND id=?",arrayOf<Any>(details.toString(),actor,id))
        JSONObject().put("saved",true).put("id",id).put("memory_version",latest).put("meaning","复核结果已保存；没有改写其他模块或重放任何操作")
    }.also { if (!it.optBoolean("replayed")) MemoryReplica.reviewChanges.incrementAndGet() }
}
