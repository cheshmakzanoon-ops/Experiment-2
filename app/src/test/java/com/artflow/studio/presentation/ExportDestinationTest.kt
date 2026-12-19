package com.artflow.studio.presentation

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportResult
import com.artflow.studio.data.export.ArtworkExporter
import com.artflow.studio.data.export.TimelapseRecorder
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.domain.repository.canvas.CanvasRepository
import com.artflow.studio.presentation.ui.viewmodel.CanvasExportController
import com.artflow.studio.presentation.ui.viewmodel.ExportPrompt
import com.artflow.studio.presentation.ui.viewmodel.ExportUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real controller, export paths, atomic saves and streamed copies. Only the Android destination is simulated. */
@OptIn(ExperimentalCoroutinesApi::class)
class ExportDestinationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun pickerKeepsTheOriginalDescriptorAcrossEqualSizeReplacementAndConsumesOnlyOneAnswer() =
        session {
            val request = picker()
            var launches = 0
            request.launchOnce { launches++ }
            request.launchOnce { launches++ }
            submit(ExportPrompt.Document(result))
            assertSame(request, controller.prompt.value)
            assertEquals(1, launches)
            val replacement = bytes.reversedArray()
            storage.saveExport(PROJECT, source.name, replacement)

            request.respond { destination }
            request.respond { error("A repeated callback must be ignored") }
            settle()

            assertEquals(1, opens)
            assertArrayEquals(bytes, received.toByteArray())
            assertArrayEquals(replacement, source.readBytes())
            assertEquals(listOf("Saved the exported file to the chosen location"), messages)
        }

    @Test
    fun supersededPickerAndReconstructedResultCannotWriteOrTakeTheRetry() =
        session {
            val original = picker()
            controller.reset()
            val later = result.copy()
            state.value = ExportUiState.Done(later, 2)
            submit(ExportPrompt.Document(result))
            submit(ExportPrompt.Document(later.copy()))
            val retry = picker(later)
            assertNotEquals(original.id, retry.id)
            original.respond { error("A superseded callback must not consume its destination") }
            assertSame(retry, controller.prompt.value)
            retry.respond { null }
            settle()
            verifyNoInteractions(resolver)
            assertTrue(messages.isEmpty())
        }

    @Test
    fun permissionDenialReportsOnceAndLateGrantAfterSwitchCannotPublishAnotherArtwork() =
        session {
            val denied = permission()
            denied.respond { false }
            settle()
            assertEquals(listOf("Storage permission was not granted. Use Save file instead."), messages)
            val pending = permission()
            controller.reset()
            project = PROJECT + 1
            state.value = ExportUiState.Done(result.copy(), 2)
            pending.respond { error("This permission grant belongs to the previous artwork") }
            settle()
            verifyNoInteractions(resolver)
            assertEquals(1, messages.size)
        }

    @Test
    fun cancelledPickerAndFailedLaunchAllowRetryWithoutOpeningOrLeakingAnEarlierDestination() =
        session {
            picker().respond { null }
            settle()
            assertTrue(messages.isEmpty())
            val failed = picker()
            failed.launchOnce { throw SecurityException("provider unavailable") }
            settle()
            assertTrue(messages.single().contains("Could not save"))
            failed.respond { error("No callback is valid after launch failed") }
            verifyNoInteractions(resolver)

            picker().respond { destination }
            settle()
            assertEquals(1, opens)
            assertArrayEquals(bytes, received.toByteArray())
            assertEquals(2, messages.size)
        }

    @Test
    fun sourceTruncatedWhileChoosingAndInvalidSchemeNeverOpenADestination() =
        session {
            val pending = picker()
            source.writeBytes(byteArrayOf(1))
            pending.respond { destination }
            settle()
            verifyNoInteractions(resolver)
            assertTrue(messages.single().contains("Could not save"))
            storage.saveExport(PROJECT, source.name, bytes)
            `when`(destination.scheme).thenReturn("file")
            picker().respond { destination }
            settle()
            verifyNoInteractions(resolver)
            assertEquals(2, messages.size)
            assertArrayEquals(bytes, source.readBytes())
        }

    @Test
    fun providerFailureClosesTheOutputKeepsTheOriginalAndAllowsAnotherDestination() =
        session {
            var closed = false
            output =
                object : OutputStream() {
                    override fun write(value: Int) = throw IOException("private provider detail")

                    override fun close() {
                        closed = true
                    }
                }
            picker().respond { destination }
            settle()
            assertTrue(closed)
            assertFalse(messages.single().contains("private provider detail"))
            assertArrayEquals(bytes, source.readBytes())
            output = received
            picker().respond { destination }
            settle()
            assertEquals(2, opens)
            assertArrayEquals(bytes, received.toByteArray())
            assertTrue(messages.last().startsWith("Saved"))
        }

    @Test
    fun providerAlreadyWritingFinishesOnlyTheRequestedBytesAndDoesNotNotifyTheNextSession() =
        session {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val delayed =
                object : ByteArrayOutputStream() {
                    override fun write(
                        input: ByteArray,
                        offset: Int,
                        length: Int,
                    ) {
                        started.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS)) { "Provider was never released" }
                        super.write(input, offset, length)
                    }
                }
            output = delayed
            try {
                picker().respond { destination }
                await { started.await() }
                controller.reset()
                storage.saveExport(PROJECT, source.name, bytes.reversedArray())
                state.value = ExportUiState.Done(result.copy(), 2)
            } finally {
                release.countDown()
            }
            settle()
            assertArrayEquals(bytes, delayed.toByteArray())
            assertArrayEquals(bytes.reversedArray(), source.readBytes())
            assertTrue(messages.isEmpty())
        }

    @Test
    fun editorCancellationWhileWaitingDropsThePromptAndIgnoresLateCallbacks() =
        session {
            val pending = picker()
            close()
            assertNull(controller.prompt.value)
            pending.respond { error("The editor no longer owns a destination") }
            verifyNoInteractions(resolver)
            assertTrue(messages.isEmpty())
        }

    private fun session(block: suspend Fixture.() -> Unit) =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            try {
                val fixture = Fixture(temporary.newFolder("files"))
                try {
                    fixture.storage.saveExport(PROJECT, fixture.source.name, fixture.bytes)
                    fixture.block()
                } finally {
                    fixture.close()
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    private class Fixture(
        files: File,
    ) {
        val resolver = mock(ContentResolver::class.java)
        val destination = mock(Uri::class.java)
        val received = ByteArrayOutputStream()
        var output: OutputStream = received
        var opens = 0
        var project = PROJECT
        val messages = mutableListOf<String>()
        private val owner = SupervisorJob()
        private val context =
            mock(Context::class.java).also {
                `when`(it.filesDir).thenReturn(files)
                `when`(it.contentResolver).thenReturn(resolver)
            }
        val storage = ProjectStorage(context)
        val source = File(files, "exports/$PROJECT/Scene.mp4")
        val bytes = ByteArray(256 * 1024 + 5) { (it * 17).toByte() }
        val result = ExportResult(ExportFormat.MP4, source.absolutePath, source.name, bytes.size.toLong(), 32, 16)
        val state = MutableStateFlow<ExportUiState>(ExportUiState.Done(result, 1))
        val controller =
            CanvasExportController(
                mock(CanvasRepository::class.java),
                ArtworkExporter(context, storage),
                mock(TimelapseRecorder::class.java),
                state,
                CoroutineScope(owner + Dispatchers.Main.immediate),
                { project to "Scene" },
                {},
            )

        init {
            `when`(destination.scheme).thenReturn("content")
            `when`(destination.authority).thenReturn("test.documents")
            `when`(resolver.openOutputStream(destination, "wt")).thenAnswer {
                opens++
                output
            }
        }

        fun submit(request: ExportPrompt<*>) = controller.save(request, messages::add)

        suspend fun picker(selected: ExportResult = result): ExportPrompt.Document = present(ExportPrompt.Document(selected))

        suspend fun permission(): ExportPrompt.Gallery = present(ExportPrompt.Gallery(result, needsPermission = true))

        private suspend fun <T : ExportPrompt<*>> present(request: T): T {
            submit(request)
            await { controller.prompt.first { it === request } }
            return request
        }

        suspend fun settle() {
            await { owner.children.toList().joinAll() }
            assertNull(controller.prompt.value)
        }

        suspend fun close() = owner.cancelAndJoin()
    }

    private companion object {
        const val PROJECT = 71L

        suspend fun <T> await(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(10_000) { block() } }
    }
}
