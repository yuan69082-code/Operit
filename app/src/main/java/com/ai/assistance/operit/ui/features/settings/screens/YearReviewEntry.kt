package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.ai.assistance.operit.core.chronology.YearReview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn

/** The owner stream emits a new review (or null) whenever the selected binding changes. */
@Composable
internal fun YearReviewEntry(reviews: (String) -> Flow<YearReview?>) {
    var show by remember { mutableStateOf(false) }
    SpaceLinkCard("一键补年份", "自动核对旧记录，可批量补全和撤销",
        Icons.Default.DateRange, onClick = { show = true })
    if (!show) return
    var role by remember { mutableStateOf<String?>(null) }
    AutonomySheet("一键补年份", onClose = { show = false }, scrollKey = role) {
        AssistantTargetPicker(role, true, showExplanation = false, compact = true) { role = it }
        val selected = role
        if (selected.isNullOrBlank()) {
            Text("请先选择助手，只会检查这位助手绑定的资料。")
        } else key(selected) {
            val sessions = remember(selected) {
                reviews(selected).flowOn(Dispatchers.IO).catch { emit(null) }
            }
            val session by sessions.collectAsState(initial = null)
            val current = session
            if (current == null) Text("请确认助手和独立记忆库已绑定，再重新打开。")
            else {
                Text("核对角色设定、user.md、记忆、今日池、摘要、资料、可见信件、书房与日记。未拆封来信、外部原件和引文保持原样。")
                YearReviewPanel(current, selected)
            }
        }
    }
}
