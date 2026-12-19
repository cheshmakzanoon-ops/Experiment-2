package com.artflow.studio.presentation

import androidx.lifecycle.viewModelScope
import com.artflow.studio.core.canvas.CanvasOperations
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.data.export.PendingImports
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.data.repository.canvas.CanvasRasterBudget
import com.artflow.studio.domain.model.Project
import com.artflow.studio.domain.model.settings.AppSettings
import com.artflow.studio.domain.repository.ProjectRepository
import com.artflow.studio.domain.repository.settings.SettingsRepository
import com.artflow.studio.presentation.ui.viewmodel.ArtworkCreation
import com.artflow.studio.presentation.ui.viewmodel.MainUiState
import com.artflow.studio.presentation.ui.viewmodel.MainViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.io.IOException

/** Exercise the gallery's real write, retry and one-time navigation boundaries with a 64 × 64 device limit. */
@OptIn(ExperimentalCoroutinesApi::class)
class GalleryCreationTest {
    @Test
    fun presetsCustomSizesAndImportsCheckTheActualCanvasBeforeAnyWrite() =
        galleryTest { fixture ->
            val gallery = fixture.gallery
            val oversized = CanvasOperations.Preset("Too large", 65, 64, 72)
            gallery.createProject("Preset", oversized, 8, 8, 72, true, null)
            runCurrent()
            assertEquals(ArtworkCreation.Failed, gallery.creation.value)
            gallery.createProject("Custom", null, 64, 65, 72, true, null)
            runCurrent()
            assertEquals(ArtworkCreation.Failed, gallery.creation.value)
            gallery.createProject("Invalid DPI", null, 16, 16, 0, true, null)
            runCurrent()
            assertEquals(ArtworkCreation.Failed, gallery.creation.value)
            val refused = runCatching { gallery.createImportedProject("Photo", 65, 64, 72) }.exceptionOrNull()
            assertTrue(refused is IllegalArgumentException)
            assertEquals(0, fixture.attempts)
            assertNull(fixture.defaultPreset)
            assertNull(PendingImports.takeProfile(ID))
            assertEquals(ID, gallery.createImportedProject("Photo", 64, 64, 72))
            assertEquals(1, fixture.attempts)
        }

    @Test
    fun duplicateSubmissionsAndALatePreferenceFailureCannotLoseOrReopenTheCommittedArtwork() =
        galleryTest { fixture ->
            val gallery = fixture.gallery
            val preset = CanvasOperations.Preset("Small", 64, 64, 300)
            val gate = CompletableDeferred<Unit>()
            fixture.beforeSave = { gate.await() }
            fixture.failPreferences = true
            gallery.createProject("Ink", preset, 500, 900, 72, true, "Sketches")
            gallery.createProject("Duplicate", null, 8, 8, 72, false, null)
            runCurrent()
            assertEquals(ArtworkCreation.Saving, gallery.creation.value)
            assertFalse(gallery.finishCreation(ArtworkCreation.Idle))
            assertFalse(gallery.finishCreation(ArtworkCreation.Saving))
            assertNull(PendingImports.takeProfile(ID))
            gate.complete(Unit)
            runCurrent()
            assertEquals(ArtworkCreation.Created(ID), gallery.creation.value)
            gallery.createProject("Duplicate", null, 8, 8, 72, false, null)
            runCurrent()
            assertEquals(1, fixture.attempts)
            val saved = fixture.rows.single()
            assertEquals("Ink", saved.name)
            assertEquals("Sketches", saved.stack)
            assertEquals(64, saved.width)
            assertEquals(64, saved.height)
            assertEquals(300, saved.dpi)
            assertEquals(ColorProfile.DISPLAY_P3, PendingImports.takeProfile(ID))
            assertEquals("Small", fixture.defaultPreset)
            assertTrue(gallery.finishCreation(ArtworkCreation.Created(ID)))
            assertFalse(gallery.finishCreation(ArtworkCreation.Created(ID)))
        }

    @Test
    fun failedAndCancelledSavesCanRetryWithoutPublishingAnIdOrColourProfile() =
        galleryTest { fixture ->
            val gallery = fixture.gallery
            fixture.beforeSave = { throw IOException("No space") }
            gallery.createProject("Draft", null, 16, 16, 72, true, null)
            runCurrent()
            assertEquals(ArtworkCreation.Failed, gallery.creation.value)
            fixture.beforeSave = { throw CancellationException("Interrupted") }
            gallery.createProject("Draft", null, 16, 16, 72, true, null)
            runCurrent()
            assertEquals(ArtworkCreation.Idle, gallery.creation.value)
            assertTrue(fixture.rows.isEmpty())
            assertNull(PendingImports.takeProfile(ID))
            fixture.beforeSave = {}
            gallery.createProject("   ", null, 16, 16, 72, false, null)
            runCurrent()
            assertEquals("Untitled artwork", fixture.rows.single().name)
            assertEquals(ArtworkCreation.Created(ID), gallery.creation.value)
        }

    @Test
    fun aFailedGalleryReadCanRetryWhileKeepingTheSearchAndOnlyOneObserver() =
        galleryTest { fixture ->
            val gallery = fixture.gallery
            fixture.failRead = true
            runCurrent()
            assertTrue(gallery.uiState.value is MainUiState.Error)
            gallery.setQuery("   ink ")
            assertTrue(gallery.uiState.value is MainUiState.Error)
            fixture.rows += Project(1, "Ink", "", null, 8, 8, 72, 1, 1)
            fixture.rows += Project(2, "Other", "", null, 8, 8, 72, 1, 2, stack = "Studies")
            fixture.failRead = false
            gallery.retryGallery()
            gallery.retryGallery()
            val state =
                withContext(Dispatchers.Default) {
                    withTimeout(5_000) { gallery.uiState.first { it is MainUiState.Success } }
                } as MainUiState.Success
            assertEquals(2, fixture.reads)
            assertEquals(listOf(1L), state.projects.map(Project::id))
            assertEquals(listOf("Studies"), state.stackNames)
            gallery.setQuery("   ")
            assertEquals(listOf(2L, 1L), (gallery.uiState.value as MainUiState.Success).projects.map(Project::id))
        }

    @Test
    fun stackMovesKeepPairsTogetherAndNeverTreatAnInvalidNameAsRemoval() =
        galleryTest { fixture ->
            val gallery = fixture.gallery
            val pair = listOf(7L, 9L)
            gallery.moveToStack(pair, " Studies ")
            gallery.moveToStack(7L, "Bad\tName")
            runCurrent()
            assertEquals(listOf(pair to "Studies"), fixture.moves)
            val large = (1L..1_100L).toList()
            gallery.moveToStack(large, null)
            runCurrent()
            val removal = fixture.moves.drop(1)
            assertEquals(large, removal.flatMap { it.first })
            assertTrue(removal.all { it.second == null && it.first.size < 999 })
        }

    private fun galleryTest(test: suspend TestScope.(Fixture) -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val fixture = Fixture()
            try {
                test(fixture)
            } finally {
                fixture.gallery.viewModelScope.cancel()
                PendingImports.takeProfile(ID)
                Dispatchers.resetMain()
            }
        }

    private class Fixture {
        val rows = mutableListOf<Project>()
        val moves = mutableListOf<Pair<List<Long>, String?>>()
        var beforeSave: suspend () -> Unit = {}
        var attempts = 0
        var reads = 0
        var failRead = false
        var failPreferences = false
        var defaultPreset: String? = null

        private val projects =
            object : ProjectRepository by mock(ProjectRepository::class.java) {
                override fun getAllProjects() =
                    flow {
                        reads++
                        if (failRead) throw IOException("Gallery unavailable")
                        emit(rows.toList())
                    }

                override suspend fun saveProject(project: Project): Long {
                    attempts++
                    beforeSave()
                    rows += project.copy(id = ID)
                    return ID
                }

                override suspend fun setStack(
                    projectIds: List<Long>,
                    stack: String?,
                ) {
                    moves += projectIds to stack
                }
            }

        private val settings =
            object : SettingsRepository by mock(SettingsRepository::class.java) {
                override val settings = flowOf(AppSettings())

                override suspend fun setDefaultPreset(name: String) {
                    defaultPreset = name
                    if (failPreferences) throw IOException("Preferences unavailable")
                }
            }

        val gallery = MainViewModel(projects, settings, mock(ProjectStorage::class.java), CanvasRasterBudget(64L * 64 * 40))
    }

    private companion object {
        const val ID = 734120L
    }
}
