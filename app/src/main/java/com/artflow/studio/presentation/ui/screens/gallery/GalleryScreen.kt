@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.artflow.studio.presentation.ui.screens.gallery

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.dropUnlessResumed
import coil.compose.AsyncImage
import com.artflow.studio.R
import com.artflow.studio.domain.model.Project
import com.artflow.studio.domain.model.settings.GallerySort
import com.artflow.studio.presentation.ui.IncomingFiles
import com.artflow.studio.presentation.ui.viewmodel.BrushLibraryViewModel
import com.artflow.studio.presentation.ui.viewmodel.MainUiState
import com.artflow.studio.presentation.ui.viewmodel.MainViewModel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The gallery: every saved artwork, with thumbnails, search, sorting and per-project actions.
 */
@Composable
fun GalleryScreen(
    onNavigateToCanvas: (Long) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenHelp: () -> Unit,
    viewModel: MainViewModel = hiltViewModel(),
    brushLibrary: BrushLibraryViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val query by viewModel.query.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var showNewProjectDialog by rememberSaveable { mutableStateOf(false) }
    var searchVisible by rememberSaveable { mutableStateOf(query.isNotBlank()) }
    var openStack by rememberSaveable { mutableStateOf<String?>(null) }
    val searching = query.isNotBlank()
    val layout =
        remember(uiState, openStack, searching) {
            GalleryLayout.of((uiState as? MainUiState.Success)?.projects.orEmpty(), openStack, searching)
        }
    // Never carry a batch into a different stack or search. A live database refresh can also
    // move a card out of this view, so the toolbar and confirmation both use the visible subset.
    var selection by remember(openStack, query) { mutableStateOf<Set<Long>?>(null) }
    val picked = remember(layout, selection) { layout.selected(selection) }
    val dialogs = remember { GalleryDialogs() }
    val drag = rememberGalleryDrag()
    val hint = MaterialTheme.colorScheme.primary
    val gridState = rememberLazyGridState()
    AutoScrollWhileDragging(drag, gridState)
    val onDrop: (Long, GalleryDrop) -> Unit = { id, target -> dropArtwork(viewModel, uiState, id, target) }

    fun closeSearch() {
        viewModel.setQuery("")
        searchVisible = false
    }
    BackHandler(enabled = openStack != null) { openStack = null }
    BackHandler(enabled = searchVisible) { closeSearch() }
    BackHandler(enabled = selection != null) { selection = null }
    LaunchedEffect(picked, selection) {
        if (selection?.size != picked.size) {
            dialogs.batch = null
            if (selection != null) selection = picked.mapTo(HashSet(), Project::id)
        }
    }
    LaunchedEffect(uiState, openStack, searching) {
        val stack = openStack ?: return@LaunchedEffect
        if (searching) return@LaunchedEffect
        val projects = (uiState as? MainUiState.Success)?.projects ?: return@LaunchedEffect
        // Leave a stack once its last artwork has moved out.
        if (projects.none { it.stack == stack }) openStack = null
    }
    val context = LocalContext.current
    val imports =
        remember(context, viewModel, brushLibrary, onNavigateToCanvas) {
            GalleryImports(
                context = context,
                scope = scope,
                viewModel = viewModel,
                say = { snackbarHostState.showSnackbar(it) },
                addBrushes = brushLibrary::importWhenReady,
                openArtwork = onNavigateToCanvas,
            )
        }
    val importChoices =
        rememberImportChoices(imports) {
            scope.launch { snackbarHostState.showSnackbar(context.getString(R.string.gallery_picker_unavailable)) }
        }
    // Files other apps open or share with ArtFlow are imported here, as the pickers' files are.
    LaunchedEffect(imports) {
        // Await each import. Navigation ends this visit immediately; later files remain queued
        // until the artist returns, even before Compose disposes the gallery's coroutine scope.
        IncomingFiles.files.takeWhile { !imports.open(it) }.collect()
    }

    LaunchedEffect(Unit) {
        viewModel.messageFlow.collect { snackbarHostState.showSnackbar(it) }
    }

    val showCreate = selection == null && !searchVisible && uiState is MainUiState.Success
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (selection != null) {
                SelectionTopBar(
                    picked.size,
                    SelectionActions(
                        onStack = { dialogs.batch = GalleryBatch.STACK },
                        onDuplicate = {
                            picked.forEach(viewModel::duplicate)
                            selection = null
                        },
                        onDelete = { dialogs.batch = GalleryBatch.DELETE },
                        onDone = { selection = null },
                        onSelectAll = { selection = layout.projects.mapTo(HashSet(), Project::id) },
                        canSelectAll = layout.projects.isNotEmpty(),
                        onShare = { scope.launch { shareProjects(viewModel, picked, context, snackbarHostState) } },
                        onFavorite = { viewModel.setFavorite(picked, !picked.all(Project::isFavorite)) },
                        allFavourite = picked.isNotEmpty() && picked.all(Project::isFavorite),
                    ),
                )
            } else if (searchVisible) {
                GallerySearchBar(query, viewModel::setQuery, ::closeSearch) { selection = emptySet() }
            } else {
                GalleryTopBar(
                    stack = openStack,
                    storage = viewModel.storageSummary(),
                    sort = settings.gallerySort,
                    choices = importChoices,
                    onBack = { openStack = null },
                    onSearch = { searchVisible = true },
                    onSort = viewModel::setSort,
                    onSelect = { selection = emptySet() },
                    onHelp = dropUnlessResumed { onOpenHelp() },
                    onSettings = dropUnlessResumed { onOpenSettings() },
                )
            }
        },
        floatingActionButton = {
            if (showCreate) {
                val newArtworkLabel = stringResource(R.string.galleryscreen_new_artwork)
                ExtendedFloatingActionButton(
                    onClick = { showNewProjectDialog = true },
                    modifier = Modifier.semantics { contentDescription = newArtworkLabel },
                    icon = { Icon(Icons.Default.Add, contentDescription = null) },
                    text = { Text(newArtworkLabel) },
                )
            }
        },
    ) { padding ->
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .onGloballyPositioned { drag.viewport = it.boundsInRoot() },
        ) {
            when (val state = uiState) {
                is MainUiState.Loading -> {
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                }

                is MainUiState.Error -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()).padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(state.message, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = viewModel::retryGallery) { Text(stringResource(R.string.canvasscreen_retry)) }
                    }
                }

                is MainUiState.Success -> {
                    if (state.projects.isEmpty()) {
                        EmptyGallery(searching, ::closeSearch)
                    } else {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Adaptive(minSize = 168.dp),
                            contentPadding =
                                PaddingValues(
                                    start = 12.dp,
                                    top = 12.dp,
                                    end = 12.dp,
                                    bottom = if (showCreate) 104.dp else 12.dp,
                                ),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(layout.stacks, key = { "stack:${it.first}" }) { (name, members) ->
                                TrackStack(drag, name)
                                val menu =
                                    StackMenu(
                                        onRename = { dialogs.stackAction = StackAction(name, StackCommand.RENAME) },
                                        onMerge = { dialogs.stackAction = StackAction(name, StackCommand.MERGE) },
                                        onDissolve = { viewModel.dissolveStack(name) },
                                        onShare = { scope.launch { shareProjects(viewModel, members, context, snackbarHostState) } },
                                    )
                                StackCard(name, members, menu.takeIf { selection == null }, Modifier.stackDropTarget(drag, name, hint)) {
                                    openStack = name
                                }
                            }
                            items(layout.projects, key = { it.id }) { project ->
                                val chosen = selection
                                TrackCard(drag, project.id)
                                ProjectCard(
                                    project = project,
                                    onClick =
                                        dropUnlessResumed {
                                            if (chosen == null) {
                                                onNavigateToCanvas(project.id)
                                            } else {
                                                selection = if (project.id in chosen) chosen - project.id else chosen + project.id
                                            }
                                        },
                                    selected = chosen?.let { project.id in it },
                                    onFavorite = { viewModel.toggleFavorite(project) },
                                    onRename = { dialogs.rename = project },
                                    onDuplicate = { viewModel.duplicate(project) },
                                    onDelete = { dialogs.delete = project },
                                    onStack = { dialogs.stack = project },
                                    onPreview = { dialogs.preview = layout.projects to layout.projects.indexOf(project) },
                                    onShare = { scope.launch { shareProjects(viewModel, listOf(project), context, snackbarHostState) } },
                                    modifier =
                                        if (chosen == null && !searching) {
                                            Modifier.draggableArtwork(drag, project.id, hint, onDrop)
                                        } else {
                                            Modifier
                                        },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNewProjectDialog) {
        NewArtworkHost(
            viewModel = viewModel,
            settings = settings,
            stack = openStack,
            onDismiss = { showNewProjectDialog = false },
            onOpen = onNavigateToCanvas,
        )
    }

    GalleryDialogHost(dialogs, uiState, picked, viewModel) { selection = null }
}

@Composable
private fun GallerySearchBar(
    query: String,
    onQuery: (String) -> Unit,
    onClose: () -> Unit,
    onSelect: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val label = stringResource(R.string.galleryscreen_search_artworks)
    TopAppBar(
        title = {
            OutlinedTextField(
                value = query,
                onValueChange = onQuery,
                placeholder = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = label },
            )
        },
        navigationIcon = {
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, stringResource(R.string.gallery_close_search)) }
        },
        actions = {
            IconButton(onClick = onSelect) { Icon(Icons.Default.CheckBox, stringResource(R.string.layer_select)) }
        },
    )
    LaunchedEffect(focus) { if (query.isEmpty()) focus.requestFocus() }
}

@Composable
private fun GalleryTopBar(
    stack: String?,
    storage: String,
    sort: GallerySort,
    choices: ImportChoices,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    onSort: (GallerySort) -> Unit,
    onSelect: () -> Unit,
    onHelp: () -> Unit,
    onSettings: () -> Unit,
) {
    BoxWithConstraints {
        val compact = maxWidth < 520.dp * LocalDensity.current.fontScale
        val inlineImport = maxWidth >= if (stack == null) 296.dp else 344.dp
        TopAppBar(
            title = {
                Column {
                    Text(stack ?: "ArtFlow", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(storage, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            },
            navigationIcon = {
                if (stack != null) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, stringResource(R.string.galleryscreen_back_to_gallery))
                    }
                }
            },
            actions = {
                IconButton(onClick = onSearch) { Icon(Icons.Default.Search, stringResource(R.string.galleryscreen_search)) }
                if (!compact) {
                    TextButton(onClick = onSelect) { Text(stringResource(R.string.layer_select)) }
                    IconButton(onClick = onHelp) { Icon(Icons.Default.HelpOutline, stringResource(R.string.galleryscreen_help)) }
                }
                if (inlineImport) ImportMenu(choices)
                IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, stringResource(R.string.settings)) }
                GalleryMenu(sort, onSort, compact, onSelect, onHelp, choices.takeUnless { inlineImport })
            },
        )
    }
}

/** What the gallery's Import menu can bring in, each as a new artwork. */
private class ImportChoices(
    val photo: () -> Unit,
    val psd: () -> Unit,
    val procreate: () -> Unit,
    val artwork: () -> Unit,
    val model: () -> Unit,
)

/** The gallery's Import menu: a photo or a layered Photoshop file, each as a new artwork. */
@Composable
private fun ImportMenu(choices: ImportChoices) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Default.AddPhotoAlternate, contentDescription = stringResource(R.string.galleryscreen_import_as_a_new_artwork))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ImportItems(choices) { open = false }
        }
    }
}

@Composable
private fun ImportItems(
    choices: ImportChoices,
    onClose: () -> Unit,
) {
    listOf(
        R.string.galleryscreen_photo to choices.photo,
        R.string.galleryscreen_photoshop_file_psd to choices.psd,
        R.string.galleryscreen_procreate_document_procreate to choices.procreate,
        R.string.galleryscreen_artflow_artwork_artflow to choices.artwork,
        R.string.galleryscreen_3d_model_obj_gltf_usdz to choices.model,
    ).forEach { (label, launch) ->
        DropdownMenuItem(
            text = { Text(stringResource(label)) },
            onClick = {
                onClose()
                launch()
            },
        )
    }
}

internal enum class GalleryPicker { PHOTO, PSD, PROCREATE, ARTWORK, MODEL }

/** Only the outstanding system picker can deliver an import, once, including after activity recreation. */
internal class GalleryPickerRequest(
    pending: GalleryPicker? = null,
) {
    var pending = pending
        private set

    fun begin(picker: GalleryPicker): Boolean {
        if (pending != null) return false
        pending = picker
        return true
    }

    fun finish(picker: GalleryPicker): Boolean {
        if (pending != picker) return false
        pending = null
        return true
    }
}

private val pickerSaver =
    Saver<GalleryPickerRequest, String>(
        save = { it.pending?.name },
        restore = { GalleryPickerRequest(GalleryPicker.valueOf(it)) },
    )

/** Keep all launchers registered while menus are closed or the toolbar changes mode. */
@Composable
private fun rememberImportChoices(
    imports: GalleryImports,
    onUnavailable: () -> Unit,
): ImportChoices {
    val request = rememberSaveable(saver = pickerSaver) { GalleryPickerRequest() }
    val content = remember { ActivityResultContracts.GetContent() }
    val document = remember { ActivityResultContracts.OpenDocument() }
    val psd = arrayOf("image/vnd.adobe.photoshop", "application/octet-stream")
    val archive = arrayOf("application/octet-stream", "application/zip")
    return ImportChoices(
        photo = rememberImportPicker(request, GalleryPicker.PHOTO, content, "image/*", imports::photo, onUnavailable),
        psd = rememberImportPicker(request, GalleryPicker.PSD, document, psd, imports::psd, onUnavailable),
        procreate = rememberImportPicker(request, GalleryPicker.PROCREATE, document, archive + "*/*", imports::procreate, onUnavailable),
        artwork = rememberImportPicker(request, GalleryPicker.ARTWORK, document, archive, imports::artwork, onUnavailable),
        model = rememberImportPicker(request, GalleryPicker.MODEL, document, arrayOf("*/*"), imports::model, onUnavailable),
    )
}

@Composable
private fun <I> rememberImportPicker(
    request: GalleryPickerRequest,
    picker: GalleryPicker,
    contract: ActivityResultContract<I, Uri?>,
    input: I,
    import: (Uri) -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit {
    val launcher =
        rememberLauncherForActivityResult(contract) { uri ->
            if (request.finish(picker) && uri != null) import(uri)
        }
    return {
        if (request.begin(picker)) {
            try {
                launcher.launch(input)
            } catch (_: ActivityNotFoundException) {
                if (request.finish(picker)) onUnavailable()
            } catch (_: SecurityException) {
                if (request.finish(picker)) onUnavailable()
            }
        }
    }
}

@Composable
private fun GalleryMenu(
    current: GallerySort,
    onSort: (GallerySort) -> Unit,
    compact: Boolean,
    onSelect: () -> Unit,
    onHelp: () -> Unit,
    imports: ImportChoices?,
) {
    var open by remember { mutableStateOf(false) }

    fun choose(action: () -> Unit) {
        open = false
        action()
    }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                if (compact) Icons.Default.MoreVert else Icons.Default.Sort,
                stringResource(if (compact) R.string.gallery_more_actions else R.string.galleryscreen_sort),
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (compact) {
                DropdownMenuItem(text = { Text(stringResource(R.string.layer_select)) }, onClick = { choose(onSelect) })
                DropdownMenuItem(text = { Text(stringResource(R.string.galleryscreen_help)) }, onClick = { choose(onHelp) })
                if (imports != null) {
                    HorizontalDivider()
                    Text(stringResource(R.string.galleryscreen_import_as_a_new_artwork), Modifier.padding(12.dp))
                    ImportItems(imports) { open = false }
                }
                HorizontalDivider()
                Text(stringResource(R.string.galleryscreen_sort), Modifier.padding(12.dp))
            }
            GallerySort.entries.forEach { sort ->
                DropdownMenuItem(
                    text = { Text(sort.displayName) },
                    onClick = { choose { onSort(sort) } },
                    modifier = Modifier.semantics { selected = current == sort },
                    leadingIcon = { if (current == sort) Icon(Icons.Default.Check, contentDescription = null) },
                )
            }
        }
    }
}

/**
 * Drag in the gallery: onto a stack moves the artwork in; onto another artwork makes a new stack of both; beside an artwork puts it
 * there, which keeps the gallery in that order.
 */
private fun dropArtwork(
    viewModel: MainViewModel,
    state: MainUiState,
    projectId: Long,
    target: GalleryDrop,
) {
    when (target) {
        is GalleryDrop.OnStack -> {
            viewModel.moveToStack(projectId, target.name)
        }

        is GalleryDrop.Beside -> viewModel.reorder(projectId, target.projectId, target.after)

        is GalleryDrop.OnProject -> {
            val other = (state as? MainUiState.Success)?.projects?.firstOrNull { it.id == target.projectId } ?: return
            val name = other.stack ?: newStackName(existingStacks(state))
            viewModel.moveToStack(listOf(other.id, projectId), name)
        }
    }
}

@Composable
private fun EmptyGallery(
    searching: Boolean,
    onClearSearch: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = if (searching) 0.dp else 88.dp)
                .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = if (searching) Icons.Default.SearchOff else Icons.Default.Palette,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(if (searching) R.string.gallery_no_matches else R.string.gallery_empty),
            style = MaterialTheme.typography.headlineSmall,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(if (searching) R.string.gallery_search_hint else R.string.gallery_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (searching) {
            TextButton(onClick = onClearSearch) { Text(stringResource(R.string.gallery_clear_search)) }
        }
    }
}

@Composable
private fun ProjectCard(
    project: Project,
    onClick: () -> Unit,
    onFavorite: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    onStack: () -> Unit,
    onPreview: () -> Unit,
    onShare: () -> Unit,
    selected: Boolean? = null,
    modifier: Modifier = Modifier,
) {
    var menuVisible by remember { mutableStateOf(false) }
    val interaction =
        if (selected == null) Modifier.clickable(onClick = onClick) else Modifier.toggleable(selected, role = Role.Checkbox) { onClick() }
    Card(
        modifier = modifier.fillMaxWidth().then(interaction),
        shape = RoundedCornerShape(16.dp),
        border =
            androidx.compose.foundation.BorderStroke(
                width = if (selected == true) 1.5.dp else 0.75.dp,
                color =
                    if (selected == true) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    },
            ),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
    ) {
        Column {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(1.35f)
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                contentAlignment = Alignment.Center,
            ) {
                val thumbnail = project.thumbnailPath
                if (thumbnail != null) {
                    AsyncImage(
                        model = File(thumbnail),
                        contentDescription = null,
                        error = rememberVectorPainter(Icons.Default.BrokenImage),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Default.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "${project.width}×${project.height}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (project.isFavorite) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                        modifier =
                            Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp),
                    ) {
                        Icon(
                            Icons.Default.Star,
                            contentDescription = stringResource(R.string.galleryscreen_favourite),
                            tint = Color(0xFFF2C037),
                            modifier = Modifier.padding(4.dp).size(16.dp),
                        )
                    }
                }
                selected?.let { SelectionMark(it, Modifier.align(Alignment.TopEnd)) }
            }

            Row(
                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = project.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${project.layerCount} layers · ${formatDate(project.modifiedAt)}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                if (selected == null) {
                    Box {
                        IconButton(
                            onClick = { menuVisible = true },
                            modifier = Modifier.semantics { stateDescription = project.name },
                        ) {
                            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.galleryscreen_project_actions))
                        }
                        DropdownMenu(expanded = menuVisible, onDismissRequest = { menuVisible = false }) {
                            DropdownMenuItem(
                                text = { Text(if (project.isFavorite) "Remove favourite" else "Add favourite") },
                                onClick = {
                                    onFavorite()
                                    menuVisible = false
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.layer_rename)) },
                                onClick = {
                                    onRename()
                                    menuVisible = false
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.duplicate)) },
                                onClick = {
                                    onDuplicate()
                                    menuVisible = false
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.galleryscreen_preview)) },
                                onClick = {
                                    onPreview()
                                    menuVisible = false
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.export_share)) },
                                onClick = {
                                    onShare()
                                    menuVisible = false
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(if (project.stack == null) "Move to stack…" else "Stack…") },
                                onClick = {
                                    onStack()
                                    menuVisible = false
                                },
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    onDelete()
                                    menuVisible = false
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatDate(timestamp: Long): String {
    val formatter = SimpleDateFormat("d MMM yyyy", Locale.getDefault())
    return formatter.format(Date(timestamp))
}

/** Small square used for the "storage" line; kept here for future use by the project details sheet. */
@Composable
internal fun ThumbnailPlaceholder(modifier: Modifier = Modifier) {
    Box(
        modifier =
            modifier
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
    )
}
