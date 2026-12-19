package com.artflow.studio.presentation.ui.screens.gallery

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.artflow.studio.presentation.ui.viewmodel.GalleryImportQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GalleryImportNavigationTest : LifecycleOwner {
    override val lifecycle = LifecycleRegistry.createUnsafe(this)
    private val files = Channel<Long>(Channel.UNLIMITED)
    private val queue = GalleryImportQueue()
    private val opened = mutableListOf<Long>()

    @Before
    fun startGallery() {
        Dispatchers.setMain(StandardTestDispatcher())
        lifecycle.currentState = Lifecycle.State.RESUMED
    }

    @After
    fun stopGallery() {
        lifecycle.currentState = Lifecycle.State.DESTROYED
        Dispatchers.resetMain()
    }

    @Test
    fun providerFinishingDuringCardNavigationWaitsForGalleryToReturn() =
        runTest {
            val finish = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val receiver =
                backgroundScope.launch {
                    queue.receiveFiles(lifecycle, files.receiveAsFlow()) { id ->
                        started.complete(Unit)
                        finish.await()
                        queue.enqueue(id)
                        true
                    }
                }
            val delivery = backgroundScope.launch { queue.openWhenResumed(lifecycle, opened::add) }
            files.send(2)
            runCurrent()
            assertTrue(started.isCompleted)

            // The user opens another card. Navigation pauses the gallery before Compose disposes it.
            lifecycle.currentState = Lifecycle.State.STARTED
            finish.complete(Unit)
            runCurrent()
            assertTrue(queue.hasPending)
            assertTrue(opened.isEmpty())
            receiver.cancelAndJoin()
            delivery.cancelAndJoin()

            // A fresh composition uses the same gallery ViewModel and the same queue.
            backgroundScope.launch { queue.openWhenResumed(lifecycle, opened::add) }
            runCurrent()
            assertTrue(opened.isEmpty())
            lifecycle.currentState = Lifecycle.State.RESUMED
            runCurrent()
            assertEquals(listOf(2L), opened)
            assertFalse(queue.hasPending)
        }

    @Test
    fun competingPickerAndIncomingCompletionsOpenOnceInOrderAcrossVisits() =
        runTest {
            backgroundScope.launch { queue.openWhenResumed(lifecycle, opened::add) }
            runCurrent()
            queue.enqueue(1)
            queue.enqueue(2)
            runCurrent()
            assertEquals(listOf(1L), opened)
            assertTrue(queue.hasPending)
            repeat(2) {
                lifecycle.currentState = Lifecycle.State.STARTED
                lifecycle.currentState = Lifecycle.State.RESUMED
                runCurrent()
            }
            assertEquals(listOf(1L, 2L), opened)
            assertFalse(queue.hasPending)
        }

    @Test
    fun leavingWithDeliveryScheduledCannotConsumeAnArtworkOrReopenAManuallyOpenedCard() =
        runTest {
            backgroundScope.launch { queue.openWhenResumed(lifecycle, opened::add) }
            runCurrent()
            queue.enqueue(1)
            lifecycle.currentState = Lifecycle.State.STARTED
            runCurrent()
            assertTrue(opened.isEmpty())
            assertTrue(queue.hasPending)
            queue.remove(1)
            queue.enqueue(2)
            lifecycle.currentState = Lifecycle.State.RESUMED
            runCurrent()
            assertEquals(listOf(2L), opened)
        }

    @Test
    fun pausingIntakeDoesNotStartASecondProviderAndDisposalCancelsTheFirst() =
        runTest {
            val reading = mutableListOf<Long>()
            val closed = mutableListOf<Long>()
            val receiver =
                backgroundScope.launch {
                    queue.receiveFiles(lifecycle, files.receiveAsFlow()) { id ->
                        reading += id
                        try {
                            awaitCancellation()
                        } finally {
                            closed += id
                        }
                    }
                }
            files.send(1)
            runCurrent()
            lifecycle.currentState = Lifecycle.State.STARTED
            files.send(2)
            runCurrent()
            lifecycle.currentState = Lifecycle.State.RESUMED
            runCurrent()
            assertEquals(listOf(1L), reading)
            assertTrue(closed.isEmpty())
            receiver.cancelAndJoin()
            assertEquals(listOf(1L), closed)
            assertEquals(2L, files.tryReceive().getOrThrow())
            assertFalse(queue.hasPending)
        }

    @Test
    fun completedAndQueuedArtworksTakePriorityOverUnstartedFiles() =
        runTest {
            val reading = mutableListOf<Long>()
            queue.enqueue(1)
            files.send(2)
            files.send(3)
            backgroundScope.launch {
                queue.receiveFiles(lifecycle, files.receiveAsFlow()) { id ->
                    reading += id
                    queue.enqueue(id)
                    true
                }
            }
            backgroundScope.launch {
                queue.openWhenResumed(lifecycle) { id ->
                    opened += id
                    lifecycle.currentState = Lifecycle.State.STARTED
                }
            }
            runCurrent()
            assertEquals(listOf(1L), opened)
            assertTrue(reading.isEmpty())
            lifecycle.currentState = Lifecycle.State.RESUMED
            runCurrent()
            assertEquals(listOf(1L, 2L), opened)
            assertEquals(listOf(2L), reading)
            assertEquals(3L, files.tryReceive().getOrThrow())
        }
}
