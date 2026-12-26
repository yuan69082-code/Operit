package com.ai.assistance.operit.ui.features.settings.screens

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.InternalStateStore
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val internalStateSwitchWrites = Mutex()

@Composable
internal fun InternalStateActivationSwitch(role: String, onChanged: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { InternalStateStore(context) }
    val preferences = remember(context) { CompanionStore(context).preferences }
    val scope = rememberCoroutineScope()
    val onStateChanged by rememberUpdatedState(onChanged)
    var enabled by remember(store, role) { mutableStateOf(store.enabled(role)) }
    var saving by remember(role) { mutableStateOf(false) }
    var failed by remember(role) { mutableStateOf(false) }

    fun refreshEnabled() {
        val stored = store.enabled(role)
        if (stored != enabled) {
            enabled = stored
            onStateChanged()
        }
    }

    DisposableEffect(preferences, store, role) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "internal_state:$role") refreshEnabled()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        refreshEnabled()
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .heightIn(min = 56.dp)
                .toggleable(value = enabled, enabled = !saving, role = Role.Switch, onValueChange = { value ->
                    if (!saving) {
                        saving = true
                        failed = false
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                // A user's save must finish for this assistant even if the page closes.
                                withContext(NonCancellable + Dispatchers.IO) {
                                    internalStateSwitchWrites.withLock {
                                        store.configure(role, value, selectTool = false)
                                    }
                                }
                                refreshEnabled()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                AppLogger.e("InternalStatePanel", "状态开关保存失败", failure)
                                failed = true
                            } finally {
                                saving = false
                            }
                        }
                    }
                })
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.private_internal_state_local_label), style = MaterialTheme.typography.titleSmall)
                val status = when {
                    saving -> R.string.private_internal_state_saving
                    failed -> R.string.private_internal_state_save_failed
                    enabled -> R.string.private_internal_state_enabled
                    else -> R.string.private_internal_state_paused
                }
                Text(
                    text = stringResource(status),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = enabled, onCheckedChange = null, enabled = !saving)
        }
    }
}
