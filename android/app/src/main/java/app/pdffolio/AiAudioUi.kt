package app.pdffolio

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** Hands-free conversation about the open PDF. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TalkSheet(file: File, prefs: Prefs, language: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val talk = remember(file) { TalkToPdf(ctx, prefs, file, language) }
    DisposableEffect(talk) { onDispose { talk.shutdown() } }
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) talk.start() else talk.error = "Allow the microphone to talk to your PDF."
    }
    fun begin() {
        if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) talk.start()
        else mic.launch(android.Manifest.permission.RECORD_AUDIO)
    }
    LaunchedEffect(talk) { begin() } // starts listening right away: hands-free
    ModalBottomSheet(onDismissRequest = { talk.stop(); onDismiss() }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text("Talk to this PDF", style = MaterialTheme.typography.titleLarge)
            Text("Ask anything out loud. The answer is spoken, then it listens again, so you can keep your hands free. Say \"stop\" to end.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val list = rememberLazyListState()
            LaunchedEffect(talk.turns.size) { if (talk.turns.isNotEmpty()) list.animateScrollToItem(talk.turns.lastIndex) }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).padding(vertical = 12.dp), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(talk.turns.size) { i ->
                    val (you, text) = talk.turns[i]
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (you) Arrangement.End else Arrangement.Start) {
                        Text(text, Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp))
                            .background(if (you) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant).padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (talk.heard.isNotBlank()) Text("“${talk.heard}”", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            talk.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp)) }
            val pulse by rememberInfiniteTransition(label = "mic").animateFloat(1f, 1.15f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "pulse")
            Column(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val st = talk.state
                FilledIconButton(
                    onClick = { when (st) { TalkToPdf.State.IDLE -> begin(); TalkToPdf.State.SPEAKING -> talk.interrupt(); else -> talk.stop() } },
                    modifier = Modifier.size(76.dp).scale(if (st == TalkToPdf.State.LISTENING) pulse else 1f), shape = CircleShape,
                ) {
                    Icon(when (st) { TalkToPdf.State.IDLE -> Icons.Default.Mic; TalkToPdf.State.LISTENING -> Icons.Default.Mic
                        TalkToPdf.State.THINKING -> Icons.Default.HourglassTop; TalkToPdf.State.SPEAKING -> Icons.Default.RecordVoiceOver }, null, Modifier.size(34.dp))
                }
                Text(when (st) {
                    TalkToPdf.State.IDLE -> "Tap to talk"; TalkToPdf.State.LISTENING -> "Listening…"
                    TalkToPdf.State.THINKING -> "Thinking…"; TalkToPdf.State.SPEAKING -> "Speaking · tap to interrupt"
                }, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                if (st != TalkToPdf.State.IDLE) TextButton(onClick = { talk.stop() }) { Text("Stop") }
            }
        }
    }
}

internal fun shareAudio(ctx: android.content.Context, f: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "app.pdffolio.files", f)
        val i = Intent(Intent.ACTION_SEND).apply { type = "audio/mp4"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        ctx.startActivity(Intent.createChooser(i, "Share ${f.nameWithoutExtension}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** Make an audiobook of a PDF (one MP3 per chapter) and download it as a zip. */
@Composable
fun AudiobookDialog(file: File, prefs: Prefs, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val path = file.absolutePath
    val running = Audiobooks.running(file)
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(running) { refresh++ }
    val chapters = remember(running, refresh) { Audiobooks.chapters(ctx, file) }
    val done = remember(running, refresh) { Audiobooks.isDone(ctx, file) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun mb(b: Long) = "%.1f MB".format(java.util.Locale.US, b / 1_000_000.0)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Headphones, null) },
        title = { Text(when { running -> "Making the audiobook"; done -> "Audiobook ready"; else -> "Make audiobook" }) },
        text = {
            Column {
                when {
                    running -> {
                        val p = Audiobooks.progress[path] ?: 0f
                        Text("${(p * 100).toInt()}% · ${Audiobooks.status[path].orEmpty()}")
                        LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                        Text("Long books take a while. It keeps going in the background (see the notification) and continues where it stopped.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    done -> {
                        Text("${chapters.size} chapters · ${mb(chapters.sumOf { it.length() })} · one MP3 per chapter", fontWeight = FontWeight.Bold)
                        LazyColumn(Modifier.heightIn(max = 220.dp).padding(vertical = 8.dp)) {
                            items(chapters.size) { i -> Text(chapters[i].nameWithoutExtension, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp)) }
                        }
                        Text("Download saves a zip with a folder of the MP3s in your phone's Downloads.", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    else -> {
                        Text("Reads the whole PDF with a free natural voice and makes one MP3 per chapter, so you can listen anywhere, also in other apps or the car.",
                            style = MaterialTheme.typography.bodySmall)
                        if (chapters.isNotEmpty()) Text("${chapters.size} chapters were already made; it continues from there.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp))
                    }
                }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                saved?.let { Text("Saved to $it", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
                (failed ?: Audiobooks.errors[path])?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            when {
                running -> TextButton(onClick = onDismiss) { Text("OK") }
                done -> TextButton(enabled = !saving, onClick = {
                    saving = true; failed = null
                    scope.launch {
                        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { Audiobooks.download(ctx, file) } }
                        saving = false; r.onSuccess { saved = it }.onFailure { failed = it.message }
                    }
                }) { Icon(Icons.Default.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Download") }
                else -> TextButton(onClick = {
                    if (android.os.Build.VERSION.SDK_INT >= 33) notify.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    Audiobooks.start(ctx, prefs, file)
                }) { Text(if (chapters.isEmpty()) "Make audiobook" else "Continue") }
            }
        },
        dismissButton = {
            when {
                running -> TextButton(onClick = { Audiobooks.cancel(ctx, file) }) { Text("Stop") }
                done -> Row {
                    TextButton(enabled = !saving, onClick = {
                        saving = true
                        scope.launch {
                            val z = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { Audiobooks.zip(ctx, file) } }
                            saving = false
                            z.onSuccess { f -> runCatching {
                                val uri = FileProvider.getUriForFile(ctx, "app.pdffolio.files", f)
                                ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, "Share audiobook"))
                            } }.onFailure { failed = it.message }
                        }
                    }) { Text("Share") }
                    TextButton(onClick = { Audiobooks.delete(ctx, file); refresh++ }) { Text("Delete") }
                }
                else -> TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
