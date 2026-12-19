package com.artflow.studio.presentation.ui.viewmodel

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.artflow.studio.core.canvas.CanvasOperations
import com.artflow.studio.core.color.ColorProfile
import com.artflow.studio.core.color.Palette
import com.artflow.studio.core.gallery.GalleryOrder
import com.artflow.studio.core.gallery.GalleryShareRequests
import com.artflow.studio.data.export.PendingImports
import com.artflow.studio.data.local.ProjectStorage
import com.artflow.studio.data.local.ShareExportFiles
import com.artflow.studio.data.local.SharedCopyCleanupResult
import com.artflow.studio.data.repository.canvas.CanvasRasterBudget
import com.artflow.studio.domain.model.Project
import com.artflow.studio.domain.model.settings.AccentChoice
import com.artflow.studio.domain.model.settings.AppSettings
import com.artflow.studio.domain.model.settings.GallerySort
import com.artflow.studio.domain.model.settings.ThemeMode
import com.artflow.studio.domain.repository.ProjectRepository
import com.artflow.studio.domain.repository.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/** Gallery state. */
sealed class MainUiState {
    object Loading : MainUiState()

    data class Success(
        val projects: List<Project>,
        val storageBytes: Long,
        /** Move destinations include stacks whose members do not match the current search. */
        val stackNames: List<String>,
    ) : MainUiState()

    data class Error(
        val message: String,
    ) : MainUiState()
}

/** A committed ID belongs to the current gallery until its resumed screen opens it. */
internal sealed interface ArtworkCreation {
    data object Idle : ArtworkCreation

    data object Saving : ArtworkCreation

    data object Failed : ArtworkCreation

    data class Created(
        val id: Long,
    ) : ArtworkCreation
}

/**
 * Gallery / project list.
 *
 * Sorting, searching, favourites and deletion all go through `ProjectRepository`, and deleting a
 * project also removes its files so a deleted artwork cannot reappear on the next scan.
 */
@HiltViewModel
class MainViewModel
    internal constructor(
        private val projectRepository: ProjectRepository,
        private val settingsRepository: SettingsRepository,
        private val storage: ProjectStorage,
        internal val canvasBudget: CanvasRasterBudget,
    ) : ViewModel() {
        @Inject
        constructor(
            projectRepository: ProjectRepository,
            settingsRepository: SettingsRepository,
            storage: ProjectStorage,
        ) : this(projectRepository, settingsRepository, storage, CanvasRasterBudget())

        private val _uiState = MutableStateFlow<MainUiState>(MainUiState.Loading)
        val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

        private val creationState = MutableStateFlow<ArtworkCreation>(ArtworkCreation.Idle)
        internal val creation: StateFlow<ArtworkCreation> = creationState.asStateFlow()

        private val _settings = MutableStateFlow(AppSettings())
        val settings: StateFlow<AppSettings> = _settings.asStateFlow()

        private val _settingsLoaded = MutableStateFlow(false)
        val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

        private val _paletteRecoveryRunning = MutableStateFlow(false)
        val paletteRecoveryRunning: StateFlow<Boolean> = _paletteRecoveryRunning.asStateFlow()

        private val sharedCopyStorageState = MutableStateFlow(SharedCopyStorageState())
        internal val sharedCopyStorage: StateFlow<SharedCopyStorageState> = sharedCopyStorageState.asStateFlow()

        private val _query = MutableStateFlow("")
        val query: StateFlow<String> = _query.asStateFlow()

        private val messages = Channel<String>(Channel.BUFFERED)
        val messageFlow: Flow<String> = messages.receiveAsFlow()

        internal val galleryShares = GalleryShareRequests()
        internal val importedArtworks = GalleryImportQueue()

        private var allProjects: List<Project> = emptyList()
        private var stackNames: List<String> = emptyList()
        private var storageBytes = 0L
        private var projectsLoaded = false
        private var settingsObserver: Job? = null
        private var projectsObserver: Job? = null
        private val galleryErrors =
            CoroutineExceptionHandler { _, error ->
                Timber.e(error, "Gallery operation failed")
                messages.trySend(error.message ?: "The operation could not be completed")
            }

        init {
            observeGallery()
        }

        internal fun retryGallery() {
            if (_uiState.value is MainUiState.Error) observeGallery()
        }

        private fun observeGallery() {
            settingsObserver?.cancel()
            projectsObserver?.cancel()
            projectsLoaded = false
            _uiState.value = MainUiState.Loading
            val loadErrors =
                CoroutineExceptionHandler { _, error ->
                    Timber.e(error, "Could not load the gallery")
                    _uiState.value = MainUiState.Error("Could not load the gallery")
                }
            settingsObserver =
                viewModelScope.launch(loadErrors) {
                    settingsRepository.settings.collect { stored ->
                        if (stored.paletteRecoveryRequired && !_settings.value.paletteRecoveryRequired) {
                            messages.trySend(
                                "Saved palettes need recovery. Your artwork is available; open Settings to preserve the palette data.",
                            )
                        }
                        _settings.value = stored
                        _settingsLoaded.value = true
                        publish()
                    }
                }
            projectsObserver =
                viewModelScope.launch(loadErrors) {
                    projectRepository.getAllProjects().collect { projects ->
                        allProjects = projects
                        stackNames = projects.mapNotNull(Project::stack).distinct().sorted()
                        storageBytes = withContext(Dispatchers.IO) { storage.totalStorageBytes() }
                        projectsLoaded = true
                        publish()
                    }
                }
        }

        private fun publish() {
            if (!projectsLoaded || !_settingsLoaded.value || _uiState.value is MainUiState.Error) return
            val settings = _settings.value
            val query = _query.value.trim()
            val filtered =
                if (query.isEmpty()) {
                    allProjects
                } else {
                    allProjects.filter { it.name.contains(query, ignoreCase = true) }
                }
            _uiState.value = MainUiState.Success(sortProjects(filtered, settings), storageBytes, stackNames)
        }

        private fun sortProjects(
            projects: List<Project>,
            settings: AppSettings,
        ): List<Project> =
            when (settings.gallerySort) {
                GallerySort.RECENT -> projects.sortedByDescending { it.modifiedAt }
                GallerySort.CREATED -> projects.sortedByDescending { it.createdAt }
                GallerySort.NAME -> projects.sortedBy { it.name.lowercase() }
                GallerySort.SIZE -> projects.sortedByDescending { it.width.toLong() * it.height }
                GallerySort.MANUAL ->
                    GalleryOrder.arrange(projects.sortedByDescending { it.createdAt }, settings.galleryOrder, Project::id)
            }

        /**
         * Drag-to-arrange: puts the artwork [movedId] just before (or, with [after], just after) [targetId], as the gallery
         * is shown now, and keeps that arrangement by switching the sort to Manual.
         */
        fun reorder(
            movedId: Long,
            targetId: Long,
            after: Boolean,
        ) {
            viewModelScope.launch(galleryErrors) {
                settingsRepository.update { current ->
                    val shown = sortProjects(allProjects, current).map { it.id }
                    val moved = GalleryOrder.move(shown, movedId, targetId, after)
                    current.copy(
                        gallerySort = GallerySort.MANUAL,
                        galleryOrder = GalleryOrder.tidy(moved, allProjects.mapTo(HashSet()) { it.id }),
                    )
                }
            }
        }

        /** Renames the stack [from], or merges it into the stack [to] if that exists. */
        fun renameStack(
            from: String,
            to: String,
        ) {
            val name = cleanStackName(to) ?: return
            if (name == from) return
            viewModelScope.launch(galleryErrors) { projectRepository.renameStack(from, name) }
        }

        /** Takes every artwork out of the stack [name] and back into the main gallery. */
        fun dissolveStack(name: String) {
            viewModelScope.launch(galleryErrors) { projectRepository.renameStack(name, null) }
        }

        fun setQuery(query: String) {
            _query.value = query
            publish()
        }

        internal fun createProject(
            name: String,
            preset: CanvasOperations.Preset?,
            width: Int,
            height: Int,
            dpi: Int,
            wideColor: Boolean,
            stack: String?,
        ) {
            val state = creationState.value
            if (state != ArtworkCreation.Idle && state != ArtworkCreation.Failed) return
            if (!creationState.compareAndSet(state, ArtworkCreation.Saving)) return
            viewModelScope.launch(galleryErrors) {
                try {
                    val id = createProjectRecord(name.trim(), preset, width, height, dpi, stack)
                    if (wideColor) PendingImports.putProfile(id, ColorProfile.DISPLAY_P3)
                    creationState.value = ArtworkCreation.Created(id)
                    // Preference persistence is independent. Its failure must not turn a committed
                    // artwork into an apparent failure that the artist would submit a second time.
                    preset?.let { setDefaultPreset(it.name) }
                } catch (cancelled: CancellationException) {
                    creationState.compareAndSet(ArtworkCreation.Saving, ArtworkCreation.Idle)
                    throw cancelled
                } catch (error: Exception) {
                    Timber.e(error, "Could not create project")
                    creationState.compareAndSet(ArtworkCreation.Saving, ArtworkCreation.Failed)
                }
            }
        }

        /** Ignore stale dismiss callbacks while saving, and deliver each successful creation only once. */
        internal fun finishCreation(state: ArtworkCreation): Boolean =
            state != ArtworkCreation.Saving && creationState.compareAndSet(state, ArtworkCreation.Idle)

        /** Creates an import destination in the caller's job so failures and cancellation retain resource ownership. */
        suspend fun createImportedProject(
            name: String,
            width: Int,
            height: Int,
            dpi: Int,
        ): Long = createProjectRecord(name, null, width, height, dpi, null)

        private suspend fun createProjectRecord(
            name: String,
            preset: CanvasOperations.Preset?,
            width: Int,
            height: Int,
            dpi: Int,
            stack: String?,
        ): Long {
            val now = System.currentTimeMillis()
            val project =
                Project(
                    name = name.ifBlank { "Untitled artwork" },
                    filePath = "",
                    thumbnailPath = null,
                    width = preset?.width ?: width,
                    height = preset?.height ?: height,
                    dpi = preset?.dpi ?: dpi,
                    createdAt = now,
                    modifiedAt = now,
                    stack = stack,
                )
            require(CanvasOperations.isSizeSafe(project.width, project.height)) { "This canvas is too large" }
            require(project.dpi in CanvasOperations.MIN_DPI..CanvasOperations.MAX_DPI) { "Invalid canvas DPI" }
            require(canvasBudget.allowsCanvas(project.width, project.height)) {
                "This canvas needs more memory than this device provides. Choose smaller dimensions."
            }
            return projectRepository.saveProject(project)
        }

        fun rename(
            project: Project,
            name: String,
        ) {
            if (name.isBlank()) return
            viewModelScope.launch(galleryErrors) {
                projectRepository.renameProject(project.id, name.trim(), System.currentTimeMillis())
            }
        }

        /** The artwork's last saved full image, or its thumbnail, for the gallery preview. */
        fun previewImage(project: Project): java.io.File? =
            storage.flattenedFile(project.id).takeIf { it.isFile } ?: project.thumbnailPath?.let { java.io.File(it) }?.takeIf { it.isFile }

        /** Copies the artwork's last saved image into the shareable exports folder; null if it was never saved. */
        suspend fun shareablePng(project: Project): java.io.File? {
            // A card can outlive its database row while the gallery's flow refresh is pending.
            // Do not recreate a deleted project's directories to inspect a stale card.
            if (projectRepository.getProjectById(project.id) == null) return null
            val paths =
                withContext(Dispatchers.IO) {
                    val source = storage.flattenedFile(project.id).takeIf { it.isFile } ?: return@withContext null
                    source to storage.exportsDir(project.id)
                } ?: return null
            val name =
                project.name
                    .filter { it.isLetterOrDigit() || it in " -_" }
                    .trim()
                    .ifEmpty { "Artwork" }
                    .take(MAX_STACK_NAME)
            return ShareExportFiles.copy(paths.second, "$name.png", paths.first)
        }

        /** Only an explicit removal can return an artwork to the main gallery. */
        fun moveToStack(
            projectId: Long,
            stack: String?,
        ) = moveToStack(listOf(projectId), stack)

        internal fun moveToStack(
            projectIds: List<Long>,
            stack: String?,
        ) {
            val name = if (stack == null) null else cleanStackName(stack) ?: return
            viewModelScope.launch(galleryErrors) {
                // A drag onto another artwork moves both in one statement. Very large selections
                // must stay below the SQLite parameter limit on Android 8 (including the name).
                projectIds.chunked(MAX_STACK_BATCH).forEach { ids -> projectRepository.setStack(ids, name) }
            }
        }

        fun toggleFavorite(project: Project) {
            viewModelScope.launch(galleryErrors) { projectRepository.toggleFavorite(project.id, !project.isFavorite) }
        }

        /** Stars or un-stars every one of [projects]. */
        fun setFavorite(
            projects: List<Project>,
            favorite: Boolean,
        ) {
            viewModelScope.launch(galleryErrors) { projects.forEach { projectRepository.toggleFavorite(it.id, favorite) } }
        }

        fun duplicate(project: Project) {
            viewModelScope.launch(galleryErrors) {
                projectRepository.duplicateProject(project.id)
                messages.send("Duplicated ${project.name}")
            }
        }

        /** Adds the artwork in an `.artflow` file to the gallery, with every layer and frame, and opens it. */
        fun importPackage(
            bytes: ByteArray,
            onImported: (Long) -> Unit,
        ) {
            viewModelScope.launch(galleryErrors) {
                val id = projectRepository.importPackage(bytes)
                storageBytes = withContext(Dispatchers.IO) { storage.totalStorageBytes() }
                onImported(id)
            }
        }

        /** The caller owns its staged file until this suspend operation finishes; no coroutine handoff can lose it. */
        suspend fun importPackageFile(file: java.io.File): ProjectRepository.ImportedPackage {
            val result = projectRepository.importPackageFile(file)
            PendingImports.putDependencyNotice(result.projectId, result.missingFonts, result.missingGrains)
            storageBytes = withContext(Dispatchers.IO) { storage.totalStorageBytes() }
            return result
        }

        /** Awaits a new custom palette's durable write before the gallery reports an import. */
        suspend fun addPalette(
            name: String,
            colors: List<Int>,
        ) {
            settingsRepository.addPalette(Palette(id = System.currentTimeMillis(), name = name, colors = colors, category = "Custom"))
        }

        fun delete(project: Project) {
            val deletion = galleryShares.beginDeletion(project.id) ?: return
            viewModelScope
                .launch(galleryErrors) {
                    deletion.complete {
                        projectRepository.deleteProjectById(project.id)
                        importedArtworks.remove(project.id)
                        PendingImports.discardProject(project.id)
                        withContext(Dispatchers.IO) { storage.deleteProjectFiles(project.id) }
                    }
                    storageBytes = withContext(Dispatchers.IO) { storage.totalStorageBytes() }
                    publish()
                    messages.send("Deleted ${project.name}")
                }.invokeOnCompletion { deletion.release() }
        }

        /** Saves a canvas size under its name, replacing a saved preset of the same name. */
        fun saveCanvasPreset(preset: CanvasOperations.Preset) {
            val named = preset.copy(name = CanvasOperations.presetName(preset.name))
            if (!CanvasOperations.isValidPreset(named)) return
            viewModelScope.launch(galleryErrors) {
                settingsRepository.update { settings ->
                    val others = settings.savedCanvasPresets.filter { it.name != named.name }
                    settings.copy(savedCanvasPresets = (listOf(named) + others).take(CanvasOperations.MAX_SAVED_PRESETS))
                }
            }
        }

        fun deleteCanvasPreset(name: String) {
            viewModelScope.launch(galleryErrors) {
                settingsRepository.update { settings ->
                    settings.copy(savedCanvasPresets = settings.savedCanvasPresets.filter { it.name != name })
                }
            }
        }

        fun setSort(sort: GallerySort) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setGallerySort(sort) }
        }

        fun setThemeMode(mode: ThemeMode) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setThemeMode(mode) }
        }

        fun setAccent(accent: AccentChoice) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setAccent(accent) }
        }

        fun setHighContrast(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setHighContrast(enabled) }
        }

        fun setReduceMotion(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setReduceMotion(enabled) }
        }

        fun setUiScale(scale: Float) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setUiScale(scale) }
        }

        fun setLargeTouchTargets(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setLargeTouchTargets(enabled) }
        }

        fun setCheckerboard(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setCheckerboard(enabled) }
        }

        fun setOnionSkin(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setOnionSkin(enabled) }
        }

        fun setSymmetryGuides(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setSymmetryGuides(enabled) }
        }

        fun setPerspectiveGuides(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setPerspectiveGuides(enabled) }
        }

        fun setSnapToGuides(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setSnapToGuides(enabled) }
        }

        fun setStylusOnly(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setStylusOnly(enabled) }
        }

        fun setHaptics(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setHaptics(enabled) }
        }

        fun setTimelapseRecordingAllowed(enabled: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.update { it.copy(recordTimelapse = enabled) } }
        }

        fun setAutosave(
            enabled: Boolean,
            intervalMs: Long,
        ) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setAutosave(enabled, intervalMs) }
        }

        fun setDefaultPreset(name: String) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setDefaultPreset(name) }
        }

        fun setOnboardingSeen(seen: Boolean) {
            viewModelScope.launch(galleryErrors) { settingsRepository.setOnboardingSeen(seen) }
        }

        fun dismissTip(id: String) {
            viewModelScope.launch(galleryErrors) { settingsRepository.dismissTip(id) }
        }

        /** Brings back every tip the user has hidden, so Help can always be re-read. */
        fun restoreTips() {
            viewModelScope.launch(galleryErrors) {
                settingsRepository.update { it.copy(dismissedTips = emptySet()) }
            }
        }

        fun clearRecentColors() {
            viewModelScope.launch(galleryErrors) { settingsRepository.clearRecentColors() }
        }

        fun backUpAndResetPalettes(
            resolver: ContentResolver,
            destination: Uri,
        ) {
            if (_paletteRecoveryRunning.value) return
            _paletteRecoveryRunning.value = true
            viewModelScope.launch(galleryErrors) {
                try {
                    val reset =
                        settingsRepository.backupAndResetUnreadablePalettes { original ->
                            writePaletteBackup(resolver, destination, original)
                        }
                    messages.send(if (reset) "Palette data backed up. You can now save new palettes." else "No palette recovery is needed.")
                } finally {
                    _paletteRecoveryRunning.value = false
                }
            }
        }

        private suspend fun writePaletteBackup(
            resolver: ContentResolver,
            destination: Uri,
            original: String,
        ) = withContext(Dispatchers.IO) {
            val stream =
                resolver.openOutputStream(destination, "wt")
                    ?: throw IOException("The backup destination could not be opened")
            stream.bufferedWriter(Charsets.UTF_8).use { it.write(original) }
        }

        internal fun refreshSharedCopies() = updateSharedCopyStorage(remove = false)

        internal fun removeSharedCopies() = updateSharedCopyStorage(remove = true)

        private fun updateSharedCopyStorage(remove: Boolean) {
            if (sharedCopyStorageState.value.busy) return
            sharedCopyStorageState.value = sharedCopyStorageState.value.copy(refreshing = !remove, removing = remove, error = null)
            viewModelScope.launch(galleryErrors) {
                try {
                    val (summary, total, cleanup) =
                        withContext(Dispatchers.IO) {
                            val cleanup = if (remove) storage.removeSharedCopies() else null
                            Triple(cleanup?.remaining ?: storage.sharedCopySummary(), storage.totalStorageBytes(), cleanup)
                        }
                    storageBytes = total
                    publish()
                    sharedCopyStorageState.value = SharedCopyStorageState(summary = summary)
                    cleanup?.let { messages.send(sharedCopyCleanupMessage(it)) }
                } catch (failed: IOException) {
                    sharedCopyStorageFailure(failed)
                } catch (failed: SecurityException) {
                    sharedCopyStorageFailure(failed)
                } finally {
                    sharedCopyStorageState.value = sharedCopyStorageState.value.copy(refreshing = false, removing = false)
                }
            }
        }

        private fun sharedCopyStorageFailure(failure: Exception) {
            Timber.w(failure, "Could not refresh shared-copy storage")
            val message = "Shared-copy storage could not be refreshed. Check again to see which copies remain."
            sharedCopyStorageState.value = SharedCopyStorageState(error = message)
            messages.trySend(message)
        }

        private fun sharedCopyCleanupMessage(result: SharedCopyCleanupResult): String {
            val copies = if (result.removedCount == 1) "1 shared copy" else "${result.removedCount} shared copies"
            val removed = "Removed $copies (${result.removedBytes} bytes)."
            return if (result.failedCount > 0) {
                "$removed Some shared-copy folders could not be cleaned; their remaining files were kept."
            } else {
                removed
            }
        }

        fun storageSummary(): String {
            val bytes = storageBytes
            // Double division: Float mantissa precision loses visible accuracy once the value
            // exceeds 16 MB of bytes.
            return when {
                bytes < 1024 * 1024 -> "%.0f KB on device".format(bytes / 1024.0)
                bytes < 1024L * 1024 * 1024 -> "%.1f MB on device".format(bytes / (1024.0 * 1024.0))
                else ->
                    "%.2f GB on device".format(
                        bytes.toDouble() / (1024.0 * 1024.0 * 1024.0),
                    )
            }
        }
    }

internal const val MAX_STACK_NAME = 60
private const val MAX_STACK_BATCH = 998

/** A stack name as stored: trimmed and cut short, or null when nothing usable is left. */
private fun cleanStackName(raw: String): String? = raw.trim().take(MAX_STACK_NAME).takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
