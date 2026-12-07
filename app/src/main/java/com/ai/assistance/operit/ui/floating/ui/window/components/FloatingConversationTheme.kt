package com.ai.assistance.operit.ui.floating.ui.window.components

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.data.preferences.ThemePreferenceSnapshot
import com.ai.assistance.operit.ui.floating.FloatContext
import com.ai.assistance.operit.ui.theme.OperitTheme

/** Read the displayed conversation's settings, never the main window's current selection. */
@Composable
fun FloatingConversationTheme(floatContext: FloatContext, content: @Composable () -> Unit) {
    val service = floatContext.chatService ?: return
    val core = remember(service) { service.getChatCore() }
    val chatId by core.currentChatId.collectAsState()
    val chats by core.chatHistories.collectAsState()
    val chat = chats.firstOrNull { it.id == chatId }
    if (chat == null || (chat.characterCardId.isNullOrBlank() && chat.characterGroupId.isNullOrBlank())) {
        AppearanceLoading(floatContext)
        return
    }
    val context = LocalContext.current
    val preferences = remember(context) { UserPreferencesManager.getInstance(context) }
    // A new chat gets a fresh collector before any old appearance can be displayed.
    key(chat.characterCardId, chat.characterGroupId) {
        val appearance = remember(preferences, chat.characterCardId, chat.characterGroupId) {
            preferences.observeThemePreferenceSnapshot(
                characterCardId = chat.characterCardId,
                characterGroupId = chat.characterGroupId,
            )
        }
        val snapshot: ThemePreferenceSnapshot? by appearance.collectAsState(initial = null)
        if (snapshot == null) AppearanceLoading(floatContext)
        snapshot?.let {
            // Reuse image/video, blur, opacity, font and glass rendering. Overlay services
            // have no Activity window and must never enter system-bar styling code.
            OperitTheme(conversationSnapshot = it, styleSystemWindow = false, content = content)
        }
    }
}

@Composable
private fun AppearanceLoading(floatContext: FloatContext) {
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.padding(20.dp)) {
            Text(stringResource(R.string.floating_appearance_loading))
            TextButton(onClick = floatContext.onClose) { Text(stringResource(R.string.floating_close)) }
        }
    }
}
