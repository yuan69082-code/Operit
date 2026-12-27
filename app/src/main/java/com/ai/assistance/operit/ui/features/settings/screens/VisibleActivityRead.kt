package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.VisibleActivityArchive
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation

internal data class VisibleActivityRead<T : Any>(val value: T? = null, val failed: Boolean = false) {
    val loading: Boolean get() = value == null && !failed
}

/** A page of visible text belongs to one foreground session and one committed revision. */
@Composable
internal fun <T : Any> readVisibleActivity(query: Any, enabled: Boolean = true, read: suspend () -> T): VisibleActivityRead<T> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val changes = VisibleActivityArchive.changes
    val revision = changes.collectAsState().value
    var state by remember(query, enabled, revision, lifecycle) { mutableStateOf(VisibleActivityRead<T>()) }
    LaunchedEffect(query, enabled, revision, lifecycle) {
        if (!enabled) return@LaunchedEffect
        val expected = revision
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                try {
                    val value = read()
                    if (changes.value == expected) state = VisibleActivityRead(value)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AppLogger.e("VisibleActivityRead", "活动记录读取失败", failure)
                    if (changes.value == expected) state = VisibleActivityRead(failed = true)
                }
                awaitCancellation()
            } finally {
                state = VisibleActivityRead()
            }
        }
    }
    return state
}
