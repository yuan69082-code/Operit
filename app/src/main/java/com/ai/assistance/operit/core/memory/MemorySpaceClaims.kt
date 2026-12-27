package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A manual library does not become vacant when its card starts using daily memory.
 * Keep evidence of an observed overlap, even after one of the cards is moved or
 * removed. A mixed ObjectBox library has no trustworthy per-record owner. */
internal class MemorySpaceClaims private constructor(
    private val owners: Map<String, Set<String>>, private val mixed: Set<String>
) {
    fun allows(actor: String, profile: String): Boolean {
        if (actor.isBlank() || profile.isBlank() || profile in mixed) return false
        if (profile.startsWith("assistant_") && profile != "assistant_$actor") return false
        if (profile.startsWith("daily_") && profile != DailyMemoryContract.profile(actor)) return false
        return owners[profile].orEmpty().all { it == actor }
    }

    fun vacant(profile: String) = profile.isNotBlank() && profile !in mixed && profile !in owners

    fun unclaimed(profile: String) = vacant(profile) && !profile.startsWith("assistant_") && !profile.startsWith("daily_")

    fun requireOwner(actor: String, profile: String) {
        require(allows(actor, profile)) { "这座记忆库有其他助手的归属记录。原资料已保留，请选择独立库。" }
    }

    companion object {
        fun install(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS dm_legacy_conflict(profile TEXT PRIMARY KEY)")
        }

        /** Recheck the binding, not merely ownership. A card may have switched
         * while a legacy retrieval or a rebuild was suspended. */
        suspend fun requireBinding(context: Context, actor: String, profile: String): String {
            val bindings = CharacterCardManager.getInstance(context).memoryBindings()
            require(bindings[actor] == profile) { "助手的记忆库已切换，请重新读取。" }
            if (profile != DailyMemoryContract.profile(actor)) read(context, bindings).requireOwner(actor, profile)
            return profile
        }

        suspend fun refresh(context: Context): MemorySpaceClaims =
            read(context, CharacterCardManager.getInstance(context).memoryBindings())

        suspend fun read(context: Context, bindings: Map<String, String>, remember: Boolean = true) = withContext(Dispatchers.IO) {
            read(AppDatabase.getDatabase(context).openHelper.writableDatabase, bindings, remember)
        }

        fun read(db: SupportSQLiteDatabase, bindings: Map<String, String>, remember: Boolean = true): MemorySpaceClaims {
            val owners = mutableMapOf<String, MutableSet<String>>()
            val mixed = mutableSetOf<String>()
            db.query("SELECT profile FROM dm_legacy_conflict").use { c ->
                while (c.moveToNext()) mixed.add(c.getString(0))
            }
            db.query("""SELECT actor,profile FROM dm_config
                UNION SELECT actor,legacy_profile FROM dm_config WHERE legacy_profile!=''
                UNION SELECT actor,substr(source,8) FROM dm_transfer_job WHERE source GLOB 'operit:?*'""").use { c ->
                while (c.moveToNext()) owners.getOrPut(c.getString(1)) { mutableSetOf() }.add(c.getString(0))
            }
            val recorded = owners.keys.toSet()
            bindings.forEach { (actor, profile) -> owners.getOrPut(profile) { mutableSetOf() }.add(actor) }
            // Ordinary pre-migration cards can still be split by ensureIndependentSettings.
            // Preserve an ambiguity only where a historical link would otherwise survive it.
            for (profile in recorded) {
                if (owners.getValue(profile).size > 1 && mixed.add(profile) && remember) {
                    db.execSQL("INSERT OR IGNORE INTO dm_legacy_conflict(profile) VALUES(?)", arrayOf<Any>(profile))
                }
            }
            return MemorySpaceClaims(owners, mixed)
        }

        /** Only old local imports carry a profile. An OB archive or a remote original
         * fragment without a local job must continue to use its own actor-scoped lookup. */
        fun requireJob(db: SupportSQLiteDatabase, actor: String, job: String) {
            val source = db.query("SELECT source FROM dm_transfer_job WHERE actor=? AND id=?",
                arrayOf<Any>(actor, job)).use { if (it.moveToFirst()) it.getString(0) else null }
            if (source != null && source.startsWith("operit:")) {
                read(db, emptyMap()).requireOwner(actor, source.removePrefix("operit:"))
            }
        }

        suspend fun requireOrigins(context: Context, actor: String, chats: List<String>) {
            val items = chats.filter { it.startsWith("history:") && it.length > 8 }
                .map { it.removePrefix("history:") }.distinct()
            if (items.isEmpty()) return
            refresh(context)
            val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
            items.forEach { requireItem(db, actor, it) }
        }

        fun requireItem(db: SupportSQLiteDatabase, actor: String, item: String) {
            val job = db.query("SELECT job FROM dm_transfer_item WHERE actor=? AND id=?",
                arrayOf<Any>(actor, item)).use { if (it.moveToFirst()) it.getString(0) else null }
            if (job != null) requireJob(db, actor, job)
        }
    }
}
