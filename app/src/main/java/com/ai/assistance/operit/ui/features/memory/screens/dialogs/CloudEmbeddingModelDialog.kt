package com.ai.assistance.operit.ui.features.memory.screens.dialogs

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.CloudEmbeddingConfig

@Composable
internal fun CloudEmbeddingModelDialog(
    cloudConfig: CloudEmbeddingConfig,
    onDismiss: () -> Unit,
    onSave: (CloudEmbeddingConfig) -> Unit
) {
    var cloudEnabled by remember(cloudConfig) { mutableStateOf(cloudConfig.enabled) }
    var endpoint by remember(cloudConfig) {
        mutableStateOf(cloudConfig.endpoint.filterNot { it.isWhitespace() })
    }
    var apiKey by remember(cloudConfig) { mutableStateOf(cloudConfig.apiKey) }
    var model by remember(cloudConfig) { mutableStateOf(cloudConfig.model) }
    var showApiKey by remember { mutableStateOf(false) }
    var cloudEndpointError by remember(cloudConfig) { mutableStateOf<String?>(null) }

    val context = LocalContext.current
    val settingsSavedMessage = stringResource(R.string.settings_saved)
    val endpointBlankError = stringResource(R.string.memory_embedding_cloud_endpoint_error_blank)
    val endpointSchemeError = stringResource(R.string.memory_embedding_cloud_endpoint_error_scheme)
    val endpointMultipleUrlsError = stringResource(R.string.memory_embedding_cloud_endpoint_error_multiple_urls)

    val editedCloudConfig = CloudEmbeddingConfig(
        enabled = cloudEnabled,
        endpoint = endpoint,
        apiKey = apiKey,
        model = model
    ).normalized()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.memory_embedding_cloud_title)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.memory_embedding_cloud_enable),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = if (editedCloudConfig.isReady()) editedCloudConfig.model else stringResource(R.string.not_configured),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (editedCloudConfig.isReady()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = cloudEnabled,
                            onCheckedChange = { cloudEnabled = it }
                        )
                    }

                    if (cloudEnabled) {
                        OutlinedTextField(
                            value = endpoint,
                            onValueChange = {
                                endpoint = it.filterNot { char -> char.isWhitespace() }
                                cloudEndpointError = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.memory_embedding_cloud_endpoint)) },
                            isError = cloudEndpointError != null,
                            supportingText = cloudEndpointError?.let { errorText ->
                                { Text(errorText) }
                            },
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.memory_embedding_cloud_api_key)) },
                            singleLine = true,
                            visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showApiKey = !showApiKey }) {
                                    Icon(
                                        imageVector = if (showApiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = null
                                    )
                                }
                            }
                        )
                        OutlinedTextField(
                            value = model,
                            onValueChange = { model = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.memory_embedding_cloud_model)) },
                            singleLine = true
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.not_configured),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

            }
        },
        confirmButton = {
            Button(onClick = {
                val validation = validateCloudEmbeddingEndpoint(endpoint, endpointBlankError, endpointSchemeError, endpointMultipleUrlsError)
                if (cloudEnabled && validation != null) {
                    cloudEndpointError = validation
                } else {
                    onSave(editedCloudConfig)
                    Toast.makeText(context, settingsSavedMessage, Toast.LENGTH_SHORT).show()
                }
            }) { Text(stringResource(R.string.memory_save)) }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.memory_cancel)) } }
    )
}

private fun validateCloudEmbeddingEndpoint(
    endpoint: String,
    blankError: String,
    schemeError: String,
    multipleUrlsError: String
): String? {
    if (endpoint.isBlank()) return blankError
    if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) return schemeError

    val urlMatches = Regex("https?://").findAll(endpoint).count()
    if (urlMatches > 1) return multipleUrlsError

    return null
}
