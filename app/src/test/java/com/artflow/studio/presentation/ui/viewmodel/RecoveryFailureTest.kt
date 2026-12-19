package com.artflow.studio.presentation.ui.viewmodel

import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.domain.repository.canvas.CanvasState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.io.IOException

class RecoveryFailureTest {
    private val errors = mutableListOf<Throwable>()
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + CoroutineExceptionHandler { _, failure -> errors += failure })
    private val base = mock(CanvasRepository::class.java)

    @After
    fun closeScope() {
        scope.cancel()
    }

    private fun controller(repository: CanvasRepository) =
        CanvasRecoveryController(repository, scope, {}, {}, {}).apply { onProjectOpened(1L, recoveryAvailable = true) }

    @Test
    fun missingSnapshotAndFailedDiscardKeepRecoveryOpenForRetry() {
        var discards = 0
        val repository =
            object : CanvasRepository by base {
                override suspend fun recoverAutosave(projectId: Long): CanvasState? = null

                override suspend fun discardRecovery(projectId: Long) {
                    if (++discards == 1) throw IOException("Storage unavailable")
                }
            }
        val controller = controller(repository)
        controller.recover(1L)
        assertEquals(RecoveryFailure.UNAVAILABLE, controller.failure.value)
        assertTrue(controller.hasUnresolvedRecovery)
        controller.discard(1L)
        assertEquals("Storage unavailable", errors.single().message)
        assertEquals(RecoveryFailure.INCOMPLETE, controller.failure.value)
        assertFalse(controller.busy.value)
        assertTrue(controller.hasUnresolvedRecovery)
        controller.discard(1L)
        assertEquals(2, discards)
        assertNull(controller.failure.value)
        assertFalse(controller.hasUnresolvedRecovery)
    }

    @Test
    fun failureAfterCopyCommitIsDistinguishedFromFailureBeforeCommit() {
        val repository =
            object : CanvasRepository by base {
                override suspend fun finishRecoveryCopy(
                    projectId: Long,
                    copyId: Long,
                ): Unit = throw IOException("Cannot retire autosave")
            }
        val controller = controller(repository)
        controller.saveCopy(1L) { throw IOException("Copy failed") }
        assertEquals(RecoveryFailure.INCOMPLETE, controller.failure.value)
        controller.saveCopy(1L) { 2L }
        assertEquals(RecoveryFailure.COPY_SAVED, controller.failure.value)
        assertEquals(2, errors.size)
        controller.dismiss()
        assertNull(controller.failure.value)
        assertTrue(controller.hasUnresolvedRecovery)
    }

    @Test
    fun retryClearsTheErrorAndSwitchingProjectCannotPublishAStaleFailure() {
        val controller = controller(base)
        val gate = CompletableDeferred<Long>()
        controller.saveCopy(1L) { throw IOException("Not enough storage") }
        assertEquals(RecoveryFailure.INCOMPLETE, controller.failure.value)
        controller.saveCopy(1L) { gate.await() }
        assertNull(controller.failure.value)
        assertTrue(controller.busy.value)
        controller.onProjectOpening(3L)
        controller.onProjectOpened(3L, recoveryAvailable = false)
        gate.complete(2L)
        assertFalse(controller.busy.value)
        assertNull(controller.failure.value)
        assertFalse(controller.hasUnresolvedRecovery)
        assertEquals("Not enough storage", errors.single().message)
    }
}
