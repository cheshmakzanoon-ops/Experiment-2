package com.artflow.studio.data.repository.canvas

import android.content.Context
import androidx.lifecycle.viewModelScope
import com.artflow.studio.core.export.ExportFormat
import com.artflow.studio.core.export.ExportOptions
import com.artflow.studio.core.export.PngCodec
import com.artflow.studio.core.pixels.PixelBuffer
import com.artflow.studio.data.export.ArtworkExporter
import com.artflow.studio.data.export.TimelapseRecorder
import com.artflow.studio.data.local.CanvasDocument
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.domain.model.Project
import com.artflow.studio.domain.model.layer.Layer
import com.artflow.studio.domain.model.settings.AppSettings
import com.artflow.studio.domain.repository.ProjectRepository
import com.artflow.studio.domain.repository.settings.SettingsRepository
import com.artflow.studio.presentation.ui.viewmodel.CanvasUiState
import com.artflow.studio.presentation.ui.viewmodel.CanvasViewModel
import com.artflow.studio.presentation.ui.viewmodel.ExportUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** A recovery prompt can coexist with a valid saved document that this device cannot decode. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryPlaceholderTest {
    @get:Rule val temporary = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var storage: ProjectStorage
    private lateinit var repository: CanvasRepositoryImpl
    private lateinit var editor: CanvasViewModel

    @Before
    fun start() {
        Dispatchers.setMain(dispatcher)
        val context = mock(Context::class.java).also { `when`(it.filesDir).thenReturn(temporary.newFolder("files")) }
        storage = ProjectStorage(context, dispatcher)
        // The canvas itself and up to three decoded planes fit. Four valid PNGs exceed the budget.
        repository = CanvasRepositoryImpl(storage, dispatcher, rasterBudget = CanvasRasterBudget(SIZE * SIZE * 40L))
        val projects =
            object : ProjectRepository by mock(ProjectRepository::class.java) {
                override suspend fun getProjectById(projectId: Long) = Project(projectId, "Artwork", "", null, SIZE, SIZE, 72, 1, 1)

                override suspend fun copyRecovery(projectId: Long): Long {
                    storage.copyRecovery(projectId, COPY)
                    return COPY
                }
            }
        val settings = mock(SettingsRepository::class.java)
        `when`(settings.settings).thenReturn(flowOf(AppSettings(autosaveEnabled = false)))
        val recorder =
            mock(TimelapseRecorder::class.java) {
                if (it.method.name == "isRecording") false else RETURNS_DEFAULTS.answer(it)
            }
        editor = CanvasViewModel(repository, projects, settings, ArtworkExporter(context, storage), recorder)
    }

    @After
    fun stop() {
        repository.dispose()
        Dispatchers.resetMain()
    }

    // Stop the editor's recurring timers before runTest drains the shared virtual clock.
    private fun withEditor(block: suspend () -> Unit) =
        runTest {
            try {
                block()
            } finally {
                editor.viewModelScope.cancel()
            }
        }

    @Test
    fun savingACopyCannotAuthorizeSavingOrExportingTheBlankPlaceholder() =
        withEditor {
            val primary = prepareLargePrimary()
            openPrompt()
            editor.saveRecoveryCopy()
            awaitResolution()
            assertTrue(editor.uiState.value is CanvasUiState.Error)
            val copy = requireNotNull(storage.loadDocument(COPY))
            assertEquals("Recovery", copy.layers.single().name)
            assertFalse(storage.hasAutosave(PROJECT))
            assertTrue(runCatching { repository.saveCanvas(PROJECT) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { repository.autosave(PROJECT) }.exceptionOrNull() is IllegalStateException)
            for (format in listOf(ExportFormat.PNG, ExportFormat.ARTFLOW)) {
                editor.export(ExportOptions(format))
                val result = editor.exportState.first { it !is ExportUiState.Running }
                assertTrue(result is ExportUiState.Failed)
            }
            assertTrue(storage.listExports(PROJECT).isEmpty())
            assertFalse(storage.hasAutosave(PROJECT))
            assertArrayEquals(primary, storage.documentFile(PROJECT).readBytes())
            // A larger device can still open every original plane, including after cleanup.
            val larger = CanvasRepositoryImpl(storage)
            try {
                requireNotNull(larger.loadCanvas(PROJECT))
                assertEquals(4, larger.getAllLayers().size)
            } finally {
                larger.dispose()
            }
        }

    @Test
    fun deletingOnlyTheAutosaveStillRequiresASuccessfulRetryBeforeWriting() =
        withEditor {
            val bytes = pixels(1)
            val path = storage.writeRaster(PROJECT, 1, 1, bytes)
            storage.saveDocument(PROJECT, document(listOf(Layer(1, "Saved", 0, rasterFile = path))))
            storage.saveAutosave(PROJECT, recovery())
            assertTrue(storage.resolve(PROJECT, path).delete())
            val primary = storage.documentFile(PROJECT).readBytes()
            openPrompt()
            editor.discardRecovery()
            awaitResolution()
            assertTrue((editor.uiState.value as CanvasUiState.Error).message.contains("Retry"))
            assertFalse(storage.hasAutosave(PROJECT))
            assertTrue(runCatching { repository.saveCanvas(PROJECT) }.isFailure)
            assertArrayEquals(primary, storage.documentFile(PROJECT).readBytes())

            storage.writeRaster(PROJECT, 1, 1, bytes)
            editor.open(PROJECT)
            assertFalse(ready().recoveryAvailable)
            assertFalse(repository.isRecoveryPlaceholder)
            assertEquals("Saved", repository.getAllLayers().single().name)
            repository.saveCanvas(PROJECT)
        }

    @Test
    fun decidingLaterLeavesRecoveryReviewableAndAnExplicitRecoveryEnablesSaving() =
        withEditor {
            prepareLargePrimary()
            openPrompt()
            editor.dismissRecovery()
            assertTrue((editor.uiState.value as CanvasUiState.Error).message.contains("autosave is still available"))
            assertTrue(storage.hasAutosave(PROJECT))
            openPrompt()
            editor.recoverAutosave()
            awaitResolution()
            assertFalse(ready().recoveryAvailable)
            assertFalse(repository.isRecoveryPlaceholder)
            repository.saveCanvas(PROJECT)
            val saved = requireNotNull(storage.loadDocument(PROJECT))
            assertEquals("Recovery", saved.layers.single().name)
        }

    @Test
    fun anArtworkWithOnlyItsFirstAutosaveCanStillUseTheOriginalAfterCopying() =
        withEditor {
            storage.saveAutosave(PROJECT, recovery())
            editor.open(PROJECT)
            assertTrue(ready().recoveryAvailable)
            assertFalse(repository.isRecoveryPlaceholder)
            editor.saveRecoveryCopy()
            awaitResolution()
            assertFalse(ready().recoveryAvailable)
            repository.saveCanvas(PROJECT)
            assertTrue(storage.documentFile(PROJECT).isFile)
        }

    private suspend fun openPrompt() {
        editor.open(PROJECT)
        assertTrue(ready().recoveryAvailable)
        assertTrue(repository.isRecoveryPlaceholder)
    }

    private suspend fun ready(): CanvasUiState.Ready =
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { editor.uiState.first { it !is CanvasUiState.Loading } as CanvasUiState.Ready }
        }

    private suspend fun awaitResolution() {
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { editor.resolvingRecovery.first { !it } }
        }
    }

    private suspend fun prepareLargePrimary(): ByteArray {
        val layers =
            (1..4).map { index ->
                val id = index.toLong()
                Layer(id, "Saved $id", index - 1, rasterFile = storage.writeRaster(PROJECT, id, 1, pixels(index)))
            }
        storage.saveDocument(PROJECT, document(layers))
        storage.saveAutosave(PROJECT, recovery())
        return storage.documentFile(PROJECT).readBytes()
    }

    private fun pixels(value: Int) = PngCodec.encode(PixelBuffer(SIZE, SIZE).apply { fill(0xff123400.toInt() + value) })

    private fun recovery() = document(listOf(Layer(1, "Recovery", 0)))

    private fun document(layers: List<Layer>) =
        CanvasDocument(
            width = SIZE,
            height = SIZE,
            dpi = 72,
            backgroundColor = -1,
            activeLayerId = 1,
            nextLayerId = 5,
            layers = layers,
        )

    private companion object {
        const val SIZE = 16
        const val PROJECT = 98081L
        const val COPY = 98082L
    }
}
