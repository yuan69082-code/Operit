package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.MemorySearchSettingsPreferences
import com.ai.assistance.operit.data.preferences.preferencesManager
import com.ai.assistance.operit.ui.features.memory.screens.dialogs.CloudEmbeddingModelDialog

/** UI grouping only: each editor keeps its existing storage and ownership. */
@Composable
internal fun AuxiliaryModelSettings(onOpenSpeechServices: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.functional_auxiliary_models), style = MaterialTheme.typography.titleLarge)
        var role by rememberSaveable { mutableStateOf<String?>(null) }
        Text(stringResource(R.string.functional_dream_scope))
        AssistantTargetPicker(role, enabled = true, showExplanation = false) { role = it }
        role?.let { selected -> key(selected) { DreamModelSettingsPanel(selected) } }
        MemoryEmbeddingModelSettings()
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_speech_services), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.functional_speech_models_description))
                OutlinedButton(onClick = onOpenSpeechServices) {
                    Text(stringResource(R.string.functional_open_speech_models))
                }
            }
        }
    }
}

@Composable
private fun MemoryEmbeddingModelSettings() {
    val context = LocalContext.current
    // Use the same visible memory spaces as the memory screen; selecting here does not
    // change the active assistant or their memory binding.
    val profiles by preferencesManager.assistantMemorySpaceListFlow.collectAsState(initial = emptyList())
    val active by preferencesManager.activeMemorySpaceIdFlow.collectAsState(initial = "")
    var selected by rememberSaveable(active) { mutableStateOf(active) }
    var expanded by remember { mutableStateOf(false) }
    var editing by remember(selected) { mutableStateOf(false) }
    val names = remember { mutableStateMapOf<String, String>() }
    profiles.forEach { id ->
        val profile by preferencesManager.getMemorySpaceFlow(id).collectAsState(initial = null)
        SideEffect { profile?.let { names[id] = it.name } }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.memory_embedding_cloud_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.functional_embedding_scope))
            Box {
                OutlinedButton(onClick = { expanded = true }, enabled = profiles.isNotEmpty()) {
                    Text(names[selected] ?: stringResource(R.string.functional_choose_memory_space))
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    profiles.forEach { id ->
                        DropdownMenuItem(text = { Text(names[id] ?: id) }, onClick = {
                            selected = id
                            expanded = false
                        })
                    }
                }
            }
            if (selected in profiles) key(selected) {
                val preferences = remember(context, selected) { MemorySearchSettingsPreferences(context, selected) }
                var config by remember { mutableStateOf(preferences.loadCloudEmbedding()) }
                Text(if (config.isReady()) config.model else stringResource(R.string.not_configured))
                OutlinedButton(onClick = {
                    config = preferences.loadCloudEmbedding()
                    editing = true
                }) { Text(stringResource(R.string.functional_edit_embedding_model)) }
                if (editing) CloudEmbeddingModelDialog(
                    cloudConfig = config,
                    onDismiss = { editing = false },
                    onSave = {
                        preferences.saveCloudEmbedding(it)
                        config = it
                        editing = false
                    }
                )
            }
        }
    }
}
