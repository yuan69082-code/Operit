package com.ai.assistance.operit.ui.permissions

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.util.AppLogger
import androidx.compose.material3.ColorScheme
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.ai.assistance.operit.data.preferences.observedPreferencesDataStore as preferencesDataStore
import com.ai.assistance.operit.data.model.AITool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

// Define DataStore
private val Context.toolPermissionsDataStore: DataStore<Preferences> by preferencesDataStore(name = "tool_permissions")

/**
 * Permission levels for tool operations
 */
enum class PermissionLevel {
    ALLOW,      // Allow automatically without asking
    ASK,        // Always ask
    FORBID;     // Never allow

    companion object {
        fun fromString(value: String?): PermissionLevel {
            return when (value) {
                "ALLOW" -> ALLOW
                "CAUTION" -> ASK
                "ASK" -> ASK
                "FORBID" -> FORBID
                else -> ASK  // Default to ASK
            }
        }
    }
}

/**
 * Centralized tool permission system that manages both permission storage and checking
 */
class ToolPermissionSystem internal constructor(
    private val context: Context,
    private val createOverlay: (Context) -> PermissionRequestOverlay = ::PermissionRequestOverlay
) {
    
    companion object {
        private const val TAG = "ToolPermissionSystem"
        private const val PERMISSION_REQUEST_TIMEOUT_MS = 60000L // 60 seconds timeout
        
        // DataStore keys
        private val MASTER_SWITCH = stringPreferencesKey("master_switch")
        
        // Default permission setting
        private val DEFAULT_MASTER_SWITCH = PermissionLevel.ASK.name
        
        @Volatile
        private var INSTANCE: ToolPermissionSystem? = null
        
        fun getInstance(context: Context): ToolPermissionSystem {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ToolPermissionSystem(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
    
    // 工具权限存储：使用 "tool_permission_<tool_name>" 作为key
    private fun toolPermissionKey(toolName: String) = stringPreferencesKey("tool_permission_$toolName")
    
    private val promptMutex = Mutex()
    @Volatile private var activeOverlay: PermissionRequestOverlay? = null
    @Volatile private var currentColorScheme: ColorScheme? = null

    /**
     * 设置当前使用的颜色方案
     */
    fun setColorScheme(colorScheme: ColorScheme?) {
        this.currentColorScheme = colorScheme
        activeOverlay?.setColorScheme(colorScheme)
    }
    
    // Permission request state flow
    private val _permissionRequestState = MutableStateFlow<Pair<AITool, String>?>(null)
    val permissionRequestState = _permissionRequestState.asStateFlow()
    
    // Permission level flows
    val masterSwitchFlow: Flow<PermissionLevel> = context.toolPermissionsDataStore.data.map { preferences ->
        PermissionLevel.fromString(preferences[MASTER_SWITCH] ?: DEFAULT_MASTER_SWITCH)
    }
    
    /**
     * Get permission level flow for a specific tool
     * If no permission is set for the tool, returns ASK as default
     */
    fun getToolPermissionFlow(toolName: String): Flow<PermissionLevel> {
        return context.toolPermissionsDataStore.data.map { preferences ->
            val key = toolPermissionKey(toolName)
            PermissionLevel.fromString(preferences[key] ?: if (toolName == "companion_bug") PermissionLevel.ALLOW.name else PermissionLevel.ASK.name)
        }
    }
    
    // MCP startup registers verified plugins concurrently, while permission checks may read this.
    private val operationDescriptionRegistry = ConcurrentHashMap<String, (AITool) -> String>()
    
    /**
     * Register a description generator for a tool
     */
    fun registerOperationDescription(toolName: String, descriptionGenerator: (AITool) -> String) {
        operationDescriptionRegistry[toolName] = descriptionGenerator
    }
    
    /**
     * Save permission level settings
     */
    suspend fun saveMasterSwitch(level: PermissionLevel) {
        context.toolPermissionsDataStore.edit { preferences ->
            preferences[MASTER_SWITCH] = level.name
        }
    }
    
    /**
     * Save permission level for a specific tool
     */
    suspend fun saveToolPermission(toolName: String, level: PermissionLevel) {
        context.toolPermissionsDataStore.edit { preferences ->
            val key = toolPermissionKey(toolName)
            preferences[key] = level.name
        }
    }
    
    suspend fun clearToolPermission(toolName: String) {
        context.toolPermissionsDataStore.edit { preferences ->
            val key = toolPermissionKey(toolName)
            preferences.remove(key)
        }
    }
    
    /**
     * Save permission levels for multiple tools at once
     */
    suspend fun saveToolPermissions(toolPermissions: Map<String, PermissionLevel>) {
        context.toolPermissionsDataStore.edit { preferences ->
            toolPermissions.forEach { (toolName, level) ->
                val key = toolPermissionKey(toolName)
                preferences[key] = level.name
            }
        }
    }
    
    /**
     * Get permission level for a specific tool (synchronous, for one-time reads)
     * If no permission is set for the tool, returns ASK as default
     */
    suspend fun getToolPermission(toolName: String): PermissionLevel {
        val preferences = context.toolPermissionsDataStore.data.first()
        val key = toolPermissionKey(toolName)
        return PermissionLevel.fromString(preferences[key] ?: if (toolName == "companion_bug") PermissionLevel.ALLOW.name else PermissionLevel.ASK.name)
    }
    
    suspend fun getToolPermissionOverride(toolName: String): PermissionLevel? {
        val preferences = context.toolPermissionsDataStore.data.first()
        val key = toolPermissionKey(toolName)
        val stored = preferences[key]
        return stored?.let { PermissionLevel.fromString(it) }
    }
    
    /**
     * Get human-readable description of an operation
     */
    fun getOperationDescription(tool: AITool): String {
        return operationDescriptionRegistry[tool.name]?.invoke(tool) ?: context.getString(R.string.tool_permission_operation, tool.name)
    }
    
    /**
     * Check if a tool is allowed to execute
     */
    suspend fun checkToolPermission(tool: AITool): ToolPermissionCheckResult {
        AppLogger.d(TAG, "Starting permission check: ${tool.name}")
        val level = effectivePermission(tool.name, context.toolPermissionsDataStore.data.first())
        return level.immediateDecision() ?: requestPermission(tool)
    }

    private fun effectivePermission(toolName: String, preferences: Preferences): PermissionLevel {
        val master = PermissionLevel.fromString(preferences[MASTER_SWITCH] ?: DEFAULT_MASTER_SWITCH)
        preferences[toolPermissionKey(toolName)]?.let { return PermissionLevel.fromString(it) }
        return if (toolName == "companion_bug" && master != PermissionLevel.FORBID) PermissionLevel.ALLOW else master
    }

    private fun PermissionLevel.immediateDecision(): ToolPermissionCheckResult? = when (this) {
        PermissionLevel.ALLOW -> ToolPermissionCheckResult.GRANTED
        PermissionLevel.FORBID -> ToolPermissionCheckResult.DENIED
        PermissionLevel.ASK -> null
    }

    private suspend fun applyPromptDecision(toolName: String, decision: PermissionRequestResult): ToolPermissionCheckResult {
        if (decision == PermissionRequestResult.DENY) return ToolPermissionCheckResult.DENIED
        val store = context.toolPermissionsDataStore
        val preferences = if (decision == PermissionRequestResult.ALWAYS_ALLOW) {
            // Recheck in the same transaction so a newer explicit forbid cannot be overwritten.
            store.edit { current ->
                if (effectivePermission(toolName, current) == PermissionLevel.ASK) {
                    current[toolPermissionKey(toolName)] = PermissionLevel.ALLOW.name
                }
            }
        } else {
            store.data.first()
        }
        return if (effectivePermission(toolName, preferences) == PermissionLevel.FORBID) {
            ToolPermissionCheckResult.DENIED
        } else {
            ToolPermissionCheckResult.GRANTED
        }
    }

    /**
     * Request permission from the user to execute a tool
     */
    private suspend fun requestPermission(tool: AITool): ToolPermissionCheckResult {
        val operationDescription = getOperationDescription(tool)
        return withTimeoutOrNull(PERMISSION_REQUEST_TIMEOUT_MS) {
            promptMutex.withLock {
                withContext(Dispatchers.Main) {
                    val level = effectivePermission(tool.name, context.toolPermissionsDataStore.data.first())
                    level.immediateDecision()?.let { return@withContext it }
                    val overlay = createOverlay(context)
                    activeOverlay = overlay
                    try {
                        overlay.setColorScheme(currentColorScheme)
                        _permissionRequestState.value = tool to operationDescription
                        if (!overlay.hasOverlayPermission()) {
                            overlay.requestOverlayPermission()
                            ToolPermissionCheckResult.OVERLAY_PERMISSION_REQUIRED
                        } else {
                            val decision = CompletableDeferred<PermissionRequestResult>()
                            overlay.show(tool, operationDescription) { decision.complete(it) }
                            applyPromptDecision(tool.name, decision.await())
                        }
                    } finally {
                        // A late callback or dismiss belongs to this window, even for identical tools.
                        activeOverlay = null
                        _permissionRequestState.value = null
                        overlay.dismiss()
                    }
                }
            }
        } ?: ToolPermissionCheckResult.CONFIRMATION_TIMEOUT
    }

    /**
     * Get current permission request info
     */
    fun getCurrentPermissionRequest(): Pair<AITool, String>? {
        return _permissionRequestState.value
    }
    
    /**
     * Check if there is an active permission request
     */
    fun hasActivePermissionRequest(): Boolean {
        return _permissionRequestState.value != null
    }
    
    /**
     * Refresh permission request state
     */
    fun refreshPermissionRequestState(): Boolean {
        return hasActivePermissionRequest()
    }
}
