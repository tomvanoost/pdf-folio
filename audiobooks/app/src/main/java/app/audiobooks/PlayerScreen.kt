package app.audiobooks

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import kotlinx.coroutines.delay

@Composable
fun PlayerScreen(book: Book, controller: MediaController?, onBack: () -> Unit) {
    val context = LocalContext.current
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    // What the player is doing, read a few times a second.
    var loaded by remember { mutableStateOf(false) } // the player holds this book
    var playing by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    var index by remember { mutableIntStateOf(book.chapterIndex) }
    var position by remember { mutableLongStateOf(book.positionMs) }
    LaunchedEffect(controller, book.id) {
        while (true) {
            val c = controller
            val mine = c != null && PlaybackService.parse(c.currentMediaItem)?.first == book.id
            loaded = mine
            if (c != null && mine) {
                playing = c.isPlaying
                ended = c.playbackState == Player.STATE_ENDED
                index = c.currentMediaItemIndex
                position = c.currentPosition.coerceAtLeast(0)
            } else {
                val saved = Library.get(book.id) ?: book
                playing = false; ended = saved.finished
                index = saved.chapterIndex; position = saved.positionMs
            }
            delay(250)
        }
    }

    /** Puts this book in the player at its saved place (saving the place of any other book first). */
    fun ensureLoaded(c: MediaController) {
        if (PlaybackService.parse(c.currentMediaItem)?.first == book.id) return
        PlaybackService.parse(c.currentMediaItem)?.let { (otherId, otherIndex) ->
            Library.saveProgress(otherId, otherIndex, c.currentPosition, c.playbackState == Player.STATE_ENDED)
        }
        val saved = Library.get(book.id) ?: book
        val items = saved.chapters.indices.map { MediaItem.Builder().setMediaId(PlaybackService.mediaId(book.id, it)).build() }
        if (saved.finished) c.setMediaItems(items, 0, 0) else c.setMediaItems(items, saved.chapterIndex, saved.positionMs)
        c.prepare()
        loaded = true
    }

    fun seekBook(ms: Long) {
        val c = controller ?: return
        val (i, pos) = book.locate(ms)
        ensureLoaded(c)
        c.seekTo(i, pos)
        index = i; position = pos; ended = false
    }

    val total = book.totalMs
    val elapsed = if (ended) total else book.chapterStartMs(index) + position
    var dragging by remember { mutableStateOf<Float?>(null) }
    val fraction = dragging ?: if (total > 0) (elapsed.toFloat() / total).coerceIn(0f, 1f) else 0f
    val shownElapsed = dragging?.let { (it * total).toLong() } ?: elapsed
    val shownChapter = dragging?.let { book.locate((it * total).toLong()).first } ?: index.coerceIn(0, book.chapters.lastIndex)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.offset(x = (-12).dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
                }
            }
            // The cover takes whatever room is left, so the controls below always fit on screen.
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                val side = minOf(maxWidth, maxHeight, 360.dp)
                Cover(book, Modifier.size(side).clip(RoundedCornerShape(20.dp)), iconSize = (side.value / 3).toInt().coerceAtLeast(32))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                book.title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                book.chapters[shownChapter].title.let { t ->
                    val head = "Chapter ${shownChapter + 1} of ${book.chapters.size}"
                    if (t.equals("Chapter ${shownChapter + 1}", ignoreCase = true)) head else "$head · $t"
                },
                color = Color.White.copy(alpha = 0.65f), fontSize = 15.sp,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(24.dp))
            Slider(
                value = fraction,
                onValueChange = { dragging = it },
                onValueChangeFinished = { dragging?.let { seekBook((it * total).toLong()) }; dragging = null },
                enabled = controller != null && total > 0,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = Color.White.copy(alpha = 0.2f),
                    disabledThumbColor = MaterialTheme.colorScheme.primary,
                    disabledActiveTrackColor = MaterialTheme.colorScheme.primary,
                    disabledInactiveTrackColor = Color.White.copy(alpha = 0.2f),
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth()) {
                Text(formatDuration(shownElapsed), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                Text("-" + formatDuration((total - shownElapsed).coerceAtLeast(0)), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
            }
            Spacer(Modifier.height(24.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        val c = controller ?: return@IconButton
                        ensureLoaded(c)
                        val i = c.currentMediaItemIndex
                        if (i > 0) c.seekTo(i - 1, 0) else c.seekTo(0, 0)
                    },
                    enabled = controller != null,
                    modifier = Modifier.size(64.dp),
                ) { Icon(Icons.Filled.SkipPrevious, "Previous chapter", tint = Color.White, modifier = Modifier.size(44.dp)) }

                IconButton(
                    onClick = {
                        val c = controller ?: return@IconButton
                        if (Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        ensureLoaded(c)
                        when {
                            c.playbackState == Player.STATE_ENDED -> { c.seekTo(0, 0); c.play() }
                            c.isPlaying -> c.pause()
                            else -> c.play()
                        }
                    },
                    enabled = controller != null,
                    modifier = Modifier.size(88.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
                ) {
                    Icon(
                        if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (playing) "Pause" else "Play",
                        tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(52.dp),
                    )
                }

                IconButton(
                    onClick = {
                        val c = controller ?: return@IconButton
                        ensureLoaded(c)
                        if (c.hasNextMediaItem()) c.seekTo(c.currentMediaItemIndex + 1, 0)
                    },
                    enabled = controller != null && (!loaded || index < book.chapters.lastIndex),
                    modifier = Modifier.size(64.dp),
                ) { Icon(Icons.Filled.SkipNext, "Next chapter", tint = Color.White, modifier = Modifier.size(44.dp)) }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}
