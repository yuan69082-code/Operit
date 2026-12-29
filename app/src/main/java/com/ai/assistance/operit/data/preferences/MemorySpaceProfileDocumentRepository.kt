package com.ai.assistance.operit.data.preferences

import com.ai.assistance.operit.data.preferences.observedSharedPreferences

import android.content.Context
import android.util.AtomicFile
import com.ai.assistance.operit.core.memory.MemorySpaceClaims
import com.ai.assistance.operit.data.model.ChatOwnership
import com.ai.assistance.operit.data.model.LegacyUserProfile
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A chat request keeps the speaker and binding it started with, including across P → Q → P. */
internal data class PromptProfileSource(val actor: String, val profile: String, val generation: Long) {
    suspend fun read(
        allowed: suspend () -> Boolean,
        currentGeneration: suspend () -> Long,
        document: suspend (String) -> String
    ): String {
        suspend fun current() = allowed() && currentGeneration() == generation
        if (!current()) return ""
        val markdown = document(profile).trim()
        return if (markdown.isNotEmpty() && current()) markdown else ""
    }
}

/** Stores the Markdown profile owned by one memory space. */
class MemorySpaceProfileDocumentRepository private constructor(private val context: Context) {
    companion object {
        const val MAX_CONTENT_CHARS = 12_000
        const val USER_FILE_NAME = "user.md"

        private const val STORAGE_DIRECTORY = "memory-space-profiles"
        private const val PUBLISHED_GLOBAL_USER_FILE_NAME = "user.md"
        private const val PUBLISHED_LEGACY_ARCHIVE_FILE_NAME = "legacy-user-profiles.md"
        private const val MIGRATION_PREFERENCES = "memory_space_profile_documents"
        private const val SCHEMA_VERSION_KEY = "schema_version"
        private const val CURRENT_SCHEMA_VERSION = 2
        private const val TAG = "MemorySpaceProfileDocs"

        @Volatile
        private var instance: MemorySpaceProfileDocumentRepository? = null

        fun getInstance(context: Context): MemorySpaceProfileDocumentRepository {
            return instance ?: synchronized(this) {
                instance
                    ?: MemorySpaceProfileDocumentRepository(context.applicationContext ?: context).also {
                        instance = it
                    }
            }
        }
    }

    private val profileRoot = File(context.filesDir, STORAGE_DIRECTORY)
    private val publishedGlobalUserFile = File(context.filesDir, PUBLISHED_GLOBAL_USER_FILE_NAME)
    private val publishedLegacyArchiveFile =
        File(context.filesDir, PUBLISHED_LEGACY_ARCHIVE_FILE_NAME)
    private val migrationPreferences =
        context.observedSharedPreferences(MIGRATION_PREFERENCES, Context.MODE_PRIVATE)
    private val initializationMutex = Mutex()
    private val writeMutex = Mutex()
    private var initialized = false

    suspend fun initialize() {
        initializationMutex.withLock {
            if (initialized) return

            val schemaVersion = migrationPreferences.getInt(SCHEMA_VERSION_KEY, 0)
            if (schemaVersion < CURRENT_SCHEMA_VERSION) {
                migrateReleasedData()
                check(
                    migrationPreferences.edit()
                        .putInt(SCHEMA_VERSION_KEY, CURRENT_SCHEMA_VERSION)
                        .commit()
                ) { "Failed to persist memory-space profile document migration version" }
            }

            profileRoot.mkdirs()
            initialized = true
        }
    }

    /** Do not create or read a file for an unverified chat. A conflict only omits this
     * optional block. File migration and explicit user editing keep their own entry points. */
    internal suspend fun loadForPrompt(
        source: PromptProfileSource,
        chatId: String?,
        enabled: suspend () -> Boolean
    ): String {
        val cards = CharacterCardManager.getInstance(context)
        suspend fun allowed(): Boolean {
            val caller = AssistantScope.callerId()
            if ((caller != null && caller != source.actor) || !enabled()) return false
            try {
                if (!chatId.isNullOrBlank()) {
                    val chat = ChatHistoryManager.getInstance(context).getChatMetadata(chatId) ?: return false
                    val members = chat.characterGroupId?.let {
                        CharacterGroupCardManager.getInstance(context).getCharacterGroupCard(it)?.members
                    }.orEmpty().map { it.characterCardId }
                    ChatOwnership.speaker(chat, source.actor, members)
                }
                MemorySpaceClaims.requireBinding(context, source.actor, source.profile)
            } catch (_: IllegalArgumentException) {
                return false
            }
            return true
        }
        return source.read(::allowed, { cards.memoryGeneration(source.actor) }, ::load)
    }

    private fun yearFile(id: String) = com.ai.assistance.operit.core.chronology.ProfileYearFile(
        context.filesDir, context.noBackupFilesDir, id)

    internal suspend fun withYearFile(id: String, work: (com.ai.assistance.operit.core.chronology.ProfileYearFile) -> Unit) {
        // Preview never starts legacy migrations or creates missing documents.
        check(migrationPreferences.getInt(SCHEMA_VERSION_KEY, 0) >= CURRENT_SCHEMA_VERSION)
        writeMutex.withLock { work(yearFile(id)) }
    }

    suspend fun load(memorySpaceId: String): String {
        initialize()
        val file = documentFile(memorySpaceId)
        return writeMutex.withLock {
            if (File(file.path + ".bak").exists()) AtomicFile(file).openRead().close()
            if (!file.exists()) yearFile(memorySpaceId).save("")
            checkNotNull(yearFile(memorySpaceId).snapshot()).text
        }
    }

    suspend fun save(memorySpaceId: String, markdown: String) {
        require(markdown.length <= MAX_CONTENT_CHARS) {
            "user.md exceeds the $MAX_CONTENT_CHARS character limit"
        }
        initialize()
        writeMutex.withLock {
            val file = yearFile(memorySpaceId)
            val previous = file.snapshot()?.text.orEmpty()
            file.save(com.ai.assistance.operit.core.chronology.CalendarYears.edited(previous, markdown))
        }
    }

    suspend fun saveAutomatic(memorySpaceId: String, markdown: String): Boolean {
        initialize()
        val space = UserPreferencesManager.getInstance(context).getMemorySpaceFlow(memorySpaceId).first()
        if (!space.profileAutoUpdateEnabled || space.profileAutoUpdateLocked) return false
        save(memorySpaceId, markdown)
        return true
    }

    suspend fun reset(memorySpaceId: String) {
        save(memorySpaceId, "")
    }

    suspend fun delete(memorySpaceId: String) {
        initialize()
        writeMutex.withLock {
            yearFile(memorySpaceId).delete()
            profileDirectory(memorySpaceId).delete()
        }
    }

    private suspend fun migrateReleasedData() {
        val manager = UserPreferencesManager.getInstance(context)
        // profile_list is the complete +4 source of truth. It can coexist with a default
        // memory-space record after raw snapshot recovery, so metadata alone cannot identify +5.
        if (manager.hasLegacyUserProfileMetadata()) {
            migrateLegacyStructuredProfiles(manager)
            return
        }
        if (manager.hasMemorySpaceMetadata()) {
            migratePublishedGlobalDocuments(manager)
            manager.memorySpaceListFlow.first().forEach { ensureDocument(it) }
            return
        }

        migrateLegacyStructuredProfiles(manager)
    }

    private suspend fun migrateLegacyStructuredProfiles(manager: UserPreferencesManager) {
        val snapshot = manager.readLegacyUserProfiles()
        snapshot.profiles.forEach { profile ->
            writeAtomically(
                documentFile(profile.id),
                profile.toUserMarkdown()
            )
        }
        manager.migrateLegacyProfilesToMemorySpaces(snapshot)
    }

    /**
     * Release +5 retained the former multi-profile payload as one active user.md plus an archive
     * of the other profiles. The root file has no owner id, and active_memory_space_id may have
     * changed after +5's migration. The archive preserves +4's profile-list order, so the root
     * owner is the unique space whose removal leaves an archive-name subsequence.
     */
    private suspend fun migratePublishedGlobalDocuments(manager: UserPreferencesManager) {
        val memorySpaceIds = manager.memorySpaceListFlow.first()
        val spaces = memorySpaceIds.map { id -> manager.getMemorySpaceFlow(id).first() }
        val activeDocument =
            publishedGlobalUserFile
                .takeIf(File::isFile)
                ?.readText(StandardCharsets.UTF_8)

        val archiveContent =
            publishedLegacyArchiveFile
                .takeIf(File::isFile)
                ?.readText(StandardCharsets.UTF_8)
        val archiveDocuments = archiveContent?.let(::parsePublishedArchive).orEmpty()
        val archiveNames = archiveDocuments.map(ArchivedProfileDocument::name)
        val rootDocumentCandidates =
            if (activeDocument.isNullOrBlank()) {
                emptyList()
            } else {
                spaces.filterIndexed { rootIndex, _ ->
                    archiveNames.isSubsequenceOf(
                        spaces.filterIndexed { index, _ -> index != rootIndex }.map { it.name }
                    )
                }
            }
        if (rootDocumentCandidates.size > 1) {
            AppLogger.w(
                TAG,
                "Cannot uniquely determine the owner of the published root user.md; " +
                    "retaining source files"
            )
            return
        }

        val rootDocumentSpace = rootDocumentCandidates.singleOrNull()
        val remainingSpaces = spaces.filter { it.id != rootDocumentSpace?.id }.toMutableList()
        archiveDocuments.forEach { document ->
            val targetIndex = remainingSpaces.indexOfFirst { it.name == document.name }
            if (targetIndex == -1) {
                AppLogger.w(TAG, "No memory space found for archived profile: ${document.name}")
            } else {
                val targetSpace = remainingSpaces.removeAt(targetIndex)
                writeIfDocumentEmpty(targetSpace.id, document.toUserMarkdown())
            }
        }
        if (rootDocumentSpace != null) {
            writeIfDocumentEmpty(rootDocumentSpace.id, requireNotNull(activeDocument))
        }
    }

    private fun List<String>.isSubsequenceOf(values: List<String>): Boolean {
        var nextValueIndex = 0
        values.forEach { value ->
            if (nextValueIndex < size && this[nextValueIndex] == value) {
                nextValueIndex++
            }
        }
        return nextValueIndex == size
    }

    private suspend fun ensureDocument(memorySpaceId: String) {
        val file = documentFile(memorySpaceId)
        if (!file.exists()) {
            writeMutex.withLock {
                if (!file.exists()) yearFile(memorySpaceId).save("")
            }
        }
    }

    private fun writeIfDocumentEmpty(memorySpaceId: String, markdown: String) {
        val file = documentFile(memorySpaceId)
        if (!file.exists() || file.readText(StandardCharsets.UTF_8).isBlank()) {
            writeAtomically(file, markdown)
        }
    }

    private fun profileDirectory(memorySpaceId: String): File {
        return File(profileRoot, memorySpaceId)
    }

    private fun documentFile(memorySpaceId: String): File {
        require(memorySpaceId.isNotBlank()) { "Memory space ID cannot be blank" }
        return File(profileDirectory(memorySpaceId), USER_FILE_NAME)
    }

    private data class ArchivedProfileDocument(val name: String, val content: String) {
        fun toUserMarkdown(): String {
            return "# About me\n\n${content.trim()}\n"
        }
    }

    private fun parsePublishedArchive(archiveContent: String): List<ArchivedProfileDocument> {
        val sectionNames =
            setOf("Basic information", "Personality", "Preferred assistant style")
        val headers =
            Regex("(?m)^## ([^\\r\\n]+)\\r?$")
                .findAll(archiveContent)
                .filter { it.groupValues[1] !in sectionNames }
                .toList()
        return headers.mapIndexedNotNull { index, header ->
            val contentStart = header.range.last + 1
            val contentEnd = headers.getOrNull(index + 1)?.range?.first ?: archiveContent.length
            val content = archiveContent.substring(contentStart, contentEnd).trim()
            content.takeIf(String::isNotBlank)?.let {
                ArchivedProfileDocument(name = header.groupValues[1], content = it)
            }
        }
    }

    private fun LegacyUserProfile.toUserMarkdown(): String {
        if (!hasStructuredUserContent()) return ""
        return buildString {
            appendLine("# About me")
            appendLine()
            appendProfileSections(this@toUserMarkdown)
        }.trimEnd() + "\n"
    }

    private fun LegacyUserProfile.hasStructuredUserContent(): Boolean {
        return birthDate > 0L || gender.isNotBlank() || personality.isNotBlank() ||
            identity.isNotBlank() || occupation.isNotBlank() || aiStyle.isNotBlank()
    }

    private fun StringBuilder.appendProfileSections(profile: LegacyUserProfile) {
        val basicItems = buildList {
            if (profile.gender.isNotBlank()) add("Gender: ${profile.gender}")
            if (profile.birthDate > 0L) {
                val formatter = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
                add("Birth date: ${formatter.format(Date(profile.birthDate))}")
            }
            if (profile.identity.isNotBlank()) add("Identity: ${profile.identity}")
            if (profile.occupation.isNotBlank()) add("Occupation: ${profile.occupation}")
        }
        if (basicItems.isNotEmpty()) {
            appendLine("## Basic information")
            appendLine()
            basicItems.forEach { appendLine("- $it") }
        }
        if (profile.personality.isNotBlank()) {
            if (basicItems.isNotEmpty()) appendLine()
            appendLine("## Personality")
            appendLine()
            appendLine(profile.personality)
        }
        if (profile.aiStyle.isNotBlank()) {
            if (basicItems.isNotEmpty() || profile.personality.isNotBlank()) appendLine()
            appendLine("## Preferred assistant style")
            appendLine()
            appendLine(profile.aiStyle)
        }
    }

    private fun writeAtomically(target: File, content: String) {
        target.parentFile?.mkdirs()
        val atomicFile = AtomicFile(target)
        var output: FileOutputStream? = null
        try {
            output = atomicFile.startWrite()
            output.write(content.toByteArray(StandardCharsets.UTF_8))
            atomicFile.finishWrite(output)
        } catch (error: Throwable) {
            output?.let(atomicFile::failWrite)
            throw error
        }
    }
}
