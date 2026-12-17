package app.audiobooks

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(books: List<Book>, onOpen: (Book) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf<String?>(null) }
    var toDelete by remember { mutableStateOf<Book?>(null) }

    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { Library.import(context, uri) { name -> importing = name } }
            }
            importing = null
            result.onSuccess { Toast.makeText(context, "Added \"${it.title}\"", Toast.LENGTH_SHORT).show() }
                .onFailure {
                    val msg = (it as? Library.ImportException)?.message ?: "Could not read this ZIP file"
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
        }
    }

    val continueList = books.filter { it.started && !it.finished }.sortedByDescending { it.lastPlayedAt }
    val library = books.sortedByDescending { it.addedAt }

    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            contentPadding = PaddingValues(20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Headphones, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("AudioBooks", fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Button(
                    onClick = { pickZip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Icon(Icons.Filled.Upload, null)
                    Spacer(Modifier.width(10.dp))
                    Text("Upload AudioBook", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("Continue listening") }
            item(span = { GridItemSpan(maxLineSpan) }) {
                if (continueList.isEmpty()) {
                    Hint("Books you start will show up here, so you can pick up where you left off.")
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(continueList, key = { it.id }) { ContinueCard(it) { onOpen(it) } }
                    }
                }
            }

            item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("AudioBooks") }
            if (library.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Hint("No audiobooks yet. Tap Upload AudioBook and pick a ZIP file with MP3s in it.")
                }
            }
            items(library, key = { it.id }) { book ->
                Column(
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .combinedClickable(onClick = { onOpen(book) }, onLongClick = { toDelete = book })
                ) {
                    Cover(book, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)))
                    Spacer(Modifier.height(8.dp))
                    Text(book.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${book.chapters.size} chapter${if (book.chapters.size == 1) "" else "s"} · ${formatDuration(book.totalMs)}",
                        fontSize = 13.sp, color = Color.White.copy(alpha = 0.6f),
                    )
                    if (book.started || book.finished) {
                        Spacer(Modifier.height(6.dp))
                        BookProgress(book)
                    }
                }
            }
        }
    }

    importing?.let { name ->
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text("Adding audiobook") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(28.dp))
                    Spacer(Modifier.width(16.dp))
                    Text(if (name.isEmpty()) "Opening the ZIP file…" else name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            },
        )
    }

    toDelete?.let { book ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete \"${book.title}\"?") },
            text = { Text("This removes the audiobook and your progress from this phone.") },
            confirmButton = { TextButton(onClick = { Library.delete(book.id); toDelete = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))

@Composable
private fun Hint(text: String) = Text(text, color = Color.White.copy(alpha = 0.55f), fontSize = 14.sp)

@Composable
private fun ContinueCard(book: Book, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.width(280.dp),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(book, Modifier.size(72.dp).clip(RoundedCornerShape(10.dp)))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(book.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "Chapter ${book.chapterIndex + 1} of ${book.chapters.size}",
                    fontSize = 13.sp, color = Color.White.copy(alpha = 0.6f),
                )
                Spacer(Modifier.height(8.dp))
                BookProgress(book)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${formatDuration((book.totalMs - book.elapsedMs).coerceAtLeast(0))} left",
                    fontSize = 12.sp, color = Color.White.copy(alpha = 0.6f),
                )
            }
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Filled.PlayArrow, "Play", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
        }
    }
}

@Composable
private fun BookProgress(book: Book) {
    val f = if (book.totalMs > 0) (book.elapsedMs.toFloat() / book.totalMs).coerceIn(0f, 1f) else 0f
    LinearProgressIndicator(
        progress = { f },
        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
        trackColor = Color.White.copy(alpha = 0.15f),
        drawStopIndicator = {},
        gapSize = 0.dp,
    )
}

/** The book's cover art, or a headphones picture when it has none. */
@Composable
fun Cover(book: Book, modifier: Modifier = Modifier, iconSize: Int = 48) {
    val file = Library.coverFile(book)
    val bitmap by produceState<ImageBitmap?>(null, file?.path) {
        value = file?.let { f ->
            withContext(Dispatchers.IO) {
                runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.path, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 800) sample *= 2
                    BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
                }.getOrNull()
            }
        }
    }
    val b = bitmap
    if (b != null) {
        Image(b, null, contentScale = ContentScale.Crop, modifier = modifier)
    } else {
        Box(
            modifier.background(Brush.linearGradient(listOf(Color(0xFF3A2A55), Color(0xFF1A1A24)))),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Headphones, null, tint = Color(0xFFFFB74D), modifier = Modifier.size(iconSize.dp))
        }
    }
}

fun formatDuration(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}
