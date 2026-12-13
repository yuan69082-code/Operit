package com.ai.assistance.operit.data.updates

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class PersonalUpdateManifest(
    val version: String,
    @SerialName("version_code") val versionCode: Int
) {
    // Workflow counters are independent; Android's versionCode is the installation order.
    fun isNewerThan(installedVersionCode: Int): Boolean = versionCode > installedVersionCode

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        // Each shared-desktop run increments the numeric suffix within its version line.
        // Separate version lines still need their own manifest to compare Android version codes.
        fun heads(tags: List<String>): Set<String> = tags.mapNotNull { tag ->
            val run = tag.substringAfterLast('+', "").toLongOrNull() ?: return@mapNotNull null
            if (!tag.startsWith("shared-v") || run < 1) return@mapNotNull null
            tag to run
        }.groupBy { it.first.substringBeforeLast('+') }
            .values.map { group -> group.maxBy { it.second }.first }.toSet()

        fun newest(candidates: List<PersonalUpdateManifest>): PersonalUpdateManifest? =
            candidates.maxByOrNull { it.versionCode }

        fun parse(content: String): PersonalUpdateManifest {
            val manifest = json.decodeFromString(serializer(), content)
            require(manifest.version.isNotBlank() && manifest.versionCode > 0) {
                "Invalid personal update version"
            }
            return manifest
        }
    }
}

