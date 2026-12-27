package com.ai.assistance.operit.core.companion

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Dns
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Reading source, delivered excerpt and personal note are distinct fields with distinct provenance. */
class ReadingRoom(private val context: Context, private val role: String) {
    private val store = CompanionStore(context)
    private val scope = "reading:$role"
    init { require(role.isNotBlank()) }
    val usesArchive get() = store.researchActive(role)
    fun sources(offset: Int = 0): List<JSONObject> = if (usesArchive) sourcePage(offset).getJSONArray("items").objects()
        else store.read(scope).optJSONArray("sources").objects()
    fun sourcePage(offset: Int = 0, query: String = ""): JSONObject {
        val page = if (usesArchive) store.withResearch(role) { it.researchPage("source", offset, query = query) }
            else legacyPage(sources().filter { query.isBlank() || it.toString().contains(query, true) }, offset)
        page.getJSONArray("items").objects().forEach { it.put("due", it.optBoolean("enabled") && it.optLong("checked") + it.getInt("hours") * 3_600_000L <= System.currentTimeMillis()) }
        return page
    }
    fun entries(history: Boolean = false, offset: Int = 0): List<JSONObject> {
        if (usesArchive) return entryPage(if (history) "history" else "queue", offset).getJSONArray("items").objects()
        val now = System.currentTimeMillis()
        return store.read(scope).optJSONArray("entries").objects().filter {
            if (history) it.optString("state") in setOf("read", "saved") else it.optString("state") == "queued" && it.optLong("expires") > now
        }.sortedByDescending { it.optLong("added") }
    }
    fun entryPage(state: String, offset: Int = 0, query: String = ""): JSONObject {
        require(state in setOf("queue", "history", "retained"))
        if (usesArchive) return store.withResearch(role) { it.researchPage("entry", offset, state = state, query = query) }
        return legacyPage((if (state == "retained") emptyList() else entries(state == "history")).filter { query.isBlank() || it.toString().contains(query, true) }, offset)
    }
    private fun legacyPage(rows: List<JSONObject>, offset: Int): JSONObject {
        require(offset >= 0)
        return JSONObject().put("items", JSONArray(rows.drop(offset).take(20))).put("total", rows.size)
            .put("next_offset", if (offset + 20 < rows.size) offset + 20 else JSONObject.NULL)
    }
    fun source(id: String): JSONObject = if (usesArchive) store.withResearch(role) { it.researchRow("source", id) ?: error("来源不存在") }
        else sources().firstOrNull { it.getString("id") == id } ?: error("来源不存在")
    fun versions(id: String, kind: String, offset: Int = 0): JSONObject {
        require(kind in setOf("source", "entry"))
        if (!usesArchive) return JSONObject().put("history", JSONArray()).put("history_total", 0).put("next_history_offset", JSONObject.NULL).put("notice", "旧版本未留存，不补造过去的进度或随记")
        return store.withResearch(role) { check(it.researchRow(kind, id) != null) { "资料不存在" }; it.researchHistory(kind, id, offset) }
    }
    private fun changeEntry(id: String, edit: (JSONObject) -> Unit): JSONObject = if (usesArchive) store.withResearch(role) {
        val row = it.researchRow("entry", id) ?: error("资料不存在或不属于当前助手")
        edit(row); it.researchWrite("entry", row)
    } else store.update("reading-entry:$role:$id", edit)
    /** The tool can explicitly choose both the source details and its subscription state. */
    fun saveSource(id: String?, title: String, kind: String, address: String, hours: Int, enabled: Boolean, parent: String? = null, actor: String = "user"): JSONObject =
        writeSource(id, title, kind, address, hours, enabled, parent, actor)

    /** An editor opened before a pause must not reactivate that source on save. */
    fun editSource(id: String?, title: String, kind: String, address: String, hours: Int): JSONObject =
        writeSource(id, title, kind, address, hours, enabled = null, parent = null, actor = "user")

    fun setSourceEnabled(id: String, enabled: Boolean): JSONObject = changeSource(id, "user") { row, _ ->
        if (row.opt("enabled") == enabled) return@changeSource false
        row.put("enabled", enabled)
        true
    }

    private fun writeSource(id: String?, title: String, kind: String, address: String, hours: Int,
        enabled: Boolean?, parent: String?, actor: String): JSONObject {
        require(title.length in 1..160 && hours in 1..168 && kind in setOf("rss", "topic")) { "请填写来源名称、类型和1–168小时的间隔" }
        require(address.length in 2..1500)
        if (kind == "rss") address.toHttpUrl().also { require(it.scheme in setOf("http", "https") && it.username.isEmpty() && it.password.isEmpty()) }
        return changeSource(id, actor) { row, exists ->
            val origin = parent?.takeIf { it.isNotBlank() } ?: row.optString("parent").takeIf { it.isNotBlank() }
            if (origin != null) {
                if (origin.startsWith("chat:")) {
                    require(BranchSprout.validOrigin(origin)) { "聊天来源写成 chat:YYYY-MM-DD" }
                    if (kind == "topic") BranchSprout.privacyProblem(address)?.let { throw IllegalArgumentException(it) }
                } else require(origin != row.getString("id") && exists(origin)) { "延伸自的来源不存在" }
                row.put("parent", origin)
            }
            if (enabled == null && id != null && row.optString("title") == title && row.optString("kind") == kind &&
                row.optString("address") == address && row.optInt("hours") == hours) return@changeSource false
            row.put("title", title).put("kind", kind).put("address", address).put("hours", hours)
            if (enabled != null || id == null) row.put("enabled", enabled ?: true)
            true
        }
    }

    private fun changeSource(id: String?, actor: String, edit: (JSONObject, (String) -> Boolean) -> Boolean): JSONObject {
        val sourceId = id ?: UUID.randomUUID().toString()
        fun newSource() = JSONObject().put("id", sourceId).put("checked", 0L)
        var changed = false
        // Use the migration lock order (state then legacy) through selection and writing.
        val result = store.syncLocked(SubjectStateBoundary.scope(role, "internal-state")) {
            if (usesArchive) store.withResearch(role) { archive ->
                archive.activityTransaction {
                    val old = archive.researchRow("source", sourceId)
                    require(id == null || old != null) { "来源不存在" }
                    val row = old ?: newSource()
                    changed = edit(row) { archive.researchRow("source", it) != null }
                    if (changed) archive.researchWrite("source", row.put("updated", System.currentTimeMillis()).put("updated_by", actor))
                    else row
                }
            } else {
                lateinit var row: JSONObject
                store.update(scope) { data ->
                    val sources = data.optJSONArray("sources").objects().toMutableList()
                    val old = sources.firstOrNull { it.getString("id") == sourceId }
                    require(id == null || old != null) { "来源不存在" }
                    require(old != null || sources.size < 60) { "来源最多60个" }
                    row = old ?: newSource()
                    changed = edit(row) { parent -> sources.any { it.getString("id") == parent } }
                    if (old == null) sources.add(row)
                    if (changed) data.put("sources", JSONArray(sources))
                }
                row
            }
        }
        if (changed) AssistantRoom.revision.updateValue()
        return result
    }

    /** 待读有效期：论坛帖子两天就凉了，普通材料留七天；也可以自己定 1–30 天。 */
    fun add(title: String, url: String, summary: String, source: String = "manual", days: Int? = null): JSONObject = synchronized(lock) {
        require(title.length in 1..200 && summary.length <= 12000)
        // hy 论坛走 MCP，没有网址，帖子只有编号：写成 hy:thread:编号，自动按论坛两天算
        val hyThread = HY_THREAD.matchEntire(url.trim())
        val keep = days ?: if (source == FORUM || hyThread != null) FORUM_DAYS else NORMAL_DAYS
        require(keep in 1..30) { "待读有效期须为1–30天" }
        val normalized = if (hyThread != null) "hy:thread:${hyThread.groupValues[1]}" else url.toHttpUrl().newBuilder().fragment(null).build().toString()
        val id = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray()).joinToString("") { "%02x".format(it) }
        val existing = if (usesArchive) store.withResearch(role) { it.researchRow("entry", id) ?: JSONObject() } else store.read("reading-entry:$role:$id")
        if (existing.has("id")) return@synchronized existing
        val now = System.currentTimeMillis()
        val result = JSONObject().put("id", id).put("owner", role).put("title", title).put("url", normalized)
            .put("summary", summary).put("source", if (hyThread != null) FORUM else source).put("added", now).put("expires", now + keep * 86_400_000L)
            .put("state", "queued").put("material", "summary").put("note", "")
        if (usesArchive) store.withResearch(role) { it.researchWrite("entry", result) }
        else store.update("reading-entry:$role:$id") { data -> result.keys().forEach { data.put(it, result.get(it)) } }
        index(result)
        return@synchronized result
    }

    private fun index(entry: JSONObject) {
        if (usesArchive) { AssistantRoom.revision.updateValue(); return }
        store.update(scope) { data ->
            val old = data.optJSONArray("entries").objects().filter { it.getString("id") != entry.getString("id") }
            val brief = JSONObject(entry.toString()).also { it.remove("body"); it.remove("page_blocks"); it.remove("summary"); it.remove("note"); it.remove("receipts") }
            val all = old + brief
            // Only the pending queue expires; read materials and notes remain on disk and in history.
            val history = all.filter { it.optString("state") in setOf("read", "saved") }
            val queue = all.filter { it.optString("state") == "queued" && it.optLong("expires") > System.currentTimeMillis() }.takeLast(200)
            data.put("entries", JSONArray(history + queue))
        }
        AssistantRoom.revision.updateValue()
    }
    fun entry(id: String): JSONObject = (if (usesArchive) store.withResearch(role) { it.researchRow("entry", id) ?: JSONObject() }
        else store.read("reading-entry:$role:$id")).also { check(it.has("id")) { "资料不存在或不属于当前助手" } }
    fun open(id: String, part: String, ai: Boolean): JSONObject = synchronized(lock) {
        require(part in setOf("summary", "body"))
        val data = entry(id)
        check(data.has(part)) { "尚未取得正文，请先 fetch；当前只有来源摘要" }
        if (ai) {
            changeEntry(id) {
                val level = if (part == "summary" && it.optString("delivered") == "partial") "partial"
                    else if (part == "summary") "summary" else it.getString("material")
                it.put("delivered", level).put("delivered_at", System.currentTimeMillis())
                if (it.optString("state") != "saved") it.put("state", "read")
            }.also { index(it) }
        }
        JSONObject().put("id", id).put("owner", role).put("title", data.getString("title")).put("url", data.getString("url"))
            .put("level", if (part == "summary") "summary" else data.getString("material")).put("content", data.getString(part))
            .put("note", data.optString("note")).put("fetched_at", data.optLong("fetched"))
    }
    fun note(id: String, text: String, ai: Boolean): JSONObject = synchronized(lock) {
        require(text.length <= 6000)
        val data = entry(id)
        if (ai) check(data.has("delivered_at")) { "先打开实际材料，再记录自己的随记" }
        changeEntry(id) {
            // User annotations are separate from the assistant's own reading reflection.
            val now = System.currentTimeMillis()
            it.put(if (ai) "note" else "user_note", text).put("state", "saved").put("noted_at", now)
                .put(if (ai) "ai_note_at" else "user_note_at", now)
            if (usesArchive) it.put("updated_by", if (ai) role else "user")
        }.also { index(it) }
    }
    fun skip(id: String) = synchronized(lock) {
        check(entry(id).optString("state") == "queued") { "已读材料与随记保留在历史中，无需从待读移开" }
        changeEntry(id) { it.put("state", "skipped") }.also { index(it) }
    }
    /** Current progress is separate from immutable versions for migrated continuous assistants. */
    fun progress(id: String, text: String): JSONObject {
        require(text.isNotBlank() && text.length <= 2000) { "进度须为1–2000字" }
        if (usesArchive) return store.withResearch(role) { archive ->
            val source = archive.researchRow("source", id) ?: error("来源不存在")
            source.put("progress", text).put("progress_at", System.currentTimeMillis()).put("updated", System.currentTimeMillis()).put("updated_by", role)
            archive.researchWrite("source", source).also { AssistantRoom.revision.updateValue() }
        }
        lateinit var result: JSONObject
        store.update(scope) { data ->
            val sources = data.optJSONArray("sources").objects()
            val source = sources.firstOrNull { it.getString("id") == id } ?: error("来源不存在")
            source.put("progress", text.trim()).put("progress_at", System.currentTimeMillis())
            result = source
            data.put("sources", JSONArray(sources))
        }
        AssistantRoom.revision.updateValue(); return result
    }
    fun checked(id: String) {
        if (usesArchive) {
            store.withResearch(role) { archive ->
                val source = archive.researchRow("source", id) ?: error("来源不存在")
                source.put("checked", System.currentTimeMillis()); archive.researchWrite("source", source)
            }
            return
        }
        store.update(scope) { data ->
            val sources = data.optJSONArray("sources").objects()
            val source = sources.firstOrNull { it.getString("id") == id } ?: error("来源不存在")
            source.put("checked", System.currentTimeMillis())
            data.put("sources", JSONArray(sources))
        }
    }
    fun due() = if (usesArchive) store.withResearch(role) { it.researchPage("source", 0, state = "enabled", due = System.currentTimeMillis()).getJSONArray("items").objects() }
        else sources().filter { it.optBoolean("enabled") && it.optLong("checked") + it.getInt("hours") * 3_600_000L <= System.currentTimeMillis() }

    private fun authorizeNetwork(ai: Boolean, chat: String) {
        // Calendar activities already use the normal tool permission pipeline. The old
        // exploration category switch must not veto an admitted appointment.
        if (PrivateTime(context).unified(role)) return
        if (!ai || !CompanionRuntime.isExplorationWake(chat)) return
        val exploration = ExplorationStore(context).read(role)
        check(ExplorationPolicy.enabled(exploration) && "web" in ExplorationPolicy.choices(exploration)) { "本轮探索未授权上网" }
    }
    suspend fun refresh(id: String, ai: Boolean, chat: String): JSONObject = withContext(Dispatchers.IO) {
        authorizeNetwork(ai, chat)
        val source = source(id)
        check(source.optBoolean("enabled") && source.getString("kind") == "rss") { "此来源已暂停或是需要通过搜索工具探索的话题" }
        val (url, xml) = download(source.getString("address"), if (ai) chat else null)
        currentCoroutineContext().ensureActive()
        authorizeNetwork(ai, chat)
        val feed = Jsoup.parse(xml, url, Parser.xmlParser())
        check(feed.select("rss, feed, RDF").isNotEmpty()) { "该地址没有返回 RSS 或 Atom" }
        var count = 0
        feed.select("item, entry").take(20).forEach { item ->
            val link = item.selectFirst("link[href]")?.attr("href") ?: item.selectFirst("link")?.text().orEmpty()
            val resolved = url.toHttpUrl().resolve(link)?.toString()
            val title = item.selectFirst("title")?.text().orEmpty().take(200)
            if (resolved != null && title.isNotBlank()) {
                val summary = Jsoup.parse(item.selectFirst("description, summary, content")?.text().orEmpty()).text().take(12000)
                add(title, resolved, summary, source.getString("id")); count++
            }
        }
        checked(id)
        JSONObject().put("items_seen", count).put("source", id).put("message", "新条目已去重放入待读；未自动发消息，也未标记助手已读")
    }
    suspend fun fetch(id: String, ai: Boolean, chat: String): JSONObject = withContext(Dispatchers.IO) {
        authorizeNetwork(ai, chat)
        val entry = entry(id)
        check(!entry.getString("url").startsWith("hy:")) { "hy 帖子没有网页，用 hy:get_thread 读正文" }
        val (url, html) = download(entry.getString("url"), if (ai) chat else null)
        currentCoroutineContext().ensureActive()
        authorizeNetwork(ai, chat)
        val blocks = ReadingPage.extract(html, url)
        val body = ReadingPage.text(blocks)
        check(body.isNotBlank()) { "网页未提供可读取的正文" }
        synchronized(lock) {
            changeEntry(id) {
                // A parsed page may omit dynamic/paywalled content; never label the original work fully read.
                it.put("body", body).put("page_blocks", blocks).put("material", "partial").put("fetched", System.currentTimeMillis()).put("resolved_url", url)
            }
            open(id, "body", ai)
        }
    }
    internal fun download(address: String, chat: String? = null): Pair<String, String> {
        val roam = chat?.let { CompanionRuntime.wanderSlot(context, it) }
        var url = address.toHttpUrl()
        repeat(5) {
            require(url.username.isEmpty() && url.password.isEmpty()) { "来源地址不能带账号密码" }
            if (roam != null) {
                val current = CompanionRuntime.wanderSlot(context, chat)
                check(current?.first == role && current.second.getString("id") == roam.second.getString("id") &&
                    WanderSettings.read(context, role).acceptsHost(url.host) &&
                    CompanionRuntime.toolTimeDenial(context, chat, "companion_reading", action = "fetch") == null)
                    { "该地址或跳转不在本次漫游允许的来源中" }
            }
            client.newCall(Request.Builder().url(url).header("User-Agent", "VioLife/Reading").build()).execute().use { response ->
                if (response.code in 300..399) {
                    url = url.resolve(requireNotNull(response.header("Location"))) ?: error("无效的跳转地址")
                } else {
                    check(response.isSuccessful) { "来源返回 HTTP ${response.code}" }
                    val body = requireNotNull(response.body)
                    val type = body.contentType()?.toString().orEmpty()
                    check(type.contains("text") || type.contains("xml") || type.contains("html")) { "此来源类型不支持直接阅读：$type" }
                    val bytes = body.byteStream().use { it.readBytesLimited(1_000_000) }
                    return url.toString() to bytes.toString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
                }
            }
        }
        error("来源跳转次数过多")
    }
    companion object {
        const val FORUM = "forum"
        const val FORUM_DAYS = 2
        private val HY_THREAD = Regex("hy:thread:(\\d{1,12})")
        const val NORMAL_DAYS = 7
        /** 还剩几小时过期，给待读列表看；已读的不过期，返回 null。 */
        fun hoursLeft(entry: JSONObject, now: Long = System.currentTimeMillis()): Long? =
            if (entry.optString("state") != "queued") null else maxOf(0L, (entry.optLong("expires") - now) / 3_600_000L)
        private val lock = Any()
        internal val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    InetAddress.getAllByName(hostname).toList().also { addresses ->
                        require(addresses.none { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isSiteLocalAddress || it.isMulticastAddress }) { "阅读角仅连接公开来源" }
                    }
            }).callTimeout(15, TimeUnit.SECONDS).build()
    }
}

private fun java.io.InputStream.readBytesLimited(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
    while (true) { val count = read(buffer); if (count < 0) break; require(out.size() + count <= max) { "来源超过1MB，请使用正常网页工具按需阅读" }; out.write(buffer, 0, count) }
    return out.toByteArray()
}
private fun kotlinx.coroutines.flow.MutableStateFlow<Long>.updateValue() { synchronized(this) { value += 1 } }
