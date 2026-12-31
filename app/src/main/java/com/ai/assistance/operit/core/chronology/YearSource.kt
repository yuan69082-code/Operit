package com.ai.assistance.operit.core.chronology

/** Editable records from a single repository. A prefix is a namespace, never authority. */
internal interface YearSource : YearRevisionJournal.Target {
    val prefix: String
    suspend fun fields(): List<YearReview.Field>
    suspend fun chatEvidence(index: LegacyYears) {}
}

/** Authorize every source again at commit time, including a retry after restart. */
internal class JoinedYearRepository(
    private val profiles: YearReview.Repository,
    private val sources: List<YearSource>,
    private val bound: suspend (source: YearSource, action: suspend () -> Unit) -> Unit
) : YearReview.Repository {
    init {
        require(sources.map { it.prefix }.distinct().size == sources.size)
        require(sources.all { it.prefix.matches(Regex("[a-z_]+:")) })
    }

    override var unavailable: List<String> = emptyList()
        private set

    override suspend fun authorize(role: String, space: String) = profiles.authorize(role, space)

    override suspend fun fields(role: String, space: String): List<YearReview.Field> {
        val result = profiles.fields(role, space).toMutableList()
        val failed = mutableListOf<String>()
        for (source in sources) {
            bound(source) {
                val fields = try {
                    source.fields()
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (error: SecurityException) {
                    throw error
                } catch (_: Exception) {
                    // Skip this entire repository, never expose a partially read record.
                    failed += when (source.prefix) {
                        "memory:" -> "记忆和今日池"
                        "summary:" -> "聊天摘要"
                        "letters:" -> "信件"
                        "material:" -> "资料和收藏"
                        "room:" -> "日记和阅读"
                        "study:" -> "书房和写作"
                        else -> "其他记录"
                    }
                    return@bound
                }
                check(fields.all { it.recordId.startsWith(source.prefix) })
                result.addAll(fields)
            }
        }
        unavailable = failed.toList()
        return result
    }

    override suspend fun chatEvidence(index: LegacyYears) {
        for (source in sources) source.chatEvidence(index)
    }

    override suspend fun compareAndSet(
        revision: YearRevisionJournal.Revision, expected: YearRevisionJournal.Snapshot,
        replacement: String, mutationId: String
    ): String? {
        authorize(revision.roleId, revision.spaceId)
        if (revision.field in setOf("characterSetting", "profile.description", "profile.opening", "user.md")) {
            return profiles.compareAndSet(revision, expected, replacement, mutationId)
        }
        val source = sources.single { revision.recordId.startsWith(it.prefix) }
        var result: String? = null
        bound(source) { result = source.compareAndSet(revision, expected, replacement, mutationId) }
        return result
    }
}
