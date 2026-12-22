package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.ai.assistance.operit.data.sync.syncFailureCode
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.sync.CloudChatSync
import com.ai.assistance.operit.data.sync.CloudSyncStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
internal fun CloudSyncSettingsButton() {
    val context = LocalContext.current
    val sync = remember { CloudChatSync.get(context) }
    val status by sync.status.collectAsState()
    val modules by sync.moduleStatus.collectAsState()
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var connection by remember { mutableStateOf("") }
    var firstPhone by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var conflicts by remember { mutableStateOf<List<CloudSyncStore.Conflict>>(emptyList()) }
    var inspect by remember { mutableStateOf<CloudSyncStore.Conflict?>(null) }
    fun action(block: suspend () -> Unit) {
        scope.launch {
            busy = true; error = null
            try { block(); conflicts = sync.conflicts() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = syncFailureCode(failure) }
            finally { busy = false }
        }
    }
    val importConnection = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) action {
            connection = withContext(Dispatchers.IO) {
                requireNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                    val buffer = ByteArray(65537); var count = 0
                    while (count < buffer.size) {
                        val read = stream.read(buffer, count, buffer.size - count)
                        if (read < 0) break
                        count += read
                    }
                    require(count <= 65536) { "Connection file too large" }
                    String(buffer, 0, count, Charsets.UTF_8)
                }
            }
        }
    }
    val exportArchive = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) action { sync.exportArchive(uri) }
    }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.cloud_sync_title))
    }
    if (open) {
        LaunchedEffect(status.conflicts, open) { conflicts = sync.conflicts() }
        AlertDialog(
            onDismissRequest = { connection = ""; open = false },
            title = { Text(stringResource(R.string.cloud_sync_title)) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.cloud_sync_scope))
                    Text(stringResource(if (status.enabled) R.string.cloud_sync_enabled else R.string.cloud_sync_paused))
                    Text(stringResource(R.string.cloud_sync_counts, status.pending, status.conflicts))
                    if (status.enabled && modules.isNotEmpty()) {
                        val names = androidx.compose.ui.res.stringArrayResource(R.array.cloud_sync_modules)
                        val labels = androidx.compose.ui.res.stringArrayResource(R.array.cloud_sync_results)
                        for ((index, key) in listOf("runner", "calendar", "study", "state", "daily", "legacy", "copies", "service",
                                "work", "private", "mind", "calls", "wallet", "diagnostics", "settings").withIndex()) {
                            val value = modules[key] ?: continue
                            val label = listOf("here", "peer", "ok", "more", "private_only", "profile_changed",
                                "companion_seed_pending", "upgrade_server", "memory_waiting", "unconfigured", "wait_peer", "model_pending").indexOf(value)
                            Text(names[index] + " · " + if (label >= 0) labels[label] else value,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (status.lastSuccess > 0) Text(stringResource(R.string.cloud_sync_last,
                        DateFormat.getDateTimeInstance().format(Date(status.lastSuccess))))
                    if (status.catchingUp) Text(stringResource(R.string.cloud_sync_catching_up))
                    if (status.running || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    (error ?: status.error)?.let { Text(stringResource(R.string.cloud_sync_error, it), color = MaterialTheme.colorScheme.error) }
                    OutlinedTextField(value = connection, onValueChange = { connection = it },
                        label = { Text(stringResource(R.string.cloud_sync_connection)) }, modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 5)
                    OutlinedButton(enabled = !busy, onClick = { importConnection.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) {
                        Text(stringResource(R.string.cloud_sync_import_connection))
                    }
                    Text(stringResource(R.string.cloud_sync_secret_note), style = MaterialTheme.typography.bodySmall)
                    Row {
                        Checkbox(checked = firstPhone, onCheckedChange = { firstPhone = it }, enabled = !busy)
                        Text(stringResource(R.string.cloud_sync_first_phone), modifier = Modifier.padding(top = 12.dp))
                    }
                    Text(stringResource(R.string.cloud_sync_initial_order))
                    Button(enabled = !busy && connection.isNotBlank(), onClick = {
                        action { sync.configure(connection, firstPhone); connection = "" }
                    }) { Text(stringResource(R.string.cloud_sync_bind)) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !busy && status.enabled, onClick = { action { sync.syncAll() } }) { Text(stringResource(R.string.cloud_sync_now)) }
                        OutlinedButton(enabled = !busy, onClick = { action { if (status.enabled) sync.pause() else sync.resume() } }) {
                            Text(stringResource(if (status.enabled) R.string.cloud_sync_pause else R.string.cloud_sync_resume))
                        }
                    }
                    OutlinedButton(enabled = !busy && status.lastSuccess > 0, onClick = { exportArchive.launch("operit-sync-preserved-copies.jsonl") }) {
                        Text(stringResource(R.string.cloud_sync_export_archive))
                    }
                    if (conflicts.isNotEmpty()) Text(stringResource(R.string.cloud_sync_conflicts_explained))
                    conflicts.forEach { item ->
                        OutlinedButton(onClick = { inspect = item }, enabled = !busy) {
                            Text("${item.kind}: ${item.key.takeLast(28)}")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { connection = ""; open = false }) { Text(stringResource(android.R.string.ok)) } }
        )
    }
    inspect?.let { item ->
        AlertDialog(onDismissRequest = { inspect = null }, title = { Text(stringResource(R.string.cloud_sync_conflict_title)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.cloud_sync_local_copy)); Text(item.local.take(6000))
                HorizontalDivider(); Text(stringResource(R.string.cloud_sync_cloud_copy)); Text(item.remote.take(6000))
            } },
            confirmButton = { TextButton(onClick = { inspect = null; action { sync.resolve(item.kind, item.key, false) } }) {
                Text(stringResource(R.string.cloud_sync_use_cloud))
            } },
            dismissButton = { TextButton(onClick = { inspect = null; action { sync.resolve(item.kind, item.key, true) } }) {
                Text(stringResource(R.string.cloud_sync_use_local))
            } }
        )
    }
}
