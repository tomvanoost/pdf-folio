package app.pdffolio

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

/** The library tab that lists the audiobooks made from PDFs (not a folder on disk). */
internal const val AUDIOBOOKS_TAB = "#audiobooks"

@Composable
private fun AudiobooksTab(count: Int, selected: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh, label = "tab")
    val fg = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(bg).clickable(onClick = onClick)
            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Headphones, null, Modifier.size(18.dp), tint = fg)
        Spacer(Modifier.width(6.dp))
        Text("Audiobooks", style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1)
        Spacer(Modifier.width(6.dp))
        Box(Modifier.clip(CircleShape).background(fg.copy(alpha = 0.16f)).padding(horizontal = 7.dp, vertical = 1.dp)) {
            Text("$count", style = MaterialTheme.typography.labelSmall, color = fg)
        }
    }
}

private sealed interface HomeDialog {
    data object NewPdf : HomeDialog
    data object NewFolder : HomeDialog
    data class Rename(val file: File) : HomeDialog
    data class Move(val file: File) : HomeDialog
    data class Delete(val file: File) : HomeDialog
}

private data class Library(val folders: List<Pair<File, Int>>, val pdfs: List<File>, val loading: Boolean = false)

/**
 * Home: a library card with tabs. "Unsorted" shows the PDFs directly in the chosen folder;
 * every folder inside it gets its own tab.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    prefs: Prefs,
    onOpen: (File) -> Unit,
    onEdit: (File) -> Unit,
    onSettings: () -> Unit,
    onCreateAi: (File) -> Unit = onEdit,
    onPlayAudiobook: (File) -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val root = prefs.rootFolder
    var tabPath by rememberSaveable(root.absolutePath) { mutableStateOf(root.absolutePath) }
    var refresh by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<HomeDialog?>(null) }
    var sortMenu by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf<String?>(null) }
    var pendingName by remember { mutableStateOf("") }

    val lib by produceState(Library(emptyList(), emptyList(), loading = true), tabPath, refresh, prefs.sortMode, root) {
        value = withContext(Dispatchers.IO) {
            val top = FileOps.list(root, prefs.sortMode).folders.map { it to FileOps.countPdfs(it) }
            val dir = File(tabPath).takeIf { it.isDirectory } ?: root
            Library(top, FileOps.list(dir, prefs.sortMode).pdfs)
        }
    }
    // Look inside PDFs without a part number in their name ("Part Two" on the first pages, the PDF's title).
    var partsVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(lib.pdfs) {
        val todo = lib.pdfs.filter { BookParts.needsScan(it) }
        if (todo.isEmpty()) return@LaunchedEffect
        var found = false
        for (f in todo) { if (withContext(Dispatchers.IO) { BookParts.scan(f) }) { found = true; partsVersion++ } }
        if (found && prefs.sortMode in setOf(SortMode.PART_FIRST, SortMode.PART_LATEST)) refresh++
    }
    val seriesGroups = remember(lib.pdfs, partsVersion) { BookParts.groups(lib.pdfs) }
    // If the selected folder disappeared (renamed/deleted), go back to Unsorted.
    LaunchedEffect(lib) {
        if (!lib.loading && tabPath != root.absolutePath && tabPath != AUDIOBOOKS_TAB && lib.folders.none { it.first.absolutePath == tabPath }) {
            tabPath = root.absolutePath
        }
    }
    val current = File(tabPath)
    val onAudiobooks = tabPath == AUDIOBOOKS_TAB
    val audiobookCount by produceState(0, Audiobooks.progress.size, refresh) {
        value = withContext(Dispatchers.IO) {
            File(ctx.filesDir, "audiobooks").listFiles { f -> f.isDirectory && f.listFiles { m -> m.name.endsWith(".mp3") }?.isNotEmpty() == true }?.size ?: 0
        }
    }
    val unsortedCount = remember(lib, tabPath) { if (tabPath == root.absolutePath) lib.pdfs.size else FileOps.countPdfs(root) }

    // --- drag a PDF onto a folder tab ---
    var dragFile by remember { mutableStateOf<File?>(null) }
    var dragPos by remember { mutableStateOf(Offset.Zero) }
    val dropTargets = remember { mutableStateMapOf<String, Rect>() }
    // Read the drag state when called (not when composed), so the drop always sees where the finger is now.
    fun currentHover(): String? {
        val f = dragFile ?: return null
        return dropTargets.entries.firstOrNull { it.value.contains(dragPos) }?.key?.removePrefix("panel:")
            ?.takeIf { it != f.parentFile?.absolutePath }
    }
    val hoverTarget = currentHover()

    fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    fun runIo(success: String? = null, block: () -> Unit) {
        scope.launch {
            val err = withContext(Dispatchers.IO) { runCatching(block).exceptionOrNull() }
            if (err != null) toast(err.message ?: "Something went wrong") else success?.let { toast(it) }
            refresh++
        }
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val dir = File(tabPath)
        working = "Making PDF from ${uris.size} photo${if (uris.size == 1) "" else "s"}…"
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val out = FileOps.uniqueFile(dir, pendingName.ifBlank { "Photos" })
                    PhotoPdf.create(uris.map { decodeImage(ctx, it) }, out); out
                }
            }
            working = null; refresh++
            res.onSuccess { onOpen(it) }.onFailure { toast(it.message ?: "Could not make the PDF") }
        }
    }
    val officePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val dir = File(tabPath)
        working = "Converting to PDF…"
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val (tmp, name) = copyUriToCache(ctx, uri)
                    val base = pendingName.takeIf { it.isNotBlank() && it != "New document" } ?: name.substringBeforeLast('.')
                    val out = FileOps.uniqueFile(dir, base)
                    Nutrient.convert(tmp, name, out); tmp.delete(); out
                }
            }
            working = null; refresh++
            res.onSuccess { onOpen(it) }.onFailure { toast(it.message ?: "Could not convert the file") }
        }
    }

    fun label(dir: File) = if (dir.absolutePath == root.absolutePath) "Unsorted" else dir.name
    fun drop() {
        val f = dragFile; val target = currentHover()
        dragFile = null
        if (f != null && target != null) runIo("Moved to ${label(File(target))}") { FileOps.move(f, File(target)).also { prefs.moveProgress(f, it); AiStore.move(ctx, f, it) } }
    }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                LargeTopAppBar(
                    title = {
                        Column {
                            Text("Library", style = MaterialTheme.typography.headlineLarge)
                            Text(
                                root.absolutePath.replace("/storage/emulated/0", "Internal storage"),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    actions = {
                        Box {
                            IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Sort") }
                            DropdownMenu(sortMenu, { sortMenu = false }) {
                                SortMode.entries.forEach { m ->
                                    DropdownMenuItem(
                                        text = { Text(if (m.name.startsWith("PART")) m.label else "Sort by ${m.label.lowercase()}") },
                                        leadingIcon = { RadioButton(m == prefs.sortMode, null) },
                                        onClick = { prefs.sortMode = m; sortMenu = false },
                                    )
                                }
                            }
                        }
                        IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings") }
                    },
                    colors = TopAppBarDefaults.largeTopAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                )
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                // Continue reading: always on top (every tab), the book you read last first; the PDFs window sits below it
                val recent = remember(prefs.progressVersion) { prefs.recent().filter { prefs.progress(it)?.let { p -> p.first + 1 < p.second } ?: true } }
                if (recent.isNotEmpty()) ContinueReading(recent, prefs, onOpen, Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp).padding(bottom = 12.dp),
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 2.dp,
                    tonalElevation = 1.dp,
                ) {
                    Column {
                        // Header: title + actions
                        Row(
                            Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("PDFs", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (onAudiobooks) "$audiobookCount audiobook${if (audiobookCount == 1) "" else "s"}" else "${lib.pdfs.size} in ${label(current)}",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            FilledTonalButton(onClick = { dialog = HomeDialog.NewPdf }, contentPadding = PaddingValues(horizontal = 16.dp)) {
                                Icon(Icons.AutoMirrored.Filled.NoteAdd, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp)); Text("New PDF")
                            }
                        }
                        // Folder tabs
                        FolderTabs(
                            root = root, folders = lib.folders, unsortedCount = unsortedCount, selected = tabPath,
                            hover = hoverTarget, dragging = dragFile != null, dropTargets = dropTargets,
                            onSelect = { tabPath = it.absolutePath },
                            audiobookCount = audiobookCount, onAudiobooks = { tabPath = AUDIOBOOKS_TAB },
                            onNewFolder = { dialog = HomeDialog.NewFolder },
                            onRename = { dialog = HomeDialog.Rename(it) },
                            onDelete = { dialog = HomeDialog.Delete(it) },
                        )
                        HorizontalDivider(Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        when {
                            onAudiobooks -> AudiobookShelf(prefs, onPlayAudiobook)
                            !root.exists() -> EmptyState(Icons.Default.FolderOff, "Folder not found",
                                "${root.absolutePath}\nPick another folder in Settings.")
                            !lib.loading && lib.pdfs.isEmpty() -> EmptyState(
                                Icons.Default.Description,
                                if (tabPath == root.absolutePath) "No unsorted PDFs" else "${current.name} is empty",
                                "Tap New PDF, or press and hold a PDF in another tab and drag it onto this tab.",
                            )
                            else -> LazyVerticalGrid(
                                columns = GridCells.Adaptive(150.dp),
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(lib.pdfs, key = { it.absolutePath }) { f ->
                                    PdfCard(
                                        file = f, dragging = dragFile == f,
                                        progress = remember(f, prefs.progressVersion) { prefs.progress(f) },
                                        prefsForCard = prefs,
                                        part = remember(f, seriesGroups) { if (BookParts.inSeries(f, lib.pdfs, seriesGroups)) BookParts.quick(f).part else null },
                                        onClick = { onOpen(f) }, onEdit = { onEdit(f) },
                                        onRename = { dialog = HomeDialog.Rename(f) }, onMove = { dialog = HomeDialog.Move(f) },
                                        onShare = { share(ctx, f) }, onDelete = { dialog = HomeDialog.Delete(f) },
                                        onDragStart = { pos ->
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            dragFile = f; dragPos = pos
                                        },
                                        onDrag = { dragPos += it }, onDragEnd = { drop() }, onDragCancel = { dragFile = null },
                                    )
                                }
                                if (lib.folders.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                                    Text(
                                        "Tip: press and hold a PDF, then drag it onto a folder tab to move it.",
                                        Modifier.padding(8.dp), textAlign = TextAlign.Center,
                                        color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // While dragging: a big drop panel with every folder, easier to hit than the small tabs
        androidx.compose.animation.AnimatedVisibility(
            visible = dragFile != null,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = androidx.compose.animation.slideInVertically { it } + androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.slideOutVertically { it } + androidx.compose.animation.fadeOut(),
        ) {
            DropPanel(
                root = root, folders = lib.folders.map { it.first },
                from = dragFile?.parentFile?.absolutePath, hover = hoverTarget, dropTargets = dropTargets,
            )
        }

        // Floating copy of the PDF being dragged
        dragFile?.let { f ->
            val half = with(LocalDensity.current) { 24.dp.toPx() }
            Surface(
                modifier = Modifier
                    .offset { IntOffset((dragPos.x - half).roundToInt(), (dragPos.y - half * 2.5f).roundToInt()) }
                    .widthIn(max = 260.dp)
                    .shadow(16.dp, RoundedCornerShape(16.dp)),
                shape = RoundedCornerShape(16.dp),
                color = if (hoverTarget != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.inverseSurface,
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (hoverTarget != null) Icons.AutoMirrored.Filled.DriveFileMove else Icons.Default.PictureAsPdf, null,
                        tint = if (hoverTarget != null) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.inverseOnSurface)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (hoverTarget != null) "Move to ${label(File(hoverTarget))}" else f.nameWithoutExtension,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (hoverTarget != null) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.inverseOnSurface,
                    )
                }
            }
        }
    }

    working?.let { msg ->
        AlertDialog(onDismissRequest = {}, confirmButton = {}, text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(28.dp)); Spacer(Modifier.width(16.dp)); Text(msg)
            }
        })
    }

    when (val d = dialog) {
        null -> {}
        HomeDialog.NewPdf -> NewPdfDialog(onDismiss = { dialog = null }) { name, size, mode ->
            dialog = null
            pendingName = name
            val ai = mode == NewMode.AI
            if (mode == NewMode.PHOTOS) { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)); return@NewPdfDialog }
            if (mode == NewMode.OFFICE) {
                officePicker.launch(arrayOf(
                    "application/msword", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "application/vnd.ms-excel", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/vnd.ms-powerpoint", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    "application/vnd.oasis.opendocument.text", "application/rtf", "text/plain", "text/html", "image/*",
                ))
                return@NewPdfDialog
            }
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { FileOps.createBlankPdf(current, name, size) } }
                res.onSuccess { if (ai) onCreateAi(it) else onEdit(it) }.onFailure { toast(it.message ?: "Could not create PDF") }
            }
        }
        HomeDialog.NewFolder -> NameDialog("New folder", "Folder name", confirm = "Create", onDismiss = { dialog = null }) { name ->
            dialog = null
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { FileOps.createFolder(root, name) } }
                res.onSuccess { tabPath = it.absolutePath }.onFailure { toast(it.message ?: "Could not create folder") }
                refresh++
            }
        }
        is HomeDialog.Rename -> NameDialog(
            "Rename", "Name", initial = if (d.file.isFile) d.file.nameWithoutExtension else d.file.name,
            confirm = "Rename", onDismiss = { dialog = null },
        ) { name ->
            dialog = null
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { FileOps.rename(d.file, name).also { prefs.moveProgress(d.file, it); AiStore.move(ctx, d.file, it) } } }
                res.onSuccess { if (d.file.absolutePath == tabPath) tabPath = it.absolutePath }
                    .onFailure { toast(it.message ?: "Could not rename") }
                refresh++
            }
        }
        is HomeDialog.Move -> MoveDialog(root, d.file, onDismiss = { dialog = null }) { dest ->
            dialog = null
            runIo("Moved to ${label(dest)}") { FileOps.move(d.file, dest).also { prefs.moveProgress(d.file, it); AiStore.move(ctx, d.file, it) } }
        }
        is HomeDialog.Delete -> ConfirmDialog(
            title = "Delete ${d.file.name}?",
            text = if (d.file.isDirectory) "This folder and all PDFs in it will be deleted." else "This PDF will be deleted from your device.",
            confirm = "Delete", onDismiss = { dialog = null },
        ) {
            dialog = null
            runIo("Deleted") { FileOps.delete(d.file); prefs.forgetProgress(d.file) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DropPanel(root: File, folders: List<File>, from: String?, hover: String?, dropTargets: MutableMap<String, Rect>) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 16.dp,
    ) {
        Column(Modifier.navigationBarsPadding().padding(16.dp)) {
            Text("Drop on a folder to move", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                (listOf(root) + folders).forEach { dir ->
                    val key = "panel:" + dir.absolutePath
                    val isFrom = dir.absolutePath == from
                    val on = hover == dir.absolutePath
                    DisposableEffect(key) { onDispose { dropTargets.remove(key) } }
                    val bg by animateColorAsState(
                        when { on -> MaterialTheme.colorScheme.primary; isFrom -> MaterialTheme.colorScheme.surfaceContainer
                            else -> MaterialTheme.colorScheme.surface }, label = "drop",
                    )
                    val fg = if (on) MaterialTheme.colorScheme.onPrimary
                        else if (isFrom) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface
                    Row(
                        Modifier
                            .onGloballyPositioned { if (!isFrom) dropTargets[key] = it.boundsInRoot() }
                            .widthIn(min = 120.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(bg)
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
                            .padding(horizontal = 16.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (dir.absolutePath == root.absolutePath) Icons.Default.Inbox else Icons.Default.Folder, null, tint = fg)
                        Spacer(Modifier.width(8.dp))
                        Text(if (dir.absolutePath == root.absolutePath) "Unsorted" else dir.name, color = fg,
                            style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderTabs(
    root: File, folders: List<Pair<File, Int>>, unsortedCount: Int, selected: String, hover: String?,
    dragging: Boolean, dropTargets: MutableMap<String, Rect>,
    onSelect: (File) -> Unit, onNewFolder: () -> Unit, onRename: (File) -> Unit, onDelete: (File) -> Unit,
    audiobookCount: Int = 0, onAudiobooks: () -> Unit = {},
) {
    val listState = rememberLazyListState()
    LazyRow(
        state = listState,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item(key = root.absolutePath) {
            FolderTab(root, "Unsorted", Icons.Default.Inbox, unsortedCount, selected == root.absolutePath,
                hover == root.absolutePath, dragging, dropTargets, { onSelect(root) }, null, null)
        }
        item(key = AUDIOBOOKS_TAB) { AudiobooksTab(audiobookCount, selected == AUDIOBOOKS_TAB, onAudiobooks) }
        items(folders, key = { it.first.absolutePath }) { (f, n) ->
            FolderTab(f, f.name, Icons.Default.Folder, n, selected == f.absolutePath, hover == f.absolutePath,
                dragging, dropTargets, { onSelect(f) }, { onRename(f) }, { onDelete(f) })
        }
        item(key = "+new") {
            Surface(
                onClick = onNewFolder, shape = RoundedCornerShape(50),
                color = Color.Transparent,
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CreateNewFolder, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp))
                    Text("New folder", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderTab(
    dir: File, label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, count: Int,
    selected: Boolean, hovered: Boolean, dragging: Boolean, dropTargets: MutableMap<String, Rect>,
    onClick: () -> Unit, onRename: (() -> Unit)?, onDelete: (() -> Unit)?,
) {
    val key = dir.absolutePath
    DisposableEffect(key) { onDispose { dropTargets.remove(key) } }
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val bg by animateColorAsState(
        when {
            hovered -> MaterialTheme.colorScheme.tertiaryContainer
            selected -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        }, label = "tab",
    )
    val fg = when {
        hovered -> MaterialTheme.colorScheme.onTertiaryContainer
        selected -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurface
    }
    val grow by animateFloatAsState(if (hovered) 1.12f else 1f, label = "grow")
    Box {
        Row(
            Modifier
                .scale(grow)
                .onGloballyPositioned { dropTargets[key] = it.boundsInRoot() }
                .clip(RoundedCornerShape(50))
                .background(bg)
                .then(if (dragging && !selected) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f), RoundedCornerShape(50)) else Modifier)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = if (onRename != null) ({ haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true }) else null,
                )
                .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(18.dp), tint = fg)
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1)
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier.clip(CircleShape).background(fg.copy(alpha = 0.16f)).padding(horizontal = 7.dp, vertical = 1.dp),
            ) { Text("$count", style = MaterialTheme.typography.labelSmall, color = fg) }
        }
        if (onRename != null && onDelete != null) DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Rename folder") }, { menu = false; onRename() }, leadingIcon = { Icon(Icons.Default.DriveFileRenameOutline, null) })
            DropdownMenuItem({ Text("Delete folder") }, { menu = false; onDelete() }, leadingIcon = { Icon(Icons.Default.Delete, null) })
        }
    }
}

internal fun share(ctx: Context, f: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "app.pdffolio.files", f)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(i, "Share ${f.name}"))
    }.onFailure { Toast.makeText(ctx, "Can't share this file", Toast.LENGTH_SHORT).show() }
}

@Composable
private fun EmptyState(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(88.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer) }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun PdfCard(
    file: File, dragging: Boolean, progress: Pair<Int, Int>?, part: Int? = null, prefsForCard: Prefs? = null,
    onClick: () -> Unit, onEdit: () -> Unit, onRename: () -> Unit, onMove: () -> Unit,
    onShare: () -> Unit, onDelete: () -> Unit,
    onDragStart: (Offset) -> Unit, onDrag: (Offset) -> Unit, onDragEnd: () -> Unit, onDragCancel: () -> Unit,
) {
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var menu by remember { mutableStateOf(false) }
    var voiceDialog by remember { mutableStateOf(false) }
    var audiobookDialog by remember { mutableStateOf(false) }
    if (audiobookDialog && prefsForCard != null) AudiobookDialog(file, prefsForCard, onDismiss = { audiobookDialog = false })
    if (voiceDialog) VoiceDownloadDialog(file, prefsForCard ?: return, onDismiss = { voiceDialog = false })
    // always call the latest callbacks from the long-running drag gesture
    val startCb by rememberUpdatedState(onDragStart)
    val dragCb by rememberUpdatedState(onDrag)
    val endCb by rememberUpdatedState(onDragEnd)
    val cancelCb by rememberUpdatedState(onDragCancel)
    val thumb by produceState(Thumbs.cached(file), Thumbs.key(file)) { value = Thumbs.load(file, 360) }
    val info = remember(Thumbs.key(file)) {
        FileOps.humanSize(file.length()) + " · " + DateFormat.getDateInstance(DateFormat.SHORT).format(Date(file.lastModified()))
    }
    val alpha by animateFloatAsState(if (dragging) 0.35f else 1f, label = "drag")
    Column(
        Modifier
            .fillMaxWidth()
            .graphicsLayerAlpha(alpha)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .onGloballyPositioned { coords = it }
            .pointerInput(file) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { o -> coords?.let { startCb(it.localToRoot(o)) } },
                    onDrag = { change, amount -> change.consume(); dragCb(amount) },
                    onDragEnd = { endCb() },
                    onDragCancel = { cancelCb() },
                )
            }
            .combinedClickableCompat(onClick)
            .padding(10.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(0.78f)
                .shadow(3.dp, RoundedCornerShape(12.dp))
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            val b = thumb
            if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
            else Icon(Icons.Default.PictureAsPdf, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.tertiary)
            // PDF badge
            Box(
                Modifier.align(Alignment.BottomStart).padding(8.dp).clip(RoundedCornerShape(6.dp))
                    .background(Brush.horizontalGradient(listOf(MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.85f))))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) { Text("PDF", style = MaterialTheme.typography.labelSmall, color = Color.White, fontWeight = FontWeight.Bold) }
            // book part ("Part 2") when the PDF is part of a series
            if (part != null) Box(
                Modifier.align(Alignment.TopStart).padding(8.dp).clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.primary)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) { Text("Part $part", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold) }
            // voice: downloading (with %) or ready
            val vp = VoiceDownloads.progress[file.absolutePath]
            val hasVoice = prefsForCard?.let { p -> p.bookVoiceVersion; p.bookVoice(file) } != null
            if (vp != null || hasVoice) Row(
                Modifier.align(Alignment.BottomEnd).padding(8.dp).clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.primary).padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Headphones, "Voice", Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onPrimary)
                if (vp != null) Text(" ${(vp * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold)
            }
            // reading progress bar along the bottom of the preview
            if (progress != null && progress.second > 1) {
                LinearProgressIndicator(
                    progress = { (progress.first + 1f) / progress.second },
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(4.dp),
                    color = MaterialTheme.colorScheme.primary, trackColor = Color(0x22000000),
                    drawStopIndicator = {}, gapSize = 0.dp,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).padding(start = 2.dp)) {
                Text(file.nameWithoutExtension, style = MaterialTheme.typography.titleSmall, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                if (progress != null && progress.second > 1) {
                    val done = progress.first + 1 >= progress.second
                    Text(
                        if (done) "Finished" else "Page ${progress.first + 1} of ${progress.second}",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(info, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            Box {
                IconButton(onClick = { menu = true }, Modifier.size(32.dp)) { Icon(Icons.Default.MoreVert, "More", Modifier.size(20.dp)) }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("Open") }, { menu = false; onClick() }, leadingIcon = { Icon(Icons.Default.AutoStories, null) })
                    DropdownMenuItem({ Text("Edit") }, { menu = false; onEdit() }, leadingIcon = { Icon(Icons.Default.Edit, null) })
                    DropdownMenuItem({ Text("Rename") }, { menu = false; onRename() }, leadingIcon = { Icon(Icons.Default.DriveFileRenameOutline, null) })
                    DropdownMenuItem({ Text("Move to…") }, { menu = false; onMove() }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.DriveFileMove, null) })
                    DropdownMenuItem({ Text(if (VoiceDownloads.running(file)) "Voice download…" else "Download voice") }, { menu = false; voiceDialog = true },
                        leadingIcon = { Icon(Icons.Default.Headphones, null) })
                    DropdownMenuItem({ Text(if (Audiobooks.running(file)) "Audiobook…" else "Make audiobook (MP3)") }, { menu = false; audiobookDialog = true },
                        leadingIcon = { Icon(Icons.Default.LibraryMusic, null) })
                    DropdownMenuItem({ Text("Share") }, { menu = false; onShare() }, leadingIcon = { Icon(Icons.Default.Share, null) })
                    DropdownMenuItem({ Text("Delete") }, { menu = false; onDelete() }, leadingIcon = { Icon(Icons.Default.Delete, null) })
                }
            }
        }
    }
}

private fun Modifier.graphicsLayerAlpha(a: Float) = this.then(Modifier.graphicsLayer { alpha = a })
private fun Modifier.combinedClickableCompat(onClick: () -> Unit) = this.then(Modifier.clickable(onClick = onClick))


/** A row of the books you are reading, with how far you got: tap to carry on. */
@Composable
private fun ContinueReading(files: List<File>, prefs: Prefs, onOpen: (File) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.AutoStories, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text("Continue reading", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("  · last read first", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(horizontal = 4.dp)) {
            items(files.size) { i ->
                val f = files[i]
                val p = prefs.progress(f)?.takeIf { it.second > 0 }
                val thumb by produceState(Thumbs.cached(f), Thumbs.key(f)) { value = Thumbs.load(f, 240) }
                Row(
                    Modifier.width(260.dp).clip(RoundedCornerShape(18.dp))
                        .background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.secondaryContainer)))
                        .clickable { onOpen(f) }.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(54.dp).aspectRatio(0.72f).shadow(3.dp, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp)).background(Color.White)) {
                        thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter) }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(f.nameWithoutExtension, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onPrimaryContainer)
                        if (p != null) {
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(progress = { (p.first + 1f) / p.second }, Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)),
                                color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f), drawStopIndicator = {}, gapSize = 0.dp)
                            Text("Page ${p.first + 1} of ${p.second} · ${((p.first + 1) * 100 / p.second)}%", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f), modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                    Icon(Icons.Default.PlayArrow, "Continue", tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}
