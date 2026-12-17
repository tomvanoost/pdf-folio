package app.pdffolio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer

/** Find in all PDFs: the text of every PDF in the library, read once and kept in the cache. */
object LibrarySearch {
    data class Hit(val page: Int, val snippet: String, val start: Int, val end: Int)
    data class Result(val file: File, val pages: Int, val hits: List<Hit>)

    private const val PAGE_BREAK = '\u000c'

    /** Lower case without accents, so "cafe" finds "Café". Keeps the length of the text. */
    fun fold(s: String): String = buildString(s.length) {
        for (ch in s) {
            val base = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD).firstOrNull() ?: ch
            append(base.lowercaseChar())
        }
    }

    private fun cacheFile(cacheDir: File, f: File): File {
        val key = "${f.absolutePath}:${f.lastModified()}:${f.length()}"
        val hash = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(cacheDir, "search").apply { mkdirs() }, "$hash.txt")
    }

    /** The PDF's text, one entry per page. */
    fun pages(cacheDir: File, f: File): List<String> {
        val c = cacheFile(cacheDir, f)
        if (c.exists()) return c.readText().split(PAGE_BREAK)
        val lines = PdfText.extract(f)
        val count = (lines.keys.maxOrNull() ?: -1) + 1
        val pages = (0 until count).map { p -> lines[p].orEmpty().joinToString(" ") { it.text }.replace(PAGE_BREAK, ' ') }
        runCatching { c.writeText(pages.joinToString(PAGE_BREAK.toString())) }
        return pages
    }

    fun find(pages: List<String>, query: String, max: Int = 50): List<Hit> {
        val q = fold(query.trim())
        if (q.isEmpty()) return emptyList()
        val out = mutableListOf<Hit>()
        pages.forEachIndexed { p, text ->
            val t = fold(text)
            var i = t.indexOf(q)
            while (i >= 0 && out.size < max) {
                val from = (i - 60).coerceAtLeast(0); val to = (i + q.length + 60).coerceAtMost(text.length)
                val lead = if (from > 0) "…" else ""
                out += Hit(p, lead + text.substring(from, to) + if (to < text.length) "…" else "", lead.length + i - from, lead.length + i - from + q.length)
                i = t.indexOf(q, i + q.length)
            }
        }
        return out
    }

    fun libraryPdfs(root: File): List<File> =
        root.walkTopDown().maxDepth(3).filter { it.isFile && it.extension.equals("pdf", true) }.sortedByDescending { it.lastModified() }.toList()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(prefs: Prefs, onBack: () -> Unit, onOpen: (File, Int) -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }
    val results = remember { mutableStateListOf<LibrarySearch.Result>() }
    var searched by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    LaunchedEffect(submitted) {
        results.clear(); searched = 0; total = 0
        if (submitted.isBlank()) return@LaunchedEffect
        val files = withContext(Dispatchers.IO) { LibrarySearch.libraryPdfs(prefs.rootFolder) }
        total = files.size
        for (f in files) {
            val r = withContext(Dispatchers.IO) {
                ensureActive()
                runCatching {
                    val pages = LibrarySearch.pages(ctx.cacheDir, f)
                    LibrarySearch.Result(f, pages.size, LibrarySearch.find(pages, submitted))
                }.getOrNull()
            }
            searched++
            if (r != null && r.hits.isNotEmpty()) results += r
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = {
                    TextField(
                        value = query, onValueChange = { query = it },
                        placeholder = { Text("Find in all PDFs") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { submitted = query.trim() }),
                        trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = ""; submitted = "" }) { Icon(Icons.Default.Close, "Clear") } },
                        colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surface, unfocusedContainerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    )
                },
                actions = { IconButton(onClick = { submitted = query.trim() }, enabled = query.isNotBlank()) { Icon(Icons.Default.Search, "Search") } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (submitted.isNotBlank()) {
                if (searched < total) LinearProgressIndicator(progress = { searched.toFloat() / total.coerceAtLeast(1) }, Modifier.fillMaxWidth())
                val hits = results.sumOf { it.hits.size }
                Text(
                    if (searched < total) "Searching $searched of $total PDFs… $hits found so far"
                    else if (hits == 0) "\"$submitted\" isn't in any of your $total PDFs"
                    else "$hits result${if (hits == 1) "" else "s"} in ${results.size} PDF${if (results.size == 1) "" else "s"}",
                    Modifier.padding(16.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text("Type a word or phrase and press search. The first search reads every PDF once, so it's quicker after that.",
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(results, key = { it.file.absolutePath }) { r ->
                    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.padding(vertical = 8.dp)) {
                            Row(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.PictureAsPdf, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(r.file.nameWithoutExtension, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text("${r.hits.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            r.hits.take(5).forEach { h ->
                                Column(Modifier.fillMaxWidth().clickable { onOpen(r.file, h.page) }.padding(horizontal = 14.dp, vertical = 6.dp)) {
                                    Text("Page ${h.page + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    Text(buildAnnotatedString {
                                        append(h.snippet.substring(0, h.start))
                                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, background = MaterialTheme.colorScheme.primaryContainer)) {
                                            append(h.snippet.substring(h.start, h.end))
                                        }
                                        append(h.snippet.substring(h.end))
                                    }, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (r.hits.size > 5) Text("and ${r.hits.size - 5} more", Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
