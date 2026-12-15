package app.pdffolio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import com.tom_roush.pdfbox.pdmodel.PDPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class Tool(val label: String, val icon: ImageVector) {
    SELECT("Move", Icons.Default.PanTool),
    EDIT_TEXT("Edit text", Icons.Default.EditNote),
    TEXT("Add text", Icons.Default.TextFields),
    IMAGE("Image", Icons.Default.Image),
    PEN("Draw", Icons.Default.Draw),
    HIGHLIGHT("Highlight", Icons.Default.BorderColor),
    UNDERLINE("Underline", Icons.Default.FormatUnderlined),
    STRIKE("Strike out", Icons.Default.StrikethroughS),
    SHAPE("Shapes", Icons.Default.Category),
    SIGN("Signature", Icons.Default.Gesture),
    WHITEOUT("Erase", Icons.Default.FormatColorReset),
}

private val Palette = listOf(
    0xFF000000.toInt(), 0xFFD32F2F.toInt(), 0xFF1565C0.toInt(), 0xFF2E7D32.toInt(),
    0xFFF9A825.toInt(), 0xFF6A1B9A.toInt(), 0xFFFFFFFF.toInt(),
)
private const val HIGHLIGHT_YELLOW = 0xFFFFEB3B.toInt()

/** Text plus its look, edited together in the text dialog. */
private data class TextDraft(
    val text: String, val size: Float, val font: PdfFont, val bold: Boolean, val color: Int,
    /** Set while the text keeps the PDF's own font. */
    val originalRef: String? = null, val originalName: String? = null,
)
private fun TextItem.draft() = TextDraft(text, size, font, bold, color, pdfFontRef, pdfFontName)
private fun TextItem.with(d: TextDraft) = copy(text = d.text, size = d.size, font = d.font, bold = d.bold, color = d.color,
    pdfFontRef = d.originalRef, pdfFontName = d.originalName)
private data class TextPrompt(val title: String, val initial: TextDraft, val onDone: (TextDraft) -> Unit)

/** All mutable editor state, so gesture handlers can always read the latest values. */
private class EditorState(val work: File) {
    var doc by mutableStateOf<PdfDoc?>(null)
    var version by mutableIntStateOf(0)
    var page by mutableIntStateOf(0)
    val items = mutableStateListOf<EditItem>()
    var selectedId by mutableStateOf<Long?>(null)
    var tool by mutableStateOf(Tool.SELECT)
    /** The page with the old words of changed lines taken out (shown instead of [doc] while there are changes). */
    var preview by mutableStateOf<PdfDoc?>(null)
    var previewVersion by mutableIntStateOf(0)
    /** Covers of changed text that can't be removed from the PDF: those get a white patch. */
    var patches by mutableStateOf<Set<Rect>>(emptySet())
    /** Where the current highlight/underline drag started (PDF points). */
    var dragStart: Offset = Offset.Zero
    var shapeEnd by mutableStateOf<Offset?>(null)
    var shapeKind by mutableStateOf(ShapeKind.RECT)
    var shapeFill by mutableStateOf(false)
    private val redo = ArrayDeque<List<EditItem>>()
    var canRedo by mutableStateOf(false)
    var color by mutableIntStateOf(0xFF000000.toInt())
    var textSize by mutableFloatStateOf(14f)
    var penWidth by mutableFloatStateOf(2.5f)
    var textFont by mutableStateOf(PdfFont.SANS)
    var textBold by mutableStateOf(false)
    // snap guide lines shown while moving (PDF points)
    var guidesX by mutableStateOf<List<Float>>(emptyList())
    var guidesY by mutableStateOf<List<Float>>(emptyList())
    var lines by mutableStateOf<Map<Int, List<TextLine>>>(emptyMap())
    var linesLoading by mutableStateOf(true)
    private val undo = ArrayDeque<List<EditItem>>()
    var canUndo by mutableStateOf(false)
    var dirty by mutableStateOf(false)
    var busy by mutableStateOf<String?>(null)

    // in-progress gestures (PDF points)
    var inkPoints by mutableStateOf<List<Offset>>(emptyList())
    var dragRect by mutableStateOf<Rect?>(null)

    val selected: EditItem? get() = items.firstOrNull { it.id == selectedId }

    fun snapshot() {
        undo.addLast(items.toList())
        if (undo.size > 60) undo.removeFirst()
        redo.clear(); canRedo = false
        canUndo = true; dirty = true
    }
    fun undo() {
        val prev = undo.removeLastOrNull() ?: return
        redo.addLast(items.toList()); canRedo = true
        items.clear(); items.addAll(prev)
        canUndo = undo.isNotEmpty(); selectedId = null
    }
    fun redo() {
        val next = redo.removeLastOrNull() ?: return
        undo.addLast(items.toList()); canUndo = true
        items.clear(); items.addAll(next)
        canRedo = redo.isNotEmpty(); selectedId = null; dirty = true
    }
    fun clearHistory() { undo.clear(); canUndo = false; redo.clear(); canRedo = false }
    /** Adds a copy of an item a little lower and to the right. */
    fun duplicate(item: EditItem) {
        val copy = when (item) {
            is TextItem -> item.copy(id = newId(), cover = null, sourceKey = null)
            is ImageItem -> item.copy(id = newId())
            is InkItem -> item.copy(id = newId())
            is BoxItem -> item.copy(id = newId())
            is ShapeItem -> item.copy(id = newId())
        }.moved(14f, 14f)
        add(copy)
    }
    fun add(item: EditItem) { snapshot(); items.add(item); selectedId = item.id }
    fun update(item: EditItem) {
        val i = items.indexOfFirst { it.id == item.id }
        if (i >= 0) items[i] = item
    }
    fun bringToFront(id: Long) {
        val i = items.indexOfFirst { it.id == id }; if (i < 0 || i == items.lastIndex) return
        snapshot(); val it = items.removeAt(i); items.add(it)
    }
    fun sendToBack(id: Long) {
        val i = items.indexOfFirst { it.id == id }; if (i <= 0) return
        snapshot(); val it = items.removeAt(i); items.add(0, it)
    }
    fun remove(id: Long) { snapshot(); items.removeAll { it.id == id }; selectedId = null }
    fun hitTest(p: Offset, slop: Float): EditItem? =
        items.lastOrNull { it.page == page && it.bounds().inflate(slop).contains(p) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(source: File, initialTarget: File, onClose: () -> Unit, prefs: Prefs, startAi: Boolean = false) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val work = remember { File(ctx.cacheDir, "edit/work.pdf") }
    val st = remember { EditorState(work) }
    var target by remember { mutableStateOf(initialTarget) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var prompt by remember { mutableStateOf<TextPrompt?>(null) }
    var signing by remember { mutableStateOf(false) }
    if (signing) SignatureDialog(onDismiss = { signing = false; st.tool = Tool.SELECT }) { bmp ->
        signing = false
        val ps = st.doc?.pageSizes?.getOrNull(st.page)
        if (ps != null) {
            val w = min(180f, ps.width * 0.4f); val h = w * bmp.height / bmp.width
            st.add(ImageItem(newId(), st.page, (ps.width - w) / 2, (ps.height - h) / 2, w, h, bmp))
        }
    }
    var confirmExit by remember { mutableStateOf(false) }
    var saveAsDialog by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var deletePageConfirm by remember { mutableStateOf(false) }

    fun toast(m: String) = Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show()

    // --- AI writer ---
    val aiEnabled = remember { startAi || AiStore.has(ctx, initialTarget) }
    var aiOpen by remember { mutableStateOf(startAi) }
    val chat = remember { mutableStateListOf<ChatMsg>() }
    var aiDoc by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var aiBusy by remember { mutableStateOf(false) }
    val committed = remember { mutableListOf<EditItem>() } // your own edits, re-applied after each AI update
    LaunchedEffect(Unit) {
        if (aiEnabled) {
            val (d, c) = withContext(Dispatchers.IO) { AiStore.load(ctx, initialTarget) }
            aiDoc = d?.takeIf { it.length() > 0 }; chat.addAll(c)
        }
    }

    // Copy the PDF to a private working file; edits are saved back on "Save".
    LaunchedEffect(Unit) {
        val err = withContext(Dispatchers.IO) {
            runCatching {
                work.parentFile?.mkdirs()
                source.copyTo(work, overwrite = true)
            }.exceptionOrNull()
        }
        if (err != null) loadError = err.message else st.version++
    }
    // (Re)open the renderer and re-read the text whenever the working file changes.
    LaunchedEffect(st.version) {
        if (st.version == 0) return@LaunchedEffect
        val opened = withContext(Dispatchers.IO) { runCatching { PdfDoc.open(work) } }
        opened.onSuccess { d ->
            st.doc?.close(); st.doc = d
            st.page = st.page.coerceIn(0, max(0, d.pageCount - 1))
        }.onFailure { loadError = it.message ?: "Can't open this PDF" }
        st.linesLoading = true
        st.lines = withContext(Dispatchers.IO) { PdfText.extract(work) }
        st.linesLoading = false
    }
    DisposableEffect(Unit) { onDispose { st.doc?.close(); st.preview?.close() } }
    // Show changed lines without their old words (instead of a white box over them).
    val coverKey = st.items.mapNotNull { (it as? TextItem)?.cover?.let { c -> it.page to c } }
    LaunchedEffect(coverKey, st.version) {
        if (st.version == 0) return@LaunchedEffect
        if (coverKey.isEmpty()) { st.preview?.close(); st.preview = null; st.patches = emptySet(); st.previewVersion++; return@LaunchedEffect }
        kotlinx.coroutines.delay(150)
        val out = File(work.parentFile, "preview-${System.nanoTime()}.pdf")
        val res = withContext(Dispatchers.IO) {
            runCatching {
                val patches = PdfWriter.previewWithout(work, out, coverKey.groupBy({ it.first }, { it.second }))
                patches to PdfDoc.open(out)
            }
        }
        res.onSuccess { (patches, d) ->
            val old = st.preview
            st.preview = d; st.patches = patches; st.previewVersion++
            old?.close()
        }.onFailure { st.patches = coverKey.map { it.second }.toSet() }
        // old preview files are no longer needed
        withContext(Dispatchers.IO) { work.parentFile?.listFiles()?.filter { it.name.startsWith("preview-") && it != out }?.forEach { it.delete() } }
    }

    /** Burns the pending items into the working file. */
    suspend fun commit() {
        val pending = st.items.toList()
        if (pending.isEmpty()) return
        withContext(Dispatchers.IO) { PdfWriter.applyToFile(ctx, work, pending) }
        if (aiEnabled) committed.addAll(pending)
        st.items.clear(); st.selectedId = null; st.clearHistory()
    }

    fun runBusy(label: String, block: suspend () -> Unit) {
        scope.launch {
            st.busy = label
            runCatching { block() }.onFailure { toast("Failed: ${it.message}") }
            st.busy = null
        }
    }

    fun save(dest: File, then: (() -> Unit)? = null) = runBusy("Saving…") {
        commit()
        withContext(Dispatchers.IO) {
            dest.parentFile?.mkdirs()
            work.copyTo(dest, overwrite = true)
        }
        target = dest
        if (aiEnabled) withContext(Dispatchers.IO) { AiStore.save(ctx, dest, aiDoc, chat.filter { !it.isError }) }
        st.dirty = false
        st.version++
        toast("Saved ${dest.name}")
        then?.invoke()
    }

    fun structural(label: String, op: (com.tom_roush.pdfbox.pdmodel.PDDocument) -> Unit) = runBusy(label) {
        commit()
        withContext(Dispatchers.IO) { PdfWriter.modify(work, op) }
        st.dirty = true
        st.version++
    }

    fun sendAi(text: String) {
        if (prefs.aiKey.isBlank()) { toast("Paste your Google AI key first"); return }
        chat.add(ChatMsg(true, text))
        aiBusy = true
        val fallback = st.doc?.pageSizes?.firstOrNull()?.let { com.tom_roush.pdfbox.pdmodel.common.PDRectangle(it.width, it.height) }
            ?: com.tom_roush.pdfbox.pdmodel.common.PDRectangle.A4
        scope.launch {
            val history = chat.filter { !it.isError }
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val (reply, doc) = Gemini.chat(prefs.aiKey, prefs.aiModel, history, aiDoc)
                    AiLayout.render(ctx, doc, work, fallback)
                    if (committed.isNotEmpty()) PdfWriter.applyToFile(ctx, work, committed.toList())
                    reply to doc
                }
            }
            res.onSuccess { (reply, doc) ->
                aiDoc = doc
                chat.add(ChatMsg(false, reply))
                st.dirty = true
                st.version++
            }.onFailure { e ->
                val msg = when (e) {
                    is java.net.UnknownHostException -> "No internet connection."
                    is java.net.SocketTimeoutException -> "The AI took too long. Try again, or pick the Fast model in Settings."
                    else -> e.message ?: "Something went wrong."
                }
                chat.add(ChatMsg(false, msg, isError = true))
            }
            aiBusy = false
            withContext(Dispatchers.IO) { runCatching { AiStore.save(ctx, target, aiDoc, chat.filter { !it.isError }) } }
        }
    }

    // Insert all pages of another PDF after the current page (merge).
    val pickPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val at = st.page
        runBusy("Inserting pages…") {
            commit()
            val added = withContext(Dispatchers.IO) {
                val tmp = File(ctx.cacheDir, "insert.pdf")
                ctx.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { i.copyTo(it) } }
                var n = 0
                com.tom_roush.pdfbox.pdmodel.PDDocument.load(tmp).use { src ->
                    PdfWriter.modify(work) { doc -> n = insertPages(doc, src, at) }
                }
                tmp.delete(); n
            }
            st.dirty = true; st.version++
            toast("Inserted $added page" + if (added == 1) "" else "s")
        }
    }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) { st.tool = Tool.SELECT; return@rememberLauncherForActivityResult }
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { runCatching { decodeImage(ctx, uri) }.getOrNull() }
            val d = st.doc
            if (bmp == null || d == null) { toast("Couldn't load that image"); return@launch }
            val ps = d.pageSizes[st.page]
            val w = min(ps.width * 0.6f, bmp.width.toFloat())
            val h = w * bmp.height / bmp.width
            st.add(ImageItem(newId(), st.page, (ps.width - w) / 2, (ps.height - h) / 2, w, h, bmp))
            st.tool = Tool.SELECT
        }
    }

    BackHandler { if (st.dirty || st.items.isNotEmpty()) confirmExit = true else onClose() }

    Box(Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { if (st.dirty || st.items.isNotEmpty()) confirmExit = true else onClose() }) {
                        Icon(Icons.Default.Close, "Close")
                    }
                },
                title = {
                    Column {
                        Text(target.nameWithoutExtension, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium)
                        Text(if (st.dirty || st.items.isNotEmpty()) "Unsaved changes" else "Editing",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                actions = {
                    IconButton(onClick = { st.undo() }, enabled = st.canUndo) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
                    if (st.canRedo) IconButton(onClick = { st.redo() }) { Icon(Icons.AutoMirrored.Filled.Redo, "Redo") }
                    TextButton(onClick = { save(target) }, enabled = st.busy == null) {
                        Icon(Icons.Default.Save, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Save")
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Save as copy…") }, { menu = false; saveAsDialog = true },
                                leadingIcon = { Icon(Icons.Default.SaveAs, null) })
                            HorizontalDivider()
                            DropdownMenuItem({ Text("Add blank page after this one") }, {
                                menu = false
                                val at = st.page
                                structural("Adding page…") { doc ->
                                    val ref = doc.getPage(at)
                                    val np = PDPage(ref.mediaBox)
                                    doc.pages.insertAfter(np, ref)
                                }
                                st.page = at + 1
                            }, leadingIcon = { Icon(Icons.Default.AddBox, null) }, enabled = !aiEnabled)
                            DropdownMenuItem({ Text("Duplicate this page") }, {
                                menu = false
                                val at = st.page
                                structural("Duplicating…") { doc ->
                                    val ref = doc.getPage(at)
                                    val dict = com.tom_roush.pdfbox.cos.COSDictionary(ref.cosObject)
                                    val contents = com.tom_roush.pdfbox.cos.COSArray()
                                    when (val c = ref.cosObject.getDictionaryObject(com.tom_roush.pdfbox.cos.COSName.CONTENTS)) {
                                        is com.tom_roush.pdfbox.cos.COSArray -> for (i in 0 until c.size()) contents.add(c.get(i))
                                        is com.tom_roush.pdfbox.cos.COSStream -> contents.add(c)
                                        else -> {}
                                    }
                                    dict.setItem(com.tom_roush.pdfbox.cos.COSName.CONTENTS, contents)
                                    val copy = PDPage(dict)
                                    doc.pages.insertAfter(copy, ref)
                                }
                            }, leadingIcon = { Icon(Icons.Default.ContentCopy, null) }, enabled = !aiEnabled)
                            DropdownMenuItem({ Text("Rotate this page") }, {
                                menu = false
                                val at = st.page
                                structural("Rotating…") { doc -> doc.getPage(at).let { it.rotation = (it.rotation + 90) % 360 } }
                            }, leadingIcon = { Icon(Icons.Default.RotateRight, null) }, enabled = !aiEnabled)
                            DropdownMenuItem({ Text("Move page earlier") }, {
                                menu = false
                                val at = st.page
                                structural("Moving page…") { doc -> movePage(doc, at, at - 1) }
                                st.page = at - 1
                            }, leadingIcon = { Icon(Icons.Default.ArrowUpward, null) }, enabled = !aiEnabled && st.page > 0)
                            DropdownMenuItem({ Text("Move page later") }, {
                                menu = false
                                val at = st.page
                                structural("Moving page…") { doc -> movePage(doc, at, at + 1) }
                                st.page = at + 1
                            }, leadingIcon = { Icon(Icons.Default.ArrowDownward, null) }, enabled = !aiEnabled && st.page < (st.doc?.pageCount ?: 1) - 1)
                            DropdownMenuItem({ Text("Insert pages from another PDF…") }, {
                                menu = false; pickPdf.launch(arrayOf("application/pdf"))
                            }, leadingIcon = { Icon(Icons.Default.PostAdd, null) }, enabled = !aiEnabled)
                            DropdownMenuItem({ Text("Delete this page") }, {
                                menu = false; deletePageConfirm = true
                            }, leadingIcon = { Icon(Icons.Default.Delete, null) }, enabled = !aiEnabled && (st.doc?.pageCount ?: 0) > 1)
                        }
                    }
                },
            )
        },
        bottomBar = { EditorToolbar(st, onTool = { t ->
            st.selectedId = null
            if (t == Tool.IMAGE) pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            if (t == Tool.SIGN) signing = true
            st.tool = t
        }, onEditSelected = { item ->
            prompt = TextPrompt("Edit text", item.draft()) { d ->
                st.snapshot(); st.update(item.with(d))
            }
        }) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().background(Color(0xFFE6E1E0))) {
            val d = st.doc
            if (loadError != null) {
                Text("Can't edit this PDF: $loadError", Modifier.padding(24.dp))
                return@Column
            }
            if (d == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@Column
            }
            // page navigation
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { st.selectedId = null; st.page-- }, enabled = st.page > 0) { Icon(Icons.Default.ChevronLeft, "Previous page") }
                Text("Page ${st.page + 1} of ${d.pageCount}", Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge)
                IconButton(onClick = { st.selectedId = null; st.page++ }, enabled = st.page < d.pageCount - 1) { Icon(Icons.Default.ChevronRight, "Next page") }
            }
            ToolHint(st)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                EditablePage(st, d, onTextPrompt = { prompt = it })
                st.busy?.let {
                    Surface(Modifier.align(Alignment.Center), shape = RoundedCornerShape(16.dp), shadowElevation = 6.dp) {
                        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(16.dp)); Text(it)
                        }
                    }
                }
            }
        }
    }

    if (aiEnabled) AiSidebar(
        open = aiOpen, onOpen = { aiOpen = true }, onClose = { aiOpen = false },
        chat = chat, busy = aiBusy, prefs = prefs, onSend = ::sendAi,
    )
    }

    prompt?.let { p -> TextPromptDialog(p, onDismiss = { prompt = null }) }
    if (confirmExit) AlertDialog(
        onDismissRequest = { confirmExit = false },
        title = { Text("Save changes?") },
        text = { Text("You have unsaved changes to ${target.name}.") },
        confirmButton = { TextButton(onClick = { confirmExit = false; save(target) { onClose() } }) { Text("Save") } },
        dismissButton = {
            Row {
                TextButton(onClick = { confirmExit = false; onClose() }) { Text("Discard") }
                TextButton(onClick = { confirmExit = false }) { Text("Cancel") }
            }
        },
    )
    if (saveAsDialog) NameDialog("Save as copy", "New name", initial = target.nameWithoutExtension + " (edited)",
        confirm = "Save", onDismiss = { saveAsDialog = false }) { name ->
        saveAsDialog = false
        save(FileOps.uniqueFile(target.parentFile ?: ctx.filesDir, name.removeSuffix(".pdf")))
    }
    if (deletePageConfirm) ConfirmDialog("Delete page ${st.page + 1}?", "This page will be removed from the document.", "Delete",
        onDismiss = { deletePageConfirm = false }) {
        deletePageConfirm = false
        val at = st.page
        structural("Deleting page…") { doc -> doc.removePage(at) }
    }
}

@Composable
private fun ToolHint(st: EditorState) {
    val hint = when (st.tool) {
        Tool.SELECT -> "Tap to select, drag to move (it snaps to the guide lines), pinch with two fingers to resize."
        Tool.EDIT_TEXT -> when {
            st.linesLoading -> "Finding text…"
            st.lines[st.page].isNullOrEmpty() -> "No editable text on this page (it may be a scan). Tip: open it in the viewer and use ⋮ → Recognize text (OCR)."
            else -> "Tap a line of text to change it."
        }
        Tool.TEXT -> "Tap where you want to add a text box."
        Tool.IMAGE -> "Pick an image; it is placed in the middle of the page."
        Tool.PEN -> "Draw with your finger."
        Tool.HIGHLIGHT -> "Drag over text to highlight it. It snaps to the lines of text, like selecting text."
        Tool.UNDERLINE -> "Drag over text to underline it."
        Tool.STRIKE -> "Drag over text to strike it out."
        Tool.SHAPE -> "Drag to draw a ${st.shapeKind.label.lowercase()}. Pick box, circle, line or arrow below."
        Tool.SIGN -> "Your signature is placed in the middle of the page: drag it where it belongs."
        Tool.WHITEOUT -> "Drag over something to cover it with white."
    }
    Text(
        hint, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 16.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer,
    )
}

@Composable
private fun EditablePage(st: EditorState, doc: PdfDoc, onTextPrompt: (TextPrompt) -> Unit) {
    val pageIndex = st.page.coerceIn(0, doc.pageCount - 1)
    BoxWithConstraints(Modifier.fillMaxSize().padding(12.dp), contentAlignment = Alignment.Center) {
        val ps = doc.pageSizes[pageIndex]
        val density = LocalDensity.current
        val scale = min(constraints.maxWidth / ps.width, constraints.maxHeight / ps.height)
        val wPx = ps.width * scale
        val hPx = ps.height * scale
        val renderW = (wPx * 1.5f).roundToInt().coerceAtMost(2600)
        // keep showing the last picture until the new one is ready (no flicker while editing)
        var bmp by remember { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(doc, pageIndex, renderW, st.version, st.previewVersion) {
            val src = st.preview?.takeIf { it.pageCount == doc.pageCount } ?: doc
            (src.render(pageIndex, renderW) ?: doc.render(pageIndex, renderW))?.let { bmp = it }
        }
        LaunchedEffect(pageIndex) { bmp = null }
        val handleR = with(density) { 14.dp.toPx() }
        val slop = with(density) { 8.dp.toPx() } / scale

        Box(
            Modifier.size(with(density) { wPx.toDp() }, with(density) { hPx.toDp() })
                .shadow(6.dp).background(Color.White),
        ) {
            bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(st, scale, pageIndex) {
                        detectTapGestures(
                            onTap = { o -> onTap(st, o / scale, slop, pageIndex, onTextPrompt) },
                            onDoubleTap = { o ->
                                val hit = st.hitTest(o / scale, slop)
                                if (hit is TextItem) {
                                    st.selectedId = hit.id
                                    onTextPrompt(TextPrompt("Edit text", hit.draft()) { d -> st.snapshot(); st.update(hit.with(d)) })
                                } else onTap(st, o / scale, slop, pageIndex, onTextPrompt)
                            },
                        )
                    }
                    .pointerInput(st, scale, pageIndex) { editorGestures(st, scale, handleR, slop, pageIndex, ps) },
            ) {
                drawItems(st, pageIndex, scale, handleR)
            }
        }
    }
}

private fun onTap(st: EditorState, p: Offset, slop: Float, page: Int, onTextPrompt: (TextPrompt) -> Unit) {
    when (st.tool) {
        Tool.SELECT, Tool.IMAGE, Tool.SIGN, Tool.SHAPE -> st.selectedId = st.hitTest(p, slop)?.id
        Tool.TEXT -> {
            val hit = st.hitTest(p, slop)
            if (hit is TextItem) { st.selectedId = hit.id; return }
            onTextPrompt(TextPrompt("Add text", TextDraft("", st.textSize, st.textFont, st.textBold, st.color)) { d ->
                if (d.text.isNotBlank()) {
                    st.textSize = d.size; st.textFont = d.font; st.textBold = d.bold; st.color = d.color
                    st.add(TextItem(newId(), page, p.x, p.y - d.size * 0.6f, d.text, d.size, d.color,
                        font = d.font, bold = d.bold))
                }
            })
        }
        Tool.EDIT_TEXT -> {
            val lines = st.lines[page].orEmpty()
            val idx = lines.indexOfFirst { it.rect.inflate(2f).contains(p) }
            if (idx < 0) { st.selectedId = st.hitTest(p, slop)?.id; return }
            val key = "$page:$idx"
            val existing = st.items.filterIsInstance<TextItem>().firstOrNull { it.sourceKey == key }
            if (existing != null) {
                st.selectedId = existing.id
                onTextPrompt(TextPrompt("Change text", existing.draft()) { d -> st.snapshot(); st.update(existing.with(d)) })
            } else {
                val line = lines[idx]
                // start from the line's own look: same font, size, colour and weight
                val orig = TextDraft(line.text, (Math.round(line.fontSize * 2) / 2f).coerceAtLeast(4f), line.closestFont(), line.bold,
                    line.color, line.fontRef, line.fontName)
                onTextPrompt(TextPrompt("Change text", orig) { d ->
                    if (d == orig) return@TextPrompt
                    val cover = Rect(line.left - 1f, line.top - 1f, line.right + 1.5f, line.bottom + 1f)
                    st.add(TextItem(newId(), page, line.left, line.baseline - Fonts.ascent(d.font, d.bold) * d.size, d.text,
                        d.size, d.color, cover = cover, sourceKey = key, font = d.font, bold = d.bold,
                        pdfFontRef = d.originalRef, pdfFontName = d.originalName))
                })
            }
        }
        else -> {}
    }
}

private enum class DragMode { NONE, MOVE, RESIZE }

/**
 * One finger: move / resize the selection, draw, or drag out a highlight.
 * Two fingers: pinch to resize (and move) the selected item.
 */
private suspend fun PointerInputScope.editorGestures(
    st: EditorState, scale: Float, handleR: Float, slop: Float, page: Int, pageSize: PageSizePt,
) {
    val snapDist = 7.dp.toPx() / scale
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val start = down.position / scale
        var started = false
        var pinching = false
        var mode = DragMode.NONE
        var raw: EditItem? = null
        var pinchBase: EditItem? = null
        var zoomAcc = 1f
        var panAcc = Offset.Zero
        var slopAcc = Offset.Zero

        fun beginSingle() {
            when (st.tool) {
                Tool.SELECT, Tool.IMAGE, Tool.SIGN, Tool.SHAPE.takeIf { st.selected is ShapeItem } ?: Tool.SELECT, Tool.TEXT, Tool.EDIT_TEXT -> {
                    val sel = st.selected
                    if (sel != null && sel.page == page && sel !is InkItem) {
                        val b = sel.bounds()
                        if (hypot(start.x - b.right, start.y - b.bottom) * scale < handleR * 2f) {
                            mode = DragMode.RESIZE; st.snapshot(); return
                        }
                    }
                    val hit = st.hitTest(start, slop)
                    if (hit != null && (st.tool == Tool.SELECT || st.tool == Tool.IMAGE || st.tool == Tool.SIGN || hit.id == st.selectedId)) {
                        st.selectedId = hit.id; mode = DragMode.MOVE; st.snapshot(); raw = hit
                    }
                }
                Tool.PEN -> st.inkPoints = listOf(start)
                Tool.HIGHLIGHT, Tool.UNDERLINE, Tool.STRIKE, Tool.WHITEOUT -> { st.dragRect = Rect(start, start); st.dragStart = start }
                Tool.SHAPE -> { st.dragStart = start; st.shapeEnd = start }
            }
        }

        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) break

            if (pressed.size >= 2) {
                if (!pinching) {
                    pinching = true
                    st.inkPoints = emptyList(); st.dragRect = null; st.guidesX = emptyList(); st.guidesY = emptyList()
                    // pinch the selected item, or the item under the fingers
                    val centroid = event.calculateCentroid(useCurrent = true) / scale
                    val target = st.selected?.takeIf { it.page == page } ?: st.hitTest(centroid, slop * 3)
                    if (target != null) {
                        if (mode == DragMode.NONE) st.snapshot()
                        st.selectedId = target.id
                        pinchBase = st.selected
                    }
                    zoomAcc = 1f; panAcc = Offset.Zero
                }
                val base = pinchBase
                if (base != null) {
                    zoomAcc *= event.calculateZoom()
                    panAcc += event.calculatePan() / scale
                    st.update(scaleItem(base, zoomAcc).moved(panAcc.x, panAcc.y))
                }
                event.changes.forEach { it.consume() }
                continue
            }
            if (pinching) { event.changes.forEach { it.consume() }; continue }

            val change = pressed.first()
            val delta = change.position - change.previousPosition
            if (!started) {
                slopAcc += delta
                if (slopAcc.getDistance() < viewConfiguration.touchSlop) continue
                started = true
                beginSingle()
            }
            change.consume()
            val p = change.position / scale
            val d = delta / scale
            when (st.tool) {
                Tool.PEN -> st.inkPoints = st.inkPoints + p
                Tool.SHAPE -> st.shapeEnd = p
                Tool.HIGHLIGHT, Tool.UNDERLINE, Tool.STRIKE, Tool.WHITEOUT -> st.dragRect = Rect(
                    min(start.x, p.x), min(start.y, p.y), max(start.x, p.x), max(start.y, p.y),
                )
                else -> when (mode) {
                    DragMode.MOVE -> {
                        val r = (raw ?: continue).moved(d.x, d.y)
                        raw = r
                        st.update(snap(st, r, page, pageSize, snapDist))
                    }
                    DragMode.RESIZE -> st.selected?.let { st.update(resize(it, d)) }
                    DragMode.NONE -> {}
                }
            }
        }

        st.guidesX = emptyList(); st.guidesY = emptyList()
        if (!started || pinching) {
            st.inkPoints = emptyList(); st.dragRect = null; st.shapeEnd = null
            return@awaitEachGesture
        }
        when (st.tool) {
            Tool.PEN -> {
                if (st.inkPoints.size > 1) st.add(InkItem(newId(), page, simplify(st.inkPoints), st.color, st.penWidth))
                st.inkPoints = emptyList(); st.selectedId = null
            }
            Tool.HIGHLIGHT, Tool.UNDERLINE, Tool.STRIKE -> {
                val r = st.dragRect
                if (r != null && (r.width > 2 || r.height > 2)) {
                    val boxes = markBoxes(st.tool, st.lines[page].orEmpty(), r, st.dragStart, st.color, page)
                    if (boxes.isNotEmpty()) { st.snapshot(); boxes.forEach { st.items.add(it) }; st.dirty = true }
                    st.selectedId = null
                }
                st.dragRect = null
            }
            Tool.SHAPE -> {
                val e = st.shapeEnd
                if (e != null && hypot(e.x - st.dragStart.x, e.y - st.dragStart.y) > 4f) {
                    st.add(makeShape(st, page, st.dragStart, e))
                }
                st.shapeEnd = null
            }
            Tool.WHITEOUT -> {
                val r = st.dragRect
                if (r != null && r.width > 2 && r.height > 2) {
                    st.add(BoxItem(newId(), page, r.left, r.top, r.width, r.height, 0xFFFFFFFF.toInt(), 1f))
                    st.selectedId = null
                }
                st.dragRect = null
            }
            else -> {}
        }
    }
}

/**
 * Snaps a moving item to the page centre and edges, and to the edges/centres of other items
 * and the left edge of text lines, and shows guide lines where it snapped.
 */
private fun snap(st: EditorState, item: EditItem, page: Int, ps: PageSizePt, dist: Float): EditItem {
    val b = item.bounds()
    val xs = mutableListOf(ps.width / 2f, 0f, ps.width)
    val ys = mutableListOf(ps.height / 2f, 0f, ps.height)
    st.items.filter { it.page == page && it.id != item.id }.forEach { o ->
        val ob = o.bounds()
        xs += listOf(ob.left, ob.center.x, ob.right); ys += listOf(ob.top, ob.center.y, ob.bottom)
    }
    st.lines[page].orEmpty().forEach { xs += it.left }
    fun best(cands: List<Float>, guides: List<Float>): Pair<Float, Float>? {
        var bestD = dist; var res: Pair<Float, Float>? = null
        for (c in cands) for (g in guides) {
            val dd = abs(g - c)
            if (dd < bestD) { bestD = dd; res = (g - c) to g }
        }
        return res
    }
    val bx = best(listOf(b.left, b.center.x, b.right), xs)
    val by = best(listOf(b.top, b.center.y, b.bottom), ys)
    st.guidesX = listOfNotNull(bx?.second)
    st.guidesY = listOfNotNull(by?.second)
    return item.moved(bx?.first ?: 0f, by?.first ?: 0f)
}

/** Scales an item around its centre by [f]. */
private fun scaleItem(item: EditItem, f: Float): EditItem {
    val c = item.bounds().center
    return when (item) {
        is ImageItem -> {
            val w = (item.w * f).coerceIn(12f, 3000f); val h = w * item.h / item.w
            item.copy(x = c.x - w / 2, y = c.y - h / 2, w = w, h = h)
        }
        is BoxItem -> {
            val w = (item.w * f).coerceAtLeast(4f); val h = (item.h * f).coerceAtLeast(4f)
            item.copy(x = c.x - w / 2, y = c.y - h / 2, w = w, h = h)
        }
        is TextItem -> {
            val ns = (item.size * f).coerceIn(4f, 200f)
            val scaled = item.copy(size = ns)
            val nb = scaled.bounds()
            scaled.copy(x = c.x - nb.width / 2, y = c.y - nb.height / 2)
        }
        is InkItem -> item.copy(points = item.points.map { c + (it - c) * f })
        is ShapeItem -> item.copy(x1 = c.x + (item.x1 - c.x) * f, y1 = c.y + (item.y1 - c.y) * f, x2 = c.x + (item.x2 - c.x) * f, y2 = c.y + (item.y2 - c.y) * f)
    }
}

private fun resize(item: EditItem, d: Offset): EditItem = when (item) {
    is ImageItem -> {
        val nw = max(16f, item.w + d.x)
        item.copy(w = nw, h = nw * item.h / item.w)
    }
    is BoxItem -> item.copy(w = max(4f, item.w + d.x), h = max(4f, item.h + d.y))
    is TextItem -> {
        val b = item.bounds()
        val f = (b.width + d.x) / b.width
        item.copy(size = (item.size * f).coerceIn(4f, 200f))
    }
    is InkItem -> item
    is ShapeItem -> if (item.kind == ShapeKind.LINE || item.kind == ShapeKind.ARROW) item.copy(x2 = item.x2 + d.x, y2 = item.y2 + d.y)
        else item.copy(x2 = max(item.x1 + 4f, item.x2 + d.x), y2 = max(item.y1 + 4f, item.y2 + d.y))
}

/** Drops points that are very close together to keep the PDF small. */
private fun simplify(pts: List<Offset>): List<Offset> {
    if (pts.size < 3) return pts
    val out = mutableListOf(pts.first())
    for (p in pts.drop(1)) if ((p - out.last()).getDistance() > 0.8f) out += p
    if (out.last() != pts.last()) out += pts.last()
    return out
}

private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)

private fun DrawScope.drawItems(st: EditorState, page: Int, scale: Float, handleR: Float) {
    fun r(rect: Rect) = Rect(rect.left * scale, rect.top * scale, rect.right * scale, rect.bottom * scale)
    val pageItems = st.items.filter { it.page == page }

    // recognized text outlines
    if (st.tool == Tool.EDIT_TEXT) {
        val replaced = pageItems.mapNotNull { (it as? TextItem)?.sourceKey }.toSet()
        st.lines[page].orEmpty().forEachIndexed { i, line ->
            if ("$page:$i" in replaced) return@forEachIndexed
            val rr = r(line.rect)
            drawRect(Color(0x221E88E5), rr.topLeft, rr.size)
            drawRect(Color(0x991E88E5), rr.topLeft, rr.size, style = Stroke(1.dp.toPx()))
        }
    }
    // white covers of changed text
    pageItems.forEach { if (it is TextItem && it.cover != null && it.cover in st.patches) { val rr = r(it.cover); drawRect(Color.White, rr.topLeft, rr.size) } }

    for (item in pageItems) when (item) {
        is BoxItem -> { val rr = r(item.bounds()); drawRect(Color(item.color), rr.topLeft, rr.size, alpha = item.alpha) }
        is ImageItem -> {
            val rr = r(item.bounds())
            drawImage(
                item.bitmap.asImageBitmap(),
                dstOffset = IntOffset(rr.left.roundToInt(), rr.top.roundToInt()),
                dstSize = IntSize(rr.width.roundToInt().coerceAtLeast(1), rr.height.roundToInt().coerceAtLeast(1)),
            )
        }
        is InkItem -> drawInk(item.points, item.color, item.width, scale)
        is ShapeItem -> drawShape(item, scale)
        is TextItem -> drawIntoCanvas { c ->
            Fonts.paintFor(textPaint, item.font, item.bold, item.size * scale)
            textPaint.color = item.color
            item.text.split('\n').forEachIndexed { i, line ->
                val baseline = (item.y + item.ascent * item.size + i * Fonts.LINE * item.size) * scale
                c.nativeCanvas.drawText(line, item.x * scale, baseline, textPaint)
            }
        }
    }
    // in-progress gestures
    if (st.inkPoints.size > 1) drawInk(st.inkPoints, st.color, st.penWidth, scale)
    st.shapeEnd?.let { e -> if (st.tool == Tool.SHAPE) drawShape(makeShape(st, st.page, st.dragStart, e), scale) }
    st.dragRect?.let {
        val rr = r(it)
        if (st.tool in setOf(Tool.HIGHLIGHT, Tool.UNDERLINE, Tool.STRIKE)) {
            for (b in markBoxes(st.tool, st.lines[st.page].orEmpty(), it, st.dragStart, st.color, st.page))
                drawRect(Color(b.color), Offset(b.x * scale, b.y * scale), Size(b.w * scale, b.h * scale), alpha = b.alpha)
        } else { drawRect(Color.White, rr.topLeft, rr.size); drawRect(Color.Gray, rr.topLeft, rr.size, style = Stroke(1.dp.toPx())) }
    }
    // snap guides
    val guideColor = Color(0xFFE91E63)
    st.guidesX.forEach { x -> drawLine(guideColor, Offset(x * scale, 0f), Offset(x * scale, size.height), 1.5.dp.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 6f))) }
    st.guidesY.forEach { y -> drawLine(guideColor, Offset(0f, y * scale), Offset(size.width, y * scale), 1.5.dp.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 6f))) }
    // selection
    st.selected?.takeIf { it.page == page }?.let { sel ->
        val rr = r(sel.bounds()).inflate(3.dp.toPx())
        drawRoundRect(
            Color(0xFF1E88E5), rr.topLeft, rr.size, CornerRadius(4.dp.toPx()),
            style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f))),
        )
        if (sel !is InkItem) {
            drawCircle(Color.White, handleR, rr.bottomRight)
            drawCircle(Color(0xFF1E88E5), handleR * 0.7f, rr.bottomRight)
        }
    }
}

private fun DrawScope.drawInk(points: List<Offset>, color: Int, width: Float, scale: Float) {
    val path = androidx.compose.ui.graphics.Path()
    points.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x * scale, p.y * scale) else path.lineTo(p.x * scale, p.y * scale) }
    drawPath(path, Color(color), style = Stroke(width * scale, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
private fun EditorToolbar(st: EditorState, onTool: (Tool) -> Unit, onEditSelected: (TextItem) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 12.dp) {
        Column(Modifier.navigationBarsPadding()) {
            val sel = st.selected
            val showColors = sel is TextItem || sel is InkItem || (sel is BoxItem && sel.alpha < 1f) ||
                sel is ShapeItem || (sel == null && st.tool in setOf(Tool.TEXT, Tool.PEN, Tool.HIGHLIGHT, Tool.UNDERLINE, Tool.STRIKE, Tool.SHAPE))
            val showText = sel is TextItem || (sel == null && st.tool == Tool.TEXT)
            val showPen = (sel == null && st.tool in setOf(Tool.PEN, Tool.SHAPE)) || sel is ShapeItem
            val showShape = (sel == null && st.tool == Tool.SHAPE) || sel is ShapeItem
            if (showColors || showText || showPen || showShape || sel != null) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showText) {
                        val t = sel as? TextItem
                        val font = t?.font ?: st.textFont
                        val bold = t?.bold ?: st.textBold
                        val size = t?.size ?: st.textSize
                        FontPicker(font) { f ->
                            st.textFont = f
                            if (t != null) { st.snapshot(); st.update(t.copy(font = f)) }
                        }
                        FilterChip(selected = bold, onClick = {
                            st.textBold = !bold
                            if (t != null) { st.snapshot(); st.update(t.copy(bold = !bold)) }
                        }, label = { Text("B", fontWeight = androidx.compose.ui.text.font.FontWeight.Black) })
                        Row(
                            Modifier.clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = {
                                val ns = (size - 1f).coerceAtLeast(4f); st.textSize = ns
                                if (t != null) { st.snapshot(); st.update(t.copy(size = ns)) }
                            }, Modifier.size(36.dp)) { Icon(Icons.Default.Remove, "Smaller", Modifier.size(18.dp)) }
                            Text("${size.roundToInt()}", style = MaterialTheme.typography.labelLarge)
                            IconButton(onClick = {
                                val ns = (size + 1f).coerceAtMost(200f); st.textSize = ns
                                if (t != null) { st.snapshot(); st.update(t.copy(size = ns)) }
                            }, Modifier.size(36.dp)) { Icon(Icons.Default.Add, "Bigger", Modifier.size(18.dp)) }
                        }
                    }
                    if (showShape) {
                        val sh = sel as? ShapeItem
                        if (sh == null) ShapeKind.entries.forEach { k ->
                            FilterChip(st.shapeKind == k, { st.shapeKind = k }, label = { Text(k.label) }, leadingIcon = {
                                Icon(when (k) { ShapeKind.RECT -> Icons.Default.CropSquare; ShapeKind.ELLIPSE -> Icons.Default.RadioButtonUnchecked
                                    ShapeKind.LINE -> Icons.Default.HorizontalRule; ShapeKind.ARROW -> Icons.AutoMirrored.Filled.ArrowForward }, null, Modifier.size(18.dp))
                            })
                        }
                        if (sh == null || sh.kind == ShapeKind.RECT || sh.kind == ShapeKind.ELLIPSE) {
                            val filled = sh?.fill != null || (sh == null && st.shapeFill)
                            FilterChip(filled, {
                                if (sh != null) { st.snapshot(); st.update(sh.copy(fill = if (sh.fill == null) lighter(sh.color) else null)) }
                                else st.shapeFill = !st.shapeFill
                            }, label = { Text("Fill") }, leadingIcon = { Icon(Icons.Default.FormatColorFill, null, Modifier.size(18.dp)) })
                        }
                        VerticalDivider(Modifier.height(28.dp))
                    }
                    if (showPen) {
                        listOf(1.5f, 2.5f, 5f, 9f).forEach { w ->
                            val sh = sel as? ShapeItem
                            FilterChip(selected = (sh?.width ?: st.penWidth) == w, onClick = {
                                st.penWidth = w
                                if (sh != null) { st.snapshot(); st.update(sh.copy(width = w)) }
                            },
                                label = { Box(Modifier.size(width = 22.dp, height = (w * 0.9f).dp.coerceAtLeast(1.dp)).background(Color(st.color), RoundedCornerShape(50))) })
                        }
                    }
                    if (showColors) Palette.forEach { c ->
                        val current = when (sel) { is TextItem -> sel.color; is InkItem -> sel.color; is BoxItem -> sel.color; is ShapeItem -> sel.color; else -> st.color }
                        Box(
                            Modifier.size(30.dp).shadow(if (current == c) 4.dp else 0.dp, CircleShape).clip(CircleShape).background(Color(c))
                                .border(if (current == c) 3.dp else 1.dp, if (current == c) MaterialTheme.colorScheme.primary else Color(0x33000000), CircleShape)
                                .clickable {
                                    st.color = c
                                    when (sel) {
                                        is TextItem -> { st.snapshot(); st.update(sel.copy(color = c)) }
                                        is InkItem -> { st.snapshot(); st.update(sel.copy(color = c)) }
                                        is BoxItem -> { st.snapshot(); st.update(sel.copy(color = c)) }
                                        is ShapeItem -> { st.snapshot(); st.update(sel.copy(color = c, fill = sel.fill?.let { lighter(c) })) }
                                        else -> {}
                                    }
                                },
                        )
                    }
                    if (sel != null) {
                        VerticalDivider(Modifier.height(28.dp))
                        if (sel is TextItem) SmallAction(Icons.Default.Edit, "Edit") { onEditSelected(sel) }
                        SmallAction(Icons.Default.ContentCopy, "Duplicate") { st.duplicate(sel) }
                        SmallAction(Icons.Default.FlipToFront, "To front") { st.bringToFront(sel.id) }
                        SmallAction(Icons.Default.FlipToBack, "To back") { st.sendToBack(sel.id) }
                        SmallAction(Icons.Default.Delete, "Delete") { st.remove(sel.id) }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                Tool.entries.forEach { t ->
                    val on = st.tool == t
                    Column(
                        Modifier.padding(horizontal = 2.dp).clip(RoundedCornerShape(16.dp)).clickable { onTool(t) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier.clip(RoundedCornerShape(50))
                                .background(if (on) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                .padding(horizontal = 14.dp, vertical = 4.dp),
                        ) {
                            Icon(t.icon, null, tint = if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(t.label, style = MaterialTheme.typography.labelSmall,
                            color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun FontPicker(font: PdfFont, onPick: (PdfFont) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(font.label, fontFamily = androidx.compose.ui.text.font.FontFamily(Fonts.typeface(font, false))) },
            trailingIcon = { Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp)) },
        )
        DropdownMenu(open, { open = false }) {
            PdfFont.entries.forEach { f ->
                DropdownMenuItem(
                    text = { Text(f.label, fontFamily = androidx.compose.ui.text.font.FontFamily(Fonts.typeface(f, false)),
                        style = MaterialTheme.typography.titleMedium) },
                    leadingIcon = { RadioButton(f == font, null) },
                    onClick = { open = false; onPick(f) },
                )
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun TextPromptDialog(p: TextPrompt, onDismiss: () -> Unit) {
    var d by remember(p) { mutableStateOf(p.initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(p.title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(d.text, { d = d.copy(text = it) }, Modifier.fillMaxWidth(), minLines = 2, maxLines = 8,
                    placeholder = { Text("Type here…") })
                Spacer(Modifier.height(12.dp))
                // live preview in the chosen font
                Text(
                    d.text.ifBlank { "Preview" }.lines().first().take(40),
                    fontFamily = androidx.compose.ui.text.font.FontFamily(Fonts.typeface(d.font, d.bold)),
                    fontWeight = if (d.bold && d.font.fakeBold(true)) androidx.compose.ui.text.font.FontWeight.Bold else null,
                    color = Color(d.color).let { if (d.color == 0xFFFFFFFF.toInt()) Color.Gray else it },
                    style = MaterialTheme.typography.titleLarge, maxLines = 1,
                )
                Spacer(Modifier.height(8.dp))
                Text("Size: ${if (d.size % 1f == 0f) d.size.roundToInt().toString() else "%.1f".format(d.size)} pt", style = MaterialTheme.typography.labelLarge)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { d = d.copy(size = (d.size - 1).coerceAtLeast(4f)) }) { Icon(Icons.Default.Remove, "Smaller") }
                    Slider(d.size, { d = d.copy(size = it.roundToInt().toFloat()) }, valueRange = 4f..96f, modifier = Modifier.weight(1f))
                    IconButton(onClick = { d = d.copy(size = (d.size + 1).coerceAtMost(200f)) }) { Icon(Icons.Default.Add, "Bigger") }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (p.initial.originalRef != null) FilterChip(
                        selected = d.originalRef != null,
                        onClick = { d = if (d.originalRef != null) d.copy(originalRef = null, originalName = null)
                            else d.copy(originalRef = p.initial.originalRef, originalName = p.initial.originalName, font = p.initial.font) },
                        label = { Text("Original font", maxLines = 1) },
                    )
                    FontPicker(d.font) { d = d.copy(font = it, originalRef = null, originalName = null) }
                    FilterChip(selected = d.bold, onClick = { d = d.copy(bold = !d.bold) },
                        label = { Text("Bold", fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) })
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Palette.forEach { c ->
                        Box(
                            Modifier.size(30.dp).clip(CircleShape).background(Color(c))
                                .border(if (d.color == c) 3.dp else 1.dp, if (d.color == c) MaterialTheme.colorScheme.primary else Color(0x33000000), CircleShape)
                                .clickable { d = d.copy(color = c) },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDismiss(); p.onDone(d) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Loads a picked image, downscaled, in a format PdfBox can read. */
internal fun decodeImage(ctx: Context, uri: Uri): Bitmap {
    val maxSide = 2000
    return if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { dec, info, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val big = max(info.size.width, info.size.height)
            if (big > maxSide) {
                val f = maxSide.toFloat() / big
                dec.setTargetSize((info.size.width * f).toInt().coerceAtLeast(1), (info.size.height * f).toInt().coerceAtLeast(1))
            }
        }
    } else {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        while (max(opts.outWidth, opts.outHeight) / sample > maxSide) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o2)!! }
    }.let { if (it.config != Bitmap.Config.ARGB_8888) it.copy(Bitmap.Config.ARGB_8888, false) else it }
}

@Suppress("unused") private fun unused(a: Size, b: Float) = abs(b)


/**
 * Turns a drag over text into highlight/underline/strike-out bars that follow the lines of text,
 * like selecting text: the first line from where you started, the lines in between completely,
 * the last line up to where you let go. Without text under the finger, the dragged box is used.
 */
private fun markBoxes(tool: Tool, lines: List<TextLine>, r: Rect, start: Offset, color: Int, page: Int): List<BoxItem> {
    val hit = lines.filter { l ->
        val h = l.bottom - l.top
        val overlapY = min(l.bottom, r.bottom) - max(l.top, r.top)
        (overlapY > h * 0.3f || r.center.y in l.top..l.bottom) && l.right > r.left && l.left < r.right
    }.sortedBy { it.top }
    val black = color == 0xFF000000.toInt()
    val hlColor = if (black) HIGHLIGHT_YELLOW else color
    if (hit.isEmpty()) {
        if (tool != Tool.HIGHLIGHT || r.width < 3 || r.height < 3) return emptyList()
        return listOf(BoxItem(newId(), page, r.left, r.top, r.width, r.height, hlColor, 0.35f))
    }
    val end = Offset(if (abs(start.x - r.left) < 0.5f) r.right else r.left, if (abs(start.y - r.top) < 0.5f) r.bottom else r.top)
    val (from, to) = if (start.y <= end.y) start to end else end to start
    return hit.mapIndexed { i, l ->
        val x0 = if (hit.size == 1) min(from.x, to.x) else if (i == 0) from.x else l.left
        val x1 = if (hit.size == 1) max(from.x, to.x) else if (i == hit.lastIndex) to.x else l.right
        val left = x0.coerceIn(l.left, l.right); val right = x1.coerceIn(l.left, l.right)
        val w = (right - left).coerceAtLeast(2f)
        val fs = l.fontSize
        when (tool) {
            Tool.UNDERLINE -> BoxItem(newId(), page, left, l.baseline + fs * 0.09f, w, max(0.7f, fs * 0.065f), if (black) 0xFF000000.toInt() else color, 1f)
            Tool.STRIKE -> BoxItem(newId(), page, left, l.baseline - fs * 0.30f, w, max(0.7f, fs * 0.065f), if (black) 0xFFD32F2F.toInt() else color, 1f)
            else -> BoxItem(newId(), page, left, l.top, w, l.bottom - l.top, hlColor, 0.35f)
        }
    }.filter { it.w > 2f }
}


/** Moves page [from] to position [to] (0-based). */
internal fun movePage(doc: com.tom_roush.pdfbox.pdmodel.PDDocument, from: Int, to: Int) {
    if (from == to || to !in 0 until doc.numberOfPages) return
    val page = doc.getPage(from)
    val other = doc.getPage(to)
    doc.pages.remove(page)
    if (to > from) doc.pages.insertAfter(page, other) else doc.pages.insertBefore(page, other)
}

/** Copies every page of [src] into [doc], right after page [after]. Returns how many were added. */
internal fun insertPages(doc: com.tom_roush.pdfbox.pdmodel.PDDocument, src: com.tom_roush.pdfbox.pdmodel.PDDocument, after: Int): Int {
    var anchor = doc.getPage(after.coerceIn(0, doc.numberOfPages - 1))
    var n = 0
    for (p in src.pages) {
        val imported = doc.importPage(p)
        // importPage appends at the end: move it into place
        doc.pages.remove(imported)
        doc.pages.insertAfter(imported, anchor)
        anchor = imported; n++
    }
    return n
}


private fun lighter(c: Int): Int {
    val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
    fun mix(v: Int) = v + (255 - v) * 3 / 4
    return (0xFF shl 24) or (mix(r) shl 16) or (mix(g) shl 8) or mix(b)
}

private fun makeShape(st: EditorState, page: Int, a: Offset, b: Offset): ShapeItem {
    val k = st.shapeKind
    val (p1, p2) = if (k == ShapeKind.RECT || k == ShapeKind.ELLIPSE)
        Offset(min(a.x, b.x), min(a.y, b.y)) to Offset(max(a.x, b.x), max(a.y, b.y)) else a to b
    return ShapeItem(newId(), page, k, p1.x, p1.y, p2.x, p2.y, st.color, st.penWidth,
        if (st.shapeFill && (k == ShapeKind.RECT || k == ShapeKind.ELLIPSE)) lighter(st.color) else null)
}

private fun DrawScope.drawShape(sh: ShapeItem, scale: Float) {
    val a = Offset(sh.x1 * scale, sh.y1 * scale); val b = Offset(sh.x2 * scale, sh.y2 * scale)
    val stroke = Stroke(sh.width * scale, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
    val tl = Offset(min(a.x, b.x), min(a.y, b.y)); val size = Size(abs(b.x - a.x), abs(b.y - a.y))
    when (sh.kind) {
        ShapeKind.RECT -> { sh.fill?.let { drawRect(Color(it), tl, size) }; drawRect(Color(sh.color), tl, size, style = stroke) }
        ShapeKind.ELLIPSE -> { sh.fill?.let { drawOval(Color(it), tl, size) }; drawOval(Color(sh.color), tl, size, style = stroke) }
        ShapeKind.LINE, ShapeKind.ARROW -> {
            drawLine(Color(sh.color), a, b, sh.width * scale, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            if (sh.kind == ShapeKind.ARROW) {
                val ang = kotlin.math.atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())
                val len = (sh.width * 4 + 6) * scale
                val path = androidx.compose.ui.graphics.Path().apply {
                    moveTo(b.x, b.y)
                    lineTo(b.x + (len * kotlin.math.cos(ang + Math.PI * 0.85)).toFloat(), b.y + (len * kotlin.math.sin(ang + Math.PI * 0.85)).toFloat())
                    lineTo(b.x + (len * kotlin.math.cos(ang - Math.PI * 0.85)).toFloat(), b.y + (len * kotlin.math.sin(ang - Math.PI * 0.85)).toFloat())
                    close()
                }
                drawPath(path, Color(sh.color))
            }
        }
    }
}


/** Draw your signature once; it is kept on the phone and can be placed on any PDF. */
@Composable
private fun SignatureDialog(onDismiss: () -> Unit, onPlace: (Bitmap) -> Unit) {
    val ctx = LocalContext.current
    val file = remember { File(ctx.filesDir, "signature.png") }
    var saved by remember { mutableStateOf(if (file.exists()) android.graphics.BitmapFactory.decodeFile(file.absolutePath) else null) }
    var drawing by remember { mutableStateOf(saved == null) }
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var current by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var ink by remember { mutableIntStateOf(0xFF0D2A6B.toInt()) }
    var padSize by remember { mutableStateOf(IntSize.Zero) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (drawing) "Draw your signature" else "Your signature") },
        text = {
            Column {
                Box(
                    Modifier.fillMaxWidth().height(200.dp).clip(RoundedCornerShape(16.dp)).background(Color.White)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    val b = saved
                    if (!drawing && b != null) Image(b.asImageBitmap(), "Signature", Modifier.fillMaxSize().padding(12.dp))
                    else {
                        androidx.compose.foundation.Canvas(
                            Modifier.fillMaxSize().onSizeChanged { padSize = it }.pointerInput(Unit) {
                                detectDragGestures(
                                    onDragStart = { current = listOf(it) },
                                    onDrag = { ch, _ -> ch.consume(); current = current + ch.position },
                                    onDragEnd = { if (current.size > 1) strokes.add(current); current = emptyList() },
                                )
                            },
                        ) {
                            val y = size.height * 0.75f
                            drawLine(Color(0xFFBDBDBD), Offset(24f, y), Offset(size.width - 24f, y), 2f)
                            (strokes + listOf(current)).forEach { st -> drawInk(st, ink, 3.2f, 1f) }
                        }
                        if (strokes.isEmpty() && current.isEmpty())
                            Text("Sign here with your finger", color = Color(0xFF9E9E9E), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (drawing) Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf(0xFF0D2A6B.toInt(), 0xFF000000.toInt(), 0xFF1565C0.toInt()).forEach { c ->
                        Box(Modifier.size(28.dp).clip(CircleShape).background(Color(c)).border(if (ink == c) 3.dp else 0.dp, MaterialTheme.colorScheme.primary, CircleShape).clickable { ink = c })
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { strokes.clear() }, enabled = strokes.isNotEmpty()) { Text("Clear") }
                }
            }
        },
        confirmButton = {
            if (drawing) TextButton(enabled = strokes.isNotEmpty(), onClick = {
                val bmp = renderSignature(strokes.toList(), ink, padSize)
                runCatching { file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                saved = bmp; onPlace(bmp)
            }) { Text("Save & place") }
            else TextButton(onClick = { saved?.let(onPlace) }) { Text("Place on page") }
        },
        dismissButton = {
            if (!drawing) TextButton(onClick = { drawing = true; strokes.clear() }) { Text("Draw new") }
            else TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Turns the drawn strokes into a sharp, transparent PNG-style bitmap, cropped to the signature. */
private fun renderSignature(strokes: List<List<Offset>>, color: Int, pad: IntSize): Bitmap {
    val all = strokes.flatten()
    val minX = all.minOf { it.x } - 8; val minY = all.minOf { it.y } - 8
    val maxX = all.maxOf { it.x } + 8; val maxY = all.maxOf { it.y } + 8
    val k = 3f
    val w = ((maxX - minX) * k).roundToInt().coerceIn(16, 3000); val h = ((maxY - minY) * k).roundToInt().coerceIn(16, 2000)
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = android.graphics.Canvas(bmp)
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = android.graphics.Paint.Style.STROKE; strokeWidth = 3.2f * k
        strokeCap = android.graphics.Paint.Cap.ROUND; strokeJoin = android.graphics.Paint.Join.ROUND
    }
    for (s in strokes) {
        val path = android.graphics.Path()
        s.forEachIndexed { i, p -> val x = (p.x - minX) * k; val y = (p.y - minY) * k; if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        c.drawPath(path, paint)
    }
    return bmp
}
