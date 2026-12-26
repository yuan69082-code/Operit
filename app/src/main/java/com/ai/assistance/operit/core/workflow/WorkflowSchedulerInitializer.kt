package com.ai.assistance.operit.core.workflow

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.data.repository.WorkflowRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * WorkflowSchedulerInitializer
 * 
 * Initializes workflow scheduling when the app starts.
 * Re-schedules all enabled workflows to ensure they continue running
 * even if the app was force-stopped or updated.
 */
object WorkflowSchedulerInitializer {
    
    private const val TAG = "WorkflowSchedulerInit"
    
    /**
     * Initialize workflow scheduling
     * Should be called from Application.onCreate()
     */
    fun initialize(context: Context) {
        AppLogger.d(TAG, "Initializing workflow scheduler...")
        
        CoroutineScope(Dispatchers.IO).launch {
            try {
                restore(context)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error initializing workflow scheduler", e)
            }
        }
    }

    internal suspend fun restore(context: Context) {
        val repository = WorkflowRepository(context.applicationContext)
        for (workflow in repository.getAllWorkflows().getOrThrow()) {
            if (!workflow.enabled || WorkflowScheduler.trigger(workflow) == null) continue
            try {
                repository.scheduleWorkflow(workflow.id, keepExisting = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A past one-shot or invalid imported schedule must not interrupt its neighbours.
                AppLogger.w(TAG, "Could not restore schedule ${workflow.id}: ${e.message}")
            }
        }
    }
}

