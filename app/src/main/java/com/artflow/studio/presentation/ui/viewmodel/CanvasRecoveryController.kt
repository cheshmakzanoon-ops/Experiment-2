package com.artflow.studio.presentation.ui.viewmodel

import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.domain.repository.canvas.CanvasState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class RecoveryFailure { INCOMPLETE, UNAVAILABLE, COPY_SAVED }

/**
 * Authoritative recovery state machine for the active canvas session.
 *
 * Decouples UI dialog visibility from the underlying unresolved recovery state
 * to prevent autosaves, background saves, or manual saves from destroying
 * unrecovered snapshots.
 */
class CanvasRecoveryController(
    private val canvasRepository: CanvasRepository,
    private val scope: CoroutineScope,
    private val notify: (String) -> Unit,
    private val onStateRecovered: (CanvasState) -> Unit,
    private val onDialogDismissed: () -> Unit,
) {
    var hasUnresolvedRecovery: Boolean = false
        private set

    var activeProjectId: Long = 0L
        private set

    private var session = 0L
    private var operation: Job? = null
    private val resolving = MutableStateFlow(false)
    val busy = resolving.asStateFlow()
    private val problem = MutableStateFlow<RecoveryFailure?>(null)
    internal val failure = problem.asStateFlow()
    private var backgroundGeneration = 0L

    /** Invalidate the old dialog's work before the next project's lookup or file reads suspend. */
    fun onProjectOpening(projectId: Long) {
        session++
        operation?.cancel()
        operation = null
        problem.value = null
        resolving.value = false
        cancelPendingBackground()
        activeProjectId = projectId
        // Saving remains blocked until opening has established this project's recovery state.
        hasUnresolvedRecovery = true
    }

    fun onProjectOpened(
        projectId: Long,
        recoveryAvailable: Boolean,
    ) {
        if (activeProjectId != projectId) onProjectOpening(projectId)
        activeProjectId = projectId
        hasUnresolvedRecovery = recoveryAvailable
    }

    private class Attempt(
        val session: Long,
        var failure: RecoveryFailure = RecoveryFailure.INCOMPLETE,
    )

    /** Admit one choice at a time, including while Room is still committing a separate copy. */
    private fun resolve(
        projectId: Long,
        action: suspend (Attempt) -> Unit,
    ) {
        if (projectId == 0L || projectId != activeProjectId) return
        if (!hasUnresolvedRecovery || resolving.value) return
        val attempt = Attempt(session)
        problem.value = null
        resolving.value = true
        operation =
            scope.launch {
                try {
                    action(attempt)
                } finally {
                    if (attempt.session == session) {
                        // An immediate failure can finish before Compose observes the busy state.
                        if (hasUnresolvedRecovery) problem.value = attempt.failure
                        resolving.value = false
                    }
                }
            }
    }

    fun recover(projectId: Long) =
        resolve(projectId) { request ->
            val state = canvasRepository.recoverAutosave(projectId)
            if (request.session != session) return@resolve
            if (state == null) {
                request.failure = RecoveryFailure.UNAVAILABLE
            } else {
                hasUnresolvedRecovery = false
                onStateRecovered(state)
                notify("Recovered the autosaved version")
            }
        }

    fun discard(projectId: Long) =
        resolve(projectId) { request ->
            canvasRepository.discardRecovery(projectId)
            if (request.session != session) return@resolve
            hasUnresolvedRecovery = false
            onDialogDismissed()
        }

    fun saveCopy(
        projectId: Long,
        copy: suspend (Long) -> Long,
    ) = resolve(projectId) { request ->
        val copyId = copy(projectId)
        if (request.session != session) return@resolve
        // The gallery row has committed even if retiring the original autosave now fails.
        request.failure = RecoveryFailure.COPY_SAVED
        canvasRepository.finishRecoveryCopy(projectId, copyId)
        if (request.session != session) return@resolve
        hasUnresolvedRecovery = false
        onDialogDismissed()
        notify("Autosave saved as a separate artwork in the gallery. Your current canvas is unchanged.")
    }

    fun dismiss() {
        // Dismissing only hides the prompt. The recovery stays protected AND reachable: the editor keeps
        // offering it (Quick menu) until the artist recovers or discards it.
        problem.value = null
    }

    fun cancelPendingBackground() {
        backgroundGeneration++
    }

    fun saveOnBackground(projectId: Long) {
        if (projectId != activeProjectId || canvasRepository.isRecoveryPlaceholder) return
        val request = backgroundGeneration
        scope.launch {
            if (hasUnresolvedRecovery || canvasRepository.hasUnresolvedRecovery(projectId)) return@launch
            if (request != backgroundGeneration || !canvasRepository.hasUnsavedChanges()) return@launch
            // Finish an admitted recovery write even if leaving the editor cancels its scope.
            withContext(NonCancellable) { canvasRepository.autosave(projectId) }
        }
    }
}
