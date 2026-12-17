package app.pdffolio

import android.content.res.Configuration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/** A request to show a page (a new object each time, so asking for the same page twice still works). */
class Jump(val page: Int)

/** Colours for reading: paper as it is, warm sepia, or dark night mode. */
val LocalReadingTheme = compositionLocalOf { ReadingTheme.NORMAL }

private fun themeFilter(t: ReadingTheme): ColorFilter? = when (t) {
    ReadingTheme.NORMAL -> null
    ReadingTheme.SEPIA -> ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
        0.98f, 0f, 0f, 0f, 0f,
        0f, 0.93f, 0f, 0f, 0f,
        0f, 0f, 0.82f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    )))
    ReadingTheme.NIGHT -> ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
        -0.80f, 0f, 0f, 0f, 222f,
        0f, -0.80f, 0f, 0f, 222f,
        0f, 0f, -0.80f, 0f, 226f,
        0f, 0f, 0f, 1f, 0f,
    )))
}

private enum class ViewerSheet { CONTENTS, BOOKMARKS, PAGES, VOICE }

/** One search hit: page and the area of the words (PDF points). */
data class SearchHit(val page: Int, val rect: androidx.compose.ui.geometry.Rect, val snippet: String)

fun searchLines(lines: Map<Int, List<TextLine>>, query: String): List<SearchHit> {
    val q = query.trim()
    if (q.length < 2) return emptyList()
    val out = mutableListOf<SearchHit>()
    for ((p, ls) in lines.toSortedMap()) for (l in ls.sortedWith(compareBy({ it.top }, { it.left }))) {
        val t = l.text
        var i = t.indexOf(q, ignoreCase = true)
        while (i >= 0) {
            val w = (l.right - l.left) / t.length.coerceAtLeast(1)
            val r = androidx.compose.ui.geometry.Rect(l.left + w * i - 1, l.top, l.left + w * (i + q.length) + 1, l.bottom)
            out += SearchHit(p, r, t)
            if (out.size >= 2000) return out
            i = t.indexOf(q, i + q.length, ignoreCase = true)
        }
    }
    return out
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerScreen(file: File, prefs: Prefs, onBack: () -> Unit, onEdit: () -> Unit, onOpenOther: (File) -> Unit = {}, ocrFolder: File? = null, startPage: Int? = null) {
    val docState by produceState<Result<PdfDoc>?>(null, file.absolutePath, file.lastModified()) {
        value = withContext(Dispatchers.IO) { runCatching { PdfDoc.open(file) } }
    }
    val doc = docState?.getOrNull()
    DisposableEffect(doc) { onDispose { doc?.close() } }
    // keep the screen on while reading
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(Unit) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
    LaunchedEffect(file.absolutePath) { prefs.markOpened(file) }

    var showBars by remember { mutableStateOf(true) }
    // Reopen at the page you were last reading
    var currentPage by rememberSaveable(file.absolutePath) { mutableIntStateOf(startPage ?: prefs.progress(file)?.first ?: 0) }
    LaunchedEffect(doc, currentPage) {
        val d = doc ?: return@LaunchedEffect
        if (currentPage >= d.pageCount) currentPage = d.pageCount - 1
        prefs.saveProgress(file, currentPage.coerceAtLeast(0), d.pageCount)
    }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val mode = prefs.viewMode
    val twoUp = mode == ViewMode.DOUBLE || (mode == ViewMode.AUTO && landscape)
    var jump by remember { mutableStateOf<Jump?>(null) }
    fun goTo(p: Int) { jump = Jump(p.coerceIn(0, (doc?.pageCount ?: 1) - 1)) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var ocrAsk by remember { mutableStateOf(false) }
    var ocrBusy by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<ViewerSheet?>(null) }
    var goToAsk by remember { mutableStateOf(false) }
    var voiceDl by remember { mutableStateOf(false) }
    if (voiceDl) VoiceDownloadDialog(file, prefs, onDismiss = { voiceDl = false })
    var talking by remember { mutableStateOf(false) }
    var audiobook by remember { mutableStateOf(false) }
    var collaborate by remember { mutableStateOf(false) }
    val uploadToGoogle = rememberUploadToGoogle(prefs)
    if (collaborate) CollaborateDialog(file, prefs, onDismiss = { collaborate = false })
    if (audiobook) AudiobookDialog(file, prefs, onDismiss = { audiobook = false })
    val scope = rememberCoroutineScope()
    fun toast(m: String) = android.widget.Toast.makeText(ctx, m, android.widget.Toast.LENGTH_LONG).show()

    if (ocrAsk) AlertDialog(
        onDismissRequest = { ocrAsk = false },
        icon = { Icon(Icons.Default.DocumentScanner, null) },
        title = { Text("Recognize text?") },
        text = { Text("For scanned PDFs and photos of pages. Nutrient reads the text online (Dutch and English) and makes a copy you can search, edit and have read aloud. Your original stays as it is.\n\nOn the free Nutrient plan the copy gets a red \"For Evaluation Purposes Only\" label.") },
        confirmButton = {
            TextButton(onClick = {
                ocrAsk = false; ocrBusy = true
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        runCatching {
                            val dir = (ocrFolder ?: file.parentFile)!!
                            val out = FileOps.uniqueFile(dir, file.nameWithoutExtension + " (OCR)")
                            Nutrient.ocr(file, out); out
                        }
                    }
                    ocrBusy = false
                    res.onSuccess { onOpenOther(it) }.onFailure { toast(it.message ?: "OCR failed") }
                }
            }) { Text("Recognize") }
        },
        dismissButton = { TextButton(onClick = { ocrAsk = false }) { Text("Cancel") } },
    )
    if (ocrBusy) AlertDialog(onDismissRequest = {}, confirmButton = {}, text = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(28.dp)); Spacer(Modifier.width(16.dp)); Text("Recognizing text…")
        }
    })
    if (goToAsk && doc != null) {
        var v by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { goToAsk = false },
            title = { Text("Go to page") },
            text = {
                OutlinedTextField(v, { v = it.filter(Char::isDigit).take(5) }, singleLine = true,
                    label = { Text("Page (1–${doc.pageCount})") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
            },
            confirmButton = { TextButton(onClick = { v.toIntOrNull()?.let { goTo(it - 1) }; goToAsk = false }, enabled = v.isNotEmpty()) { Text("Go") } },
            dismissButton = { TextButton(onClick = { goToAsk = false }) { Text("Cancel") } },
        )
    }

    // --- the text of the PDF, found in the background the first time it's needed (read aloud, search, chapters) ---
    var lines by remember { mutableStateOf<Map<Int, List<TextLine>>?>(null) }
    var wantText by remember { mutableStateOf(false) }
    LaunchedEffect(wantText) {
        if (wantText && lines == null) lines = withContext(Dispatchers.IO) { PdfText.extract(file) }
    }
    val structure = remember(lines) { lines?.let { DocStructure.analyze(it) } }
    val outline by produceState(emptyList<Chapter>(), file.absolutePath) { value = withContext(Dispatchers.IO) { PdfText.outline(file) } }
    val language = remember(lines) { lines?.let { l -> DocStructure.language(l.values.flatten().take(400).joinToString(" ") { it.text }) } ?: "en" }

    // --- read aloud ---
    val reader = remember(doc, structure) {
        val d = doc ?: return@remember null
        val st = structure ?: return@remember null
        ReadAloud(ctx, prefs, { p -> st.pages[p].orEmpty() }, d.pageCount, language, file)
    }
    DisposableEffect(reader) { onDispose { reader?.shutdown() } }
    reader?.onPageChange = { p -> if (p != currentPage) goTo(p) }
    var startReading by remember { mutableStateOf(false) }
    LaunchedEffect(startReading, reader) {
        if (!startReading || reader == null) return@LaunchedEffect
        startReading = false
        if (structure?.pages?.values?.all { it.isEmpty() } != false) toast("This PDF has no readable text (it may be scanned images). Try ⋮ → Recognize text (OCR).")
        else reader.start(currentPage)
    }
    reader?.error?.let { e -> LaunchedEffect(e) { toast(e); reader.error = null } }

    // --- search ---
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val hits = remember(lines, query) { lines?.let { searchLines(it, query) }.orEmpty() }
    var hitIdx by remember { mutableIntStateOf(0) }
    LaunchedEffect(hits) {
        hitIdx = hits.indexOfFirst { it.page >= currentPage }.coerceAtLeast(0)
        hits.getOrNull(hitIdx)?.let { if (it.page != currentPage) goTo(it.page) }
    }
    val marks: (Int) -> List<androidx.compose.ui.geometry.Rect> = { p -> if (searching) hits.filter { it.page == p }.map { it.rect } else emptyList() }
    val activeMark = if (searching) hits.getOrNull(hitIdx)?.rect else null

    val bookmarks = remember(prefs.bookmarkVersion, file) { prefs.bookmarks(file) }
    val theme = prefs.readingTheme
    val bg = when (theme) { ReadingTheme.NIGHT -> Color(0xFF121212); ReadingTheme.SEPIA -> Color(0xFF4A3F33); else -> Color(0xFF303030) }

    CompositionLocalProvider(LocalReadingTheme provides theme) {
    Box(Modifier.fillMaxSize().background(bg)) {
        when {
            docState == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            doc != null && doc.pageCount == 0 -> Text("This PDF has no pages.", Modifier.align(Alignment.Center), color = Color.White)
            doc == null -> Text(
                "Can't open this PDF.\n${docState?.exceptionOrNull()?.message ?: ""}",
                Modifier.align(Alignment.Center).padding(32.dp), color = Color.White,
            )
            mode == ViewMode.SCROLL -> ScrollView(doc, currentPage, jump, { currentPage = it }, { showBars = !showBars }, marks, activeMark)
            else -> PagedView(doc, twoUp, currentPage, jump, { currentPage = it }, { showBars = !showBars }, marks, activeMark)
        }

        AnimatedVisibility(showBars || searching, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
            if (searching) SearchBar(
                query = query, onQuery = { query = it; if (lines == null) wantText = true },
                loading = lines == null && wantText, count = hits.size, index = hitIdx,
                onPrev = { if (hits.isNotEmpty()) { hitIdx = (hitIdx - 1 + hits.size) % hits.size; goTo(hits[hitIdx].page) } },
                onNext = { if (hits.isNotEmpty()) { hitIdx = (hitIdx + 1) % hits.size; goTo(hits[hitIdx].page) } },
                onClose = { searching = false; query = "" },
            ) else TopAppBar(
                title = { Text(file.nameWithoutExtension, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { searching = true; wantText = true }) { Icon(Icons.Default.Search, "Search") }
                    IconButton(onClick = { prefs.toggleBookmark(file, currentPage) }) {
                        Icon(if (currentPage in bookmarks) Icons.Default.Bookmark else Icons.Default.BookmarkBorder, "Bookmark this page",
                            tint = if (currentPage in bookmarks) MaterialTheme.colorScheme.primary else LocalContentColor.current)
                    }
                    IconButton(onClick = {
                        when {
                            reader?.active == true -> reader.stop()
                            else -> { wantText = true; startReading = true }
                        }
                    }) {
                        if (startReading && reader == null) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        else Icon(if (reader?.active == true) Icons.Default.VoiceOverOff else Icons.Default.RecordVoiceOver, "Read aloud")
                    }
                    IconButton(onClick = { reader?.stop(); onEdit() }) { Icon(Icons.Default.Edit, "Edit") }
                    Box {
                        var more by remember { mutableStateOf(false) }
                        IconButton(onClick = { more = true }) { Icon(Icons.Default.MoreVert, "More") }
                        DropdownMenu(more, { more = false }) {
                            DropdownMenuItem({ Text("Contents") }, { more = false; wantText = true; sheet = ViewerSheet.CONTENTS },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.List, null) })
                            DropdownMenuItem({ Text("Bookmarks (${bookmarks.size})") }, { more = false; sheet = ViewerSheet.BOOKMARKS },
                                leadingIcon = { Icon(Icons.Default.Bookmarks, null) })
                            DropdownMenuItem({ Text("All pages") }, { more = false; sheet = ViewerSheet.PAGES },
                                leadingIcon = { Icon(Icons.Default.GridView, null) })
                            DropdownMenuItem({ Text("Go to page…") }, { more = false; goToAsk = true },
                                leadingIcon = { Icon(Icons.Default.Pin, null) })
                            DropdownMenuItem({ Text("Talk to this PDF") }, { more = false; wantText = true; reader?.let { if (it.active) it.pause() }; talking = true },
                                leadingIcon = { Icon(Icons.Default.Mic, null) })
                            DropdownMenuItem({ Text(if (Audiobooks.running(file)) "Audiobook (${((Audiobooks.progress[file.absolutePath] ?: 0f) * 100).toInt()}%)" else "Make audiobook (MP3)") },
                                { more = false; audiobook = true }, leadingIcon = { Icon(Icons.Default.LibraryMusic, null) })
                            DropdownMenuItem({ Text("Voice & speed") }, { more = false; wantText = true; sheet = ViewerSheet.VOICE },
                                leadingIcon = { Icon(Icons.Default.GraphicEq, null) })
                            DropdownMenuItem({ Text(if (VoiceDownloads.running(file)) "Voice download (${((VoiceDownloads.progress[file.absolutePath] ?: 0f) * 100).toInt()}%)" else "Download voice for this PDF") },
                                { more = false; voiceDl = true }, leadingIcon = { Icon(Icons.Default.Headphones, null) })
                            HorizontalDivider()
                            MenuHeader("Colours")
                            ReadingTheme.entries.forEach { t ->
                                DropdownMenuItem({ Text(t.label) }, { prefs.readingTheme = t; more = false },
                                    leadingIcon = { RadioButton(t == theme, null) })
                            }
                            HorizontalDivider()
                            MenuHeader("Page view")
                            ViewMode.entries.forEach { m ->
                                DropdownMenuItem({ Text(m.label) }, { prefs.viewMode = m; more = false },
                                    leadingIcon = { RadioButton(m == mode, null) })
                            }
                            HorizontalDivider()
                            DropdownMenuItem({ Text("Share") }, { more = false; share(ctx, file) },
                                leadingIcon = { Icon(Icons.Default.Share, null) })
                            DropdownMenuItem({ Text(if (GoogleDrive.isUploaded(file)) "Uploaded to Google Account ✓" else "Upload to Google Account") },
                                { more = false; uploadToGoogle(file) }, leadingIcon = { Icon(Icons.Default.CloudUpload, null) })
                            DropdownMenuItem({ Text("Collaborate") }, { more = false; collaborate = true },
                                leadingIcon = { Icon(Icons.Default.GroupAdd, null) })
                            if (Nutrient.available) DropdownMenuItem(
                                text = { Text("Recognize text (OCR)") },
                                leadingIcon = { Icon(Icons.Default.DocumentScanner, null) },
                                onClick = { more = false; ocrAsk = true },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
            )
        }
        if (reader != null && reader.active) {
            ReadingBar(reader, prefs, Modifier.align(Alignment.BottomCenter), onVoice = { sheet = ViewerSheet.VOICE })
        } else if (doc != null && !searching) AnimatedVisibility(showBars, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
            PageScrubber(doc.pageCount, currentPage, twoUp && mode != ViewMode.SCROLL, onGo = { goTo(it) })
        }
    }
    }

    val current = remember(currentPage, outline, structure) {
        (outline.ifEmpty { structure?.chapters.orEmpty() }).lastOrNull { it.page <= currentPage }
    }
    if (talking) TalkSheet(file, prefs, language, onDismiss = { talking = false })
    when (sheet) {
        null -> {}
        ViewerSheet.VOICE -> VoiceSheet(reader, prefs, language, currentPage, onDismiss = { sheet = null })
        else -> NavigateSheet(
            initial = sheet!!, doc = doc, outline = outline, chapters = structure?.chapters, loading = lines == null,
            bookmarks = bookmarks, currentPage = currentPage, currentChapter = current,
            snippet = { p -> structure?.pages?.get(p)?.firstOrNull()?.text?.take(80) },
            onGo = { goTo(it); sheet = null }, onRemoveBookmark = { prefs.toggleBookmark(file, it) },
            onDismiss = { sheet = null },
        )
    }
}

@Composable
private fun MenuHeader(text: String) = Text(text, Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchBar(query: String, onQuery: (String) -> Unit, loading: Boolean, count: Int, index: Int,
                      onPrev: () -> Unit, onNext: () -> Unit, onClose: () -> Unit) {
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface, shadowElevation = 4.dp) {
        Row(Modifier.statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close search") }
            TextField(
                query, onQuery, Modifier.weight(1f).focusRequester(focus), singleLine = true,
                placeholder = { Text("Search in this PDF") },
                colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { onNext() }),
            )
            when {
                loading -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                query.length >= 2 -> Text(if (count == 0) "No results" else "${index + 1} of $count",
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onPrev, enabled = count > 0) { Icon(Icons.Default.KeyboardArrowUp, "Previous result") }
            IconButton(onClick = onNext, enabled = count > 0) { Icon(Icons.Default.KeyboardArrowDown, "Next result") }
        }
    }
}

/** Page number and a slider to move quickly through the document. */
@Composable
private fun PageScrubber(n: Int, current: Int, twoUp: Boolean, onGo: (Int) -> Unit) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val shown = drag?.roundToInt() ?: current
    val label = if (twoUp) {
        val first = shown - shown % 2
        if (first + 1 < n) "Pages ${first + 1}–${first + 2} of $n" else "Page ${first + 1} of $n"
    } else "Page ${shown + 1} of $n"
    Surface(
        Modifier.padding(12.dp).navigationBarsPadding().widthIn(max = 560.dp),
        shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f), shadowElevation = 4.dp,
    ) {
        Row(Modifier.padding(start = 18.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            if (n > 1) Slider(
                value = drag ?: current.toFloat(), onValueChange = { drag = it },
                onValueChangeFinished = { drag?.let { onGo(it.roundToInt()) }; drag = null },
                valueRange = 0f..(n - 1).toFloat(), modifier = Modifier.weight(1f).padding(start = 12.dp),
            ) else Spacer(Modifier.height(48.dp))
        }
    }
}

/** Controls while reading aloud: what is being read, previous/next sentence, pause, speed and voice. */
@Composable
private fun ReadingBar(reader: ReadAloud, prefs: Prefs, modifier: Modifier, onVoice: () -> Unit) {
    Surface(
        modifier.navigationBarsPadding().padding(12.dp).widthIn(max = 600.dp),
        shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.primaryContainer, shadowElevation = 8.dp,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(
                listOfNotNull("Page ${reader.page + 1}", reader.chapter?.take(60)).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (reader.loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
            Text(
                reader.sentence.ifBlank { "…" }, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.padding(top = 2.dp),
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                AssistChip(onClick = onVoice, label = { Text(String.format(java.util.Locale.US, "%.2f×", prefs.ttsRate).replace("0×", "×").replace(".0×", "×")) },
                    leadingIcon = { Icon(Icons.Default.GraphicEq, null, Modifier.size(18.dp)) })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { reader.skip(false) }) { Icon(Icons.Default.FastRewind, "Previous sentence") }
                    FilledIconButton(onClick = { if (reader.paused) reader.resume() else reader.pause() }) {
                        Icon(if (reader.paused) Icons.Default.PlayArrow else Icons.Default.Pause, if (reader.paused) "Resume" else "Pause")
                    }
                    IconButton(onClick = { reader.skip(true) }) { Icon(Icons.Default.FastForward, "Next sentence") }
                }
                IconButton(onClick = { reader.stop() }) { Icon(Icons.Default.Stop, "Stop") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceSheet(reader: ReadAloud?, prefs: Prefs, language: String, currentPage: Int, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text("Voice & speed", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))
            var rate by remember { mutableFloatStateOf(prefs.ttsRate) }
            Text(String.format(java.util.Locale.US, "Speed  %.2f×", rate), style = MaterialTheme.typography.labelLarge)
            Slider(rate, { rate = (it * 20).roundToInt() / 20f }, valueRange = 0.5f..2f, steps = 29,
                onValueChangeFinished = { if (reader != null) reader.setRate(rate) else prefs.ttsRate = rate })
            var ai by remember { mutableStateOf(prefs.ttsMode == "ai") }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(ai, { ai = true }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Natural voices") }
                SegmentedButton(!ai, { ai = false; reader?.usePhoneVoices() ?: run { prefs.ttsMode = "phone" } }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Phone voices") }
            }
            Spacer(Modifier.height(8.dp))
            if (ai) {
                Text("Free natural voices, made on your phone: no account, no limits, and offline once downloaded. Each voice is about 60 MB; the first one also brings the voice engine (about 70 MB more, once). Use Wi-Fi. Tap ▶ to hear one.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!NeuralTts.hasLanguage(language)) Text("There is no free natural voice in ${java.util.Locale(language).displayLanguage} yet, so this book is read with the phone's voice.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
                val dl = reader?.downloadProgress
                if (dl != null) Column(Modifier.padding(top = 6.dp)) {
                    Text("Downloading the voice (once)… ${(dl * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    LinearProgressIndicator(progress = { dl }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                } else if (reader?.loading == true) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
                @Suppress("UNUSED_VARIABLE") val bump = prefs.freeVoiceVersion // refresh the selection when a voice is picked
                val list = NeuralTts.voices.sortedBy { it.lang != language }
                androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(list.size) { i ->
                        val v = list[i]
                        val current = reader?.aiVoiceNow() ?: prefs.freeVoice(language)
                        val selected = prefs.ttsMode == "ai" && current == v.id
                        fun pick() { if (reader != null) reader.chooseAiVoice(v.id, currentPage) else { prefs.setFreeVoice(v.id); prefs.ttsMode = "ai" } }
                        val onPhone = NeuralTts.isInstalled(ctx, v.id)
                        ListItem(
                            headlineContent = { Text(v.label) },
                            supportingContent = { Text(v.style + (if (v.id == NeuralTts.defaultFor(v.lang)) " · recommended" else "") +
                                (NeuralTts.installing[v.id]?.let { " · downloading ${(it * 100).roundToInt()}%" } ?: if (onPhone) " · on phone" else " · tap to download")) },
                            leadingContent = { RadioButton(selected, { pick() }) },
                            trailingContent = { IconButton(onClick = { reader?.previewAi(v.id) }, enabled = reader != null) { Icon(Icons.Default.PlayCircle, "Hear ${v.label}") } },
                            modifier = Modifier.clickable { pick() },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            } else {
                var pitch by remember { mutableFloatStateOf(prefs.ttsPitch) }
                Text(String.format(java.util.Locale.US, "Pitch  %.2f", pitch), style = MaterialTheme.typography.labelLarge)
                Slider(pitch, { pitch = (it * 20).roundToInt() / 20f }, valueRange = 0.7f..1.3f, steps = 11,
                    onValueChangeFinished = { if (reader != null) reader.setPitch(pitch) else prefs.ttsPitch = pitch })
                val engines = reader?.engines.orEmpty()
                if (engines.size > 1) {
                    Text("Speech engine", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        engines.forEach { e ->
                            val on = prefs.ttsEngine == e.name || (prefs.ttsEngine.isBlank() && e == engines.first())
                            FilterChip(on, { reader?.chooseEngine(e.name) }, label = { Text(e.label) })
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("This book looks ${java.util.Locale(language).displayLanguage}.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        runCatching {
                            ctx.startActivity(android.content.Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }) { Icon(Icons.Default.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Get more voices") }
                }
                val voices = reader?.voices.orEmpty()
                if (reader == null) Text("Loading voices…", Modifier.padding(vertical = 16.dp))
                else if (voices.isEmpty()) Text("No voices found. Tap \"Get more voices\" to install some.", Modifier.padding(vertical = 16.dp))
                else androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(voices.size) { i ->
                        val v = voices[i]
                        val selected = prefs.ttsMode != "ai" && reader.voice?.name == v.name
                        ListItem(
                            headlineContent = { Text(ReadAloud.label(v), maxLines = 2) },
                            leadingContent = { RadioButton(selected, { reader.chooseVoice(v) }) },
                            supportingContent = if (!reader.installed(v)) ({ Text("Downloads automatically when you pick it", color = MaterialTheme.colorScheme.primary) }) else null,
                            trailingContent = { IconButton(onClick = { reader.preview(v) }) { Icon(Icons.Default.PlayCircle, "Hear this voice") } },
                            modifier = Modifier.clickable { reader.chooseVoice(v) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NavigateSheet(
    initial: ViewerSheet, doc: PdfDoc?, outline: List<Chapter>, chapters: List<Chapter>?, loading: Boolean,
    bookmarks: List<Int>, currentPage: Int, currentChapter: Chapter?, snippet: (Int) -> String?,
    onGo: (Int) -> Unit, onRemoveBookmark: (Int) -> Unit, onDismiss: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(when (initial) { ViewerSheet.BOOKMARKS -> 1; ViewerSheet.PAGES -> 2; else -> 0 }) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.85f)) {
            PrimaryTabRow(selectedTabIndex = tab) {
                listOf("Contents", "Bookmarks", "Pages").forEachIndexed { i, t -> Tab(tab == i, { tab = i }, text = { Text(t) }) }
            }
            when (tab) {
                0 -> {
                    val list = outline.ifEmpty { chapters.orEmpty() }
                    when {
                        list.isEmpty() && outline.isEmpty() && loading -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                            Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp)); Text("Finding chapters…") }
                        }
                        list.isEmpty() -> SheetEmpty("No chapters found in this PDF.")
                        else -> androidx.compose.foundation.lazy.LazyColumn {
                            if (outline.isEmpty()) item {
                                Text("Chapters found from the titles in the text", Modifier.padding(16.dp, 8.dp),
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
                            }
                            items(list.size) { i ->
                                val c = list[i]
                                val here = c == currentChapter
                                ListItem(
                                    headlineContent = { Text(c.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        fontWeight = if (c.level == 0 || here) androidx.compose.ui.text.font.FontWeight.SemiBold else null) },
                                    trailingContent = { Text("${c.page + 1}", style = MaterialTheme.typography.labelLarge) },
                                    modifier = Modifier.clickable { onGo(c.page) }.padding(start = (c.level * 16).dp),
                                    colors = ListItemDefaults.colors(containerColor = if (here) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent),
                                )
                            }
                        }
                    }
                }
                1 -> if (bookmarks.isEmpty()) SheetEmpty("No bookmarks yet. Tap the bookmark icon at the top to bookmark a page.")
                else androidx.compose.foundation.lazy.LazyColumn {
                    items(bookmarks.size) { i ->
                        val p = bookmarks[i]
                        ListItem(
                            headlineContent = { Text("Page ${p + 1}") },
                            supportingContent = snippet(p)?.let { s -> { Text(s, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                            leadingContent = { Icon(Icons.Default.Bookmark, null, tint = MaterialTheme.colorScheme.primary) },
                            trailingContent = { IconButton(onClick = { onRemoveBookmark(p) }) { Icon(Icons.Default.Close, "Remove bookmark") } },
                            modifier = Modifier.clickable { onGo(p) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
                else -> if (doc != null) {
                    val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState(initialFirstVisibleItemIndex = currentPage)
                    androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                        columns = androidx.compose.foundation.lazy.grid.GridCells.Adaptive(100.dp), state = grid,
                        contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(doc.pageCount) { p ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable { onGo(p) }) {
                                Box(Modifier.fillMaxWidth().aspectRatio(0.72f)
                                    .then(if (p == currentPage) Modifier.background(MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp)).padding(3.dp) else Modifier)) {
                                    PageImage(doc, p, Modifier.fillMaxSize(), quality = 0.6f)
                                    if (p in bookmarks) Icon(Icons.Default.Bookmark, null, Modifier.align(Alignment.TopEnd).size(20.dp), tint = MaterialTheme.colorScheme.primary)
                                }
                                Text("${p + 1}", style = MaterialTheme.typography.labelMedium,
                                    color = if (p == currentPage) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetEmpty(text: String) = Text(text, Modifier.fillMaxWidth().padding(32.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Swipe left for the next page, right for the previous one. One or two pages per screen. */
@Composable
private fun PagedView(doc: PdfDoc, twoUp: Boolean, currentPage: Int, jump: Jump?, onPage: (Int) -> Unit, onTap: () -> Unit,
                      marks: (Int) -> List<Rect> = { emptyList() }, active: Rect? = null) {
    val n = doc.pageCount
    val spreads = remember(n, twoUp) {
        if (twoUp) (0 until n step 2).map { listOfNotNull(it, (it + 1).takeIf { p -> p < n }) }
        else (0 until n).map { listOf(it) }
    }
    key(twoUp) {
        val initial = spreads.indexOfFirst { currentPage in it }.coerceAtLeast(0)
        val pager = rememberPagerState(initialPage = initial) { spreads.size }
        var zoomed by remember { mutableStateOf(false) }
        LaunchedEffect(pager.currentPage) { spreads.getOrNull(pager.currentPage)?.let { onPage(it.first()) }; zoomed = false }
        LaunchedEffect(jump) {
            val j = jump?.page ?: return@LaunchedEffect
            val idx = spreads.indexOfFirst { j in it }
            if (idx >= 0 && idx != pager.currentPage) pager.animateScrollToPage(idx)
        }
        HorizontalPager(
            state = pager, modifier = Modifier.fillMaxSize(),
            userScrollEnabled = !zoomed, beyondViewportPageCount = 1, key = { spreads[it].first() },
        ) { idx ->
            ZoomBox(onTap = onTap, onZoom = { zoomed = it }) {
                Row(
                    Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 8.dp).systemBarsPadding(),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
                ) {
                    spreads[idx].forEach { p ->
                        PageImage(doc, p, Modifier.weight(1f, fill = false).padding(horizontal = 2.dp), marks = marks(p), active = active)
                    }
                }
            }
        }
    }
}

@Composable
private fun ScrollView(doc: PdfDoc, currentPage: Int, jump: Jump?, onPage: (Int) -> Unit, onTap: () -> Unit,
                       marks: (Int) -> List<Rect> = { emptyList() }, active: Rect? = null) {
    val list = rememberLazyListState(initialFirstVisibleItemIndex = currentPage)
    LaunchedEffect(list.firstVisibleItemIndex) { onPage(list.firstVisibleItemIndex) }
    LaunchedEffect(jump) { jump?.page?.let { if (it != list.firstVisibleItemIndex) list.animateScrollToItem(it) } }
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) },
        contentPadding = WindowInsets.systemBars.asPaddingValues(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(doc.pageCount) { p ->
            PageImage(doc, p, Modifier.fillMaxWidth().padding(horizontal = 8.dp), fitHeight = false, marks = marks(p), active = active)
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
/** Pinch to zoom, drag to pan when zoomed, double-tap to toggle zoom, single tap to show/hide bars. */
@Composable
private fun ZoomBox(onTap: () -> Unit, onZoom: (Boolean) -> Unit, content: @Composable () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun clamp(o: Offset, s: Float): Offset {
        val mx = (s - 1) * size.width / 2f
        val my = (s - 1) * size.height / 2f
        return Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
    }
    val state = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = clamp(offset + pan * scale, scale)
        onZoom(scale > 1.02f)
    }
    Box(
        Modifier.fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { tap ->
                        if (scale > 1.02f) { scale = 1f; offset = Offset.Zero; onZoom(false) }
                        else {
                            scale = 2.5f
                            val c = Offset(size.width / 2f, size.height / 2f)
                            offset = clamp((c - tap) * 1.5f, scale); onZoom(true)
                        }
                    },
                )
            }
            .transformable(state, canPan = { scale > 1.02f })
            .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** Renders one page, sized to fit the space it gets. */
@Composable
fun PageImage(doc: PdfDoc, index: Int, modifier: Modifier = Modifier, fitHeight: Boolean = true,
              marks: List<Rect> = emptyList(), active: Rect? = null, quality: Float = 1.6f) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val ps = doc.pageSizes[index]
        val density = LocalDensity.current
        val maxW = constraints.maxWidth.toFloat()
        val maxH = if (fitHeight && constraints.hasBoundedHeight) constraints.maxHeight.toFloat() else Float.MAX_VALUE
        val s = min(maxW / ps.width, maxH / ps.height)
        val wPx = (ps.width * s).coerceAtLeast(1f)
        val hPx = (ps.height * s).coerceAtLeast(1f)
        val renderW = (wPx * quality).roundToInt().coerceIn(32, 2600)
        val bmp by produceState<android.graphics.Bitmap?>(null, doc, index, renderW) { value = doc.render(index, renderW) }
        Box(
            Modifier.size(with(density) { wPx.toDp() }, with(density) { hPx.toDp() })
                .shadow(4.dp).background(when (LocalReadingTheme.current) { ReadingTheme.NIGHT -> Color(0xFF1C1C1C); ReadingTheme.SEPIA -> Color(0xFFF9EED8); else -> Color.White }),
            contentAlignment = Alignment.Center,
        ) {
            val b = bmp
            if (b != null) Image(b.asImageBitmap(), "Page ${index + 1}", Modifier.fillMaxSize(), colorFilter = themeFilter(LocalReadingTheme.current))
            else CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
            // search results on this page
            if (marks.isNotEmpty()) androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val k = size.width / ps.width
                for (r in marks) {
                    val on = r == active
                    drawRect(if (on) Color(0xFFFF9800) else Color(0xFFFFEB3B), Offset(r.left * k, r.top * k),
                        androidx.compose.ui.geometry.Size(r.width * k, r.height * k), alpha = if (on) 0.55f else 0.4f)
                }
            }
        }
    }
}

