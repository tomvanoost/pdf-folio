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

/** Make, play and share a two-host podcast about a PDF. */
@Composable
fun PodcastDialog(file: File, prefs: Prefs, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val path = file.absolutePath
    val running = Podcasts.running(file)
    val audio = Podcasts.fileFor(ctx, file)
    var ready by remember { mutableStateOf(audio.exists()) }
    LaunchedEffect(running) { ready = audio.exists() }
    var player by remember { mutableStateOf<android.media.MediaPlayer?>(null) }
    var playing by remember { mutableStateOf(false) }
    var pos by remember { mutableIntStateOf(0) }
    var dur by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) { onDispose { player?.release() } }
    LaunchedEffect(playing) { while (playing) { pos = player?.currentPosition ?: 0; delay(300) } }
    fun toggle() {
        val p = player ?: android.media.MediaPlayer().also { mp ->
            runCatching { mp.setDataSource(audio.absolutePath); mp.prepare(); dur = mp.duration; mp.setOnCompletionListener { playing = false; pos = 0 } }
            player = mp
        }
        if (p.isPlaying) { p.pause(); playing = false } else { runCatching { p.start(); playing = true } }
    }
    fun mmss(ms: Int) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Podcasts, null) },
        title = { Text(if (running) "Making the podcast" else "Podcast") },
        text = {
            Column {
                when {
                    running -> {
                        val p = Podcasts.progress[path] ?: 0f
                        Text("${(p * 100).toInt()}% · ${Podcasts.status[path].orEmpty()}")
                        LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                        Text("This takes a few minutes. You can keep using the app.", style = MaterialTheme.typography.bodySmall)
                    }
                    ready -> {
                        Text(audio.nameWithoutExtension, fontWeight = FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FilledIconButton(onClick = { toggle() }) { Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Pause" else "Play") }
                            Slider(if (dur > 0) pos.toFloat() / dur else 0f, { f -> player?.seekTo((f * dur).toInt()); pos = (f * dur).toInt() }, Modifier.weight(1f).padding(horizontal = 8.dp))
                        }
                        if (dur > 0) Text("${mmss(pos)} / ${mmss(dur)}", style = MaterialTheme.typography.labelSmall)
                        Text("Saved in the app; Share sends the M4A file.", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                    }
                    else -> Text("One tap turns this PDF into a podcast episode: two hosts talk about what's in it, with free natural voices. " +
                        "Gemini writes the script; the voices are made on your phone. Takes a few minutes.", style = MaterialTheme.typography.bodySmall)
                }
                Podcasts.errors[path]?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            when {
                running -> TextButton(onClick = onDismiss) { Text("OK") }
                ready -> TextButton(onClick = { shareAudio(ctx, audio) }) { Icon(Icons.Default.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Share") }
                else -> TextButton(onClick = { Podcasts.start(ctx, prefs, file) }, enabled = prefs.aiKey.isNotBlank()) { Text("Make podcast") }
            }
        },
        dismissButton = {
            when {
                running -> TextButton(onClick = { Podcasts.cancel(file) }) { Text("Stop") }
                ready -> TextButton(onClick = { player?.release(); player = null; playing = false; Podcasts.start(ctx, prefs, file) }) { Text("Make new") }
                else -> TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

internal fun shareAudio(ctx: android.content.Context, f: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "app.pdffolio.files", f)
        val i = Intent(Intent.ACTION_SEND).apply { type = "audio/mp4"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        ctx.startActivity(Intent.createChooser(i, "Share ${f.nameWithoutExtension}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
