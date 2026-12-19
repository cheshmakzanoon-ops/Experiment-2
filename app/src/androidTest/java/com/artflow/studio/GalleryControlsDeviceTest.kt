package com.artflow.studio

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.data.export.PendingImports
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.data.local.StorageFileTree
import com.artflow.studio.data.local.database.ArtFlowDatabase
import com.artflow.studio.data.repository.BrushLibraryStore
import com.artflow.studio.data.repository.ProjectRepositoryImpl
import com.artflow.studio.data.repository.canvas.CanvasRasterBudget
import com.artflow.studio.data.repository.settings.SettingsRepositoryImpl
import com.artflow.studio.domain.model.Project
import com.artflow.studio.domain.repository.ProjectRepository
import com.artflow.studio.presentation.ui.screens.gallery.GalleryScreen
import com.artflow.studio.presentation.ui.viewmodel.BrushLibraryViewModel
import com.artflow.studio.presentation.ui.viewmodel.MainViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** The compact gallery with real Room writes and a deliberately small device memory allowance. */
@RunWith(AndroidJUnit4::class)
class GalleryControlsDeviceTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var application: Context
    private lateinit var directory: File
    private lateinit var storage: ProjectStorage
    private lateinit var database: ArtFlowDatabase
    private lateinit var projects: ProjectRepositoryImpl
    private lateinit var gallery: MainViewModel
    private lateinit var brushes: BrushLibraryViewModel
    private val opened = CopyOnWriteArrayList<Long>()

    @Before
    fun setup() {
        application = ApplicationProvider.getApplicationContext()
        directory = File(application.filesDir, "gallery-controls-${System.nanoTime()}").apply { check(mkdirs()) }
        val context =
            object : ContextWrapper(application) {
                override fun getFilesDir(): File = directory
            }
        storage = ProjectStorage(context)
        database = Room.inMemoryDatabaseBuilder(application, ArtFlowDatabase::class.java).build()
        projects = ProjectRepositoryImpl(database.projectDao(), storage, database)
        brushes = BrushLibraryViewModel(BrushLibraryStore(database.settingsDao()))
        runBlocking {
            projects.saveProject(Project(0, "Study", "", null, 32, 32, 72, 1, 1, stack = "Sketches"))
            projects.saveProject(Project(0, "Loose", "", null, 32, 32, 72, 2, 2))
        }
    }

    @After
    fun cleanup() {
        runBlocking {
            gallery.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            brushes.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        }
        opened.forEach { PendingImports.takeProfile(it) }
        database.close()
        StorageFileTree.delete(directory, application.filesDir)
    }

    @Test
    fun creationChecksTheDeviceLimitRestoresTheDraftAndRetriesInsideTheOriginalStack() {
        val restore = showGallery(failFirstSave = true)
        compose.onNodeWithContentDescription("Stack Sketches").performClick()
        compose.onNodeWithText("New artwork", useUnmergedTree = true).performClick()
        // Even the built-in HD preset exceeds this fixture's allowance.
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Name").performTextReplacement("Print")
        compose.onNodeWithText("Custom").performClick()
        compose.onNodeWithText("Width").performTextReplacement("1025")
        compose.onNodeWithText("Height").performTextReplacement("1024")
        compose.onNodeWithText("This canvas needs more memory", substring = true).assertExists()
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Width").performTextReplacement("")
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Width").performTextReplacement("64")
        compose.onNodeWithText("Height").performTextReplacement("32")
        compose.onNodeWithText("Dpi").performTextReplacement("1201")
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNodeWithText("Dpi").performTextReplacement("1200")
        compose.onNodeWithText("Display P3 colour profile").performScrollTo().performClick()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Display P3 colour profile").assertIsOn()
        compose.onNodeWithText("Create").assertIsEnabled().performClick()
        compose.onNodeWithText("Could not create this artwork", substring = true).assertExists()
        assertTrue(opened.isEmpty())
        assertEquals(2, rows().size)
        compose.onNodeWithText("Create").performClick()
        compose.waitUntil(15_000) { opened.isNotEmpty() }
        compose.waitForIdle()
        val created = rows().single { it.name == "Print" }
        assertEquals(listOf(created.id), opened.toList())
        assertEquals(64, created.width)
        assertEquals(32, created.height)
        assertEquals(1200, created.dpi)
        assertEquals("Sketches", created.stack)
        assertEquals(ColorProfile.DISPLAY_P3, PendingImports.takeProfile(created.id))
    }

    @Test
    fun anImportCompletedAfterOpeningACardWaitsForTheGalleryAndSurvivesRecreation() {
        val destination =
            object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this)
            }
        compose.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
        val restore =
            showGallery(owner = destination) { id ->
                opened += id
                destination.lifecycle.currentState = Lifecycle.State.STARTED
            }
        val existing = rows().single { it.name == "Loose" }.id
        val imported = rows().single { it.name == "Study" }.id
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        compose.onNodeWithText("Loose").performClick()
        compose.runOnIdle { gallery.importedArtworks.enqueue(imported) }
        restore.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(listOf(existing), opened.toList())
            destination.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.waitUntil(15_000) { opened.size == 2 }
        compose.runOnIdle { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertEquals(listOf(existing, imported), opened.toList())
        compose.runOnIdle { destination.lifecycle.currentState = Lifecycle.State.DESTROYED }
    }

    @Test
    fun retrySearchAndSelectionKeepHiddenArtworkOutOfDeleteConfirmation() {
        showGallery(failFirstRead = true)
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
        selectMode()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        compose.onNodeWithText("Loose").performClick().assertIsOn()
        compose.onNodeWithText("1 selected").assertExists()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.onNodeWithContentDescription("Stack Sketches").performClick()
        compose.onNodeWithContentDescription("Done selecting").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search").performClick()
        compose.onNodeWithContentDescription("Search artworks").performTextReplacement("No matches")
        compose.onNodeWithText("Clear search").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back to gallery").assertExists()
        compose.onNodeWithText("Loose").assertDoesNotExist()
        compose.onNodeWithText("Study").assertExists()
        selectMode()
        compose.onNodeWithText("Study").performClick()
        compose.onNodeWithContentDescription("Delete").performClick()
        compose.onNodeWithText("Delete Study?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(setOf("Loose", "Study"), rows().mapTo(mutableSetOf(), Project::name))
        assertTrue(opened.isEmpty())
    }

    private fun selectMode() {
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Select").performClick()
    }

    private fun rows(): List<Project> = runBlocking { projects.getAllProjects().first() }

    private fun showGallery(
        failFirstRead: Boolean = false,
        failFirstSave: Boolean = false,
        owner: LifecycleOwner? = null,
        onOpen: (Long) -> Unit = { opened += it },
    ): StateRestorationTester {
        val repository =
            object : ProjectRepository by projects {
                private var refuseRead = failFirstRead
                private var refuseSave = failFirstSave

                override fun getAllProjects() =
                    if (refuseRead) {
                        refuseRead = false
                        throw IOException("Temporary read failure")
                    } else {
                        projects.getAllProjects()
                    }

                override suspend fun saveProject(project: Project): Long {
                    if (refuseSave) {
                        refuseSave = false
                        throw IOException("Temporary write failure")
                    }
                    return projects.saveProject(project)
                }
            }
        gallery = MainViewModel(repository, SettingsRepositoryImpl(database.settingsDao()), storage, CanvasRasterBudget(1024L * 1024 * 40))
        val restore = StateRestorationTester(compose)
        restore.setContent {
            MaterialTheme {
                Box(Modifier.requiredWidth(320.dp)) {
                    CompositionLocalProvider(LocalLifecycleOwner provides (owner ?: LocalLifecycleOwner.current)) {
                        GalleryScreen(onOpen, {}, {}, viewModel = gallery, brushLibrary = brushes)
                    }
                }
            }
        }
        if (failFirstRead) {
            compose.waitUntil(15_000) { compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Retry").performClick()
        }
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("New artwork", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        return restore
    }
}
