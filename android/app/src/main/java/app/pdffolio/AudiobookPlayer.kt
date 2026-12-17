package app.pdffolio

import android.Manifest
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Where you are in an audiobook, and how long its chapters are; kept in small files in the book's folder. */
object AudiobookProgress {
    data class Place(val chapter: Int = 0, val positionMs: Long = 0, val finished: Boolean = false, val at: Long = 0) {
        val started get() = at > 0 && (chapter > 0 || positionMs > 0)
    }

    /** Bumped on every save, so screens that show progress can refresh. */
    var version by mutableIntStateOf(0)
        private set

    fun chapters(folder: File) = folder.listFiles { f -> f.name.endsWith(".mp3") }?.sortedBy { it.name }.orEmpty()

    fun place(folder: File): Place = runCatching {
        val o = JSONObject(File(folder, ".progress").readText())
        Place(o.optInt("chapter"), o.optLong("positionMs"), o.optBoolean("finished"), o.optLong("at"))
    }.getOrDefault(Place())

    @Synchronized
    fun save(folder: File, chapter: Int, positionMs: Long, finished: Boolean) {
        if (!folder.isDirectory) return
        val o = JSONObject().put("chapter", chapter).put("positionMs", positionMs.coerceAtLeast(0))
            .put("finished", finished).put("at", System.currentTimeMillis())
        runCatching { File(folder, ".progress").writeText(o.toString()) }
        Handler(Looper.getMainLooper()).post { version++ }
    }

    /** Chapter lengths in ms, measured once and remembered. */
    @Synchronized
    fun durations(folder: File): List<Long> {
        val files = chapters(folder)
        val cache = File(folder, ".durations")
        val known = runCatching {
            val o = JSONObject(cache.readText())
            files.map { f -> o.getLong(f.name) }
        }.getOrNull()
        if (known != null) return known
        val list = files.map { f ->
            runCatching {
                MediaMetadataRetriever().run {
                    try { setDataSource(f.absolutePath); extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L }
                    finally { release() }
                }
            }.getOrDefault(0L)
        }
        // only remember a finished book's lengths: chapters still being made would change
        if (File(folder, ".done").exists()) runCatching {
            val o = JSONObject(); files.forEachIndexed { i, f -> o.put(f.name, list[i]) }; cache.writeText(o.toString())
        }
        return list
    }

    /** A chapter's title from its file name: "03 - The Storm.mp3" is "The Storm". */
    fun chapterTitle(f: File) = f.nameWithoutExtension.replace(Regex("^\\d+\\s*-\\s*"), "").ifBlank { f.nameWithoutExtension }
}

/** Plays an audiobook's chapters one after another, also with the screen off, and keeps saving where you are. */
class AudiobookService : MediaSessionService() {
    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private val handler = Handler(Looper.getMainLooper())
    private var ticks = 0
    private val saver = object : Runnable {
        override fun run() {
            if (player.isPlaying && ticks++ % 5 == 0) save()
            // sleep timer
            val until = sleepUntil
            if (until != null && System.currentTimeMillis() >= until) { sleepUntil = null; player.pause() }
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.setPlaybackSpeed(speed(this))
        instance = this
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                save(); Widgets.refresh(this@AudiobookService)
                if (!isPlaying && player.playbackState == Player.STATE_ENDED) { sleepUntil = null; sleepEndOfChapter = false }
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // sleep timer "end of chapter": stop at the start of the next one
                if (sleepEndOfChapter && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    sleepEndOfChapter = false; player.pause(); player.seekTo(player.currentMediaItemIndex, 0)
                }
                save(); Widgets.refresh(this@AudiobookService)
            }
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) save() }
        })
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setId("audiobooks")
            .setSessionActivity(open)
            .setCallback(object : MediaSession.Callback {
                override fun onAddMediaItems(
                    mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(mediaItems.map { resolve(it) }.toMutableList())
            })
            .build()
        handler.post(saver)
    }

    private fun resolve(item: MediaItem): MediaItem {
        val (folder, index) = parse(item) ?: return item
        val file = AudiobookProgress.chapters(folder).getOrNull(index) ?: return item
        val cover = File(folder, ".cover.jpg").takeIf { it.exists() }
        return item.buildUpon()
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(AudiobookProgress.chapterTitle(file))
                    .setArtist(folder.name).setAlbumTitle(folder.name)
                    .setArtworkUri(cover?.let { Uri.fromFile(it) })
                    .build()
            ).build()
    }

    private fun save() {
        val (folder, index) = parse(player.currentMediaItem) ?: return
        AudiobookProgress.save(folder, index, player.currentPosition, player.playbackState == Player.STATE_ENDED)
        Widgets.refresh(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) { save(); stopSelf() }
    }

    override fun onDestroy() {
        instance = null; sleepUntil = null; sleepEndOfChapter = false
        handler.removeCallbacksAndMessages(null)
        save()
        session?.release(); player.release(); session = null
        super.onDestroy()
    }

    companion object {
        /** The running player, if any (same process as the screens). */
        internal var instance: AudiobookService? = null
            private set
        val isPlaying get() = instance?.player?.isPlaying == true
        val playingFolder get() = instance?.player?.currentMediaItem?.let { parse(it)?.first }

        /** Sleep timer: pause at this time (ms), or at the end of the current chapter. */
        var sleepUntil by mutableStateOf<Long?>(null)
        var sleepEndOfChapter by mutableStateOf(false)

        fun speed(ctx: Context) = ctx.getSharedPreferences("audiobooks", Context.MODE_PRIVATE).getFloat("speed", 1f)
        fun saveSpeed(ctx: Context, v: Float) = ctx.getSharedPreferences("audiobooks", Context.MODE_PRIVATE).edit().putFloat("speed", v).apply()

        fun mediaId(folder: File, index: Int) = "${folder.absolutePath}|$index"
        fun parse(item: MediaItem?): Pair<File, Int>? {
            val id = item?.mediaId ?: return null
            val cut = id.lastIndexOf('|').takeIf { it > 0 } ?: return null
            return File(id.substring(0, cut)) to (id.substring(cut + 1).toIntOrNull() ?: return null)
        }
    }
}

/** The PDF's first page as the audiobook's cover; saved in the folder so the notification can show it too. */
@Composable
private fun rememberCover(book: Audiobooks.Made, widthPx: Int): Bitmap? {
    val bmp by produceState<Bitmap?>(null, book.folder, book.source) {
        val src = book.source ?: return@produceState
        value = Thumbs.load(src, widthPx)?.also { b ->
            withContext(Dispatchers.IO) {
                val f = File(book.folder, ".cover.jpg")
                if (!f.exists()) runCatching { f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 85, it) } }
            }
        }
    }
    return bmp
}

@Composable
private fun BookCover(book: Audiobooks.Made, modifier: Modifier, widthPx: Int = 360, iconSize: Int = 44) {
    val bmp = rememberCover(book, widthPx)
    if (bmp != null) {
        Box(modifier.background(Color.White)) {
            Image(bmp.asImageBitmap(), null, contentScale = ContentScale.Crop, alignment = Alignment.TopCenter, modifier = Modifier.fillMaxSize())
        }
    } else {
        Box(modifier.background(Brush.linearGradient(listOf(Color(0xFF3A2A55), Color(0xFF1A1A24)))), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Headphones, null, tint = Color(0xFFFFB74D), modifier = Modifier.size(iconSize.dp))
        }
    }
}

fun formatTime(ms: Long): String {
    val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** The Audiobooks bar on the home screen, like Continue reading: every audiobook made from a PDF, with Play and Download. */
@Composable
fun AudiobookBar(prefs: Prefs, onPlay: (File) -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val running = Audiobooks.progress.keys.toSet()
    val books by produceState(emptyList<Audiobooks.Made>(), running, AudiobookProgress.version) {
        value = withContext(Dispatchers.IO) { Audiobooks.all(ctx, prefs.rootFolder) }
    }
    if (books.isEmpty()) return
    var saving by remember { mutableStateOf<File?>(null) }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Headphones, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text("Audiobooks", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("  · ${books.size}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(horizontal = 4.dp)) {
            items(books, key = { it.folder.absolutePath }) { book ->
                val making = Audiobooks.runningFor(book)
                val durations by produceState(emptyList<Long>(), book.folder, book.chapters.size) {
                    value = withContext(Dispatchers.IO) { AudiobookProgress.durations(book.folder) }
                }
                val place = remember(book.folder, AudiobookProgress.version) { AudiobookProgress.place(book.folder) }
                val total = durations.sum()
                val done = if (place.finished) total else durations.take(place.chapter).sum() + place.positionMs
                val onCard = MaterialTheme.colorScheme.onTertiaryContainer
                Row(
                    Modifier.width(290.dp).clip(RoundedCornerShape(18.dp))
                        .background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.secondaryContainer)))
                        .clickable { onPlay(book.folder) }.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BookCover(book, Modifier.width(54.dp).aspectRatio(0.72f).shadow(3.dp, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp)), widthPx = 240, iconSize = 22)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(book.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, color = onCard)
                        if ((place.started || place.finished) && total > 0) {
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(progress = { (done.toFloat() / total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)),
                                color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f), drawStopIndicator = {}, gapSize = 0.dp)
                        }
                        Text(
                            when {
                                making -> "Being made · ${((Audiobooks.progress[book.source?.absolutePath] ?: 0f) * 100).toInt()}%"
                                place.finished -> "Finished"
                                place.started && total > 0 -> "Chapter ${place.chapter + 1} of ${book.chapters.size} · ${formatTime((total - done).coerceAtLeast(0))} left"
                                else -> "${book.chapters.size} chapter${if (book.chapters.size == 1) "" else "s"}" + if (total > 0) " · ${formatTime(total)}" else ""
                            },
                            style = MaterialTheme.typography.labelSmall, color = onCard.copy(alpha = 0.8f), modifier = Modifier.padding(top = 4.dp),
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = {
                            saving = book.folder
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { runCatching { Audiobooks.downloadFolder(ctx, book.folder) } }
                                saving = null
                                Toast.makeText(ctx, r.fold({ "Saved to $it" }, { it.message ?: "Couldn't save the audiobook" }), Toast.LENGTH_LONG).show()
                            }
                        },
                        enabled = saving == null && !making,
                    ) {
                        if (saving == book.folder) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Default.Download, "Download", tint = onCard)
                    }
                    Icon(Icons.Default.PlayArrow, "Play", tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** Connects to the audiobook player while the screen is shown. */
@Composable
private fun rememberAudiobookController(): MediaController? {
    val ctx = LocalContext.current
    var controller by remember { mutableStateOf<MediaController?>(null) }
    DisposableEffect(Unit) {
        val f = MediaController.Builder(ctx, SessionToken(ctx, ComponentName(ctx, AudiobookService::class.java))).buildAsync()
        f.addListener({ controller = runCatching { f.get() }.getOrNull() }, ContextCompat.getMainExecutor(ctx))
        onDispose { controller = null; MediaController.releaseFuture(f) }
    }
    return controller
}

/** Black player screen: cover, play/pause, a bar for the whole book, and previous/next chapter. */
@Composable
fun AudiobookPlayerScreen(folder: File, prefs: Prefs, onBack: () -> Unit, controllerOverride: MediaController? = null, preview: Boolean = false,
                          onOpenPage: ((File, Int) -> Unit)? = null) {
    val ctx = LocalContext.current
    val controller = if (preview) controllerOverride else rememberAudiobookController()
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val book by produceState<Audiobooks.Made?>(null, folder) {
        value = withContext(Dispatchers.IO) { Audiobooks.all(ctx, prefs.rootFolder).firstOrNull { it.folder == folder } }
    }
    val durations by produceState(emptyList<Long>(), folder, book?.chapters?.size) {
        value = withContext(Dispatchers.IO) { AudiobookProgress.durations(folder) }
    }
    val chapters = book?.chapters ?: AudiobookProgress.chapters(folder)
    if (chapters.isEmpty()) { Box(Modifier.fillMaxSize().background(Color.Black)); return }

    var loaded by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    val saved0 = remember(folder) { AudiobookProgress.place(folder) }
    var index by remember { mutableIntStateOf(saved0.chapter) }
    var position by remember { mutableLongStateOf(saved0.positionMs) }
    LaunchedEffect(controller, folder) {
        while (true) {
            val c = controller
            val mine = c != null && AudiobookService.parse(c.currentMediaItem)?.first == folder
            loaded = mine
            if (c != null && mine) {
                playing = c.isPlaying; ended = c.playbackState == Player.STATE_ENDED
                index = c.currentMediaItemIndex; position = c.currentPosition.coerceAtLeast(0)
            } else {
                val p = AudiobookProgress.place(folder)
                playing = false; ended = p.finished; index = p.chapter; position = p.positionMs
            }
            delay(250)
        }
    }

    fun ensureLoaded(c: MediaController) {
        if (AudiobookService.parse(c.currentMediaItem)?.first == folder) return
        AudiobookService.parse(c.currentMediaItem)?.let { (other, i) ->
            AudiobookProgress.save(other, i, c.currentPosition, c.playbackState == Player.STATE_ENDED)
        }
        val p = AudiobookProgress.place(folder)
        val items = chapters.indices.map { MediaItem.Builder().setMediaId(AudiobookService.mediaId(folder, it)).build() }
        if (p.finished || p.chapter >= items.size) c.setMediaItems(items, 0, 0) else c.setMediaItems(items, p.chapter, p.positionMs)
        c.setPlaybackSpeed(AudiobookService.speed(ctx))
        c.prepare()
        loaded = true
    }

    val total = durations.sum()
    fun start(i: Int) = durations.take(i.coerceAtLeast(0)).sum()
    fun locate(ms: Long): Pair<Int, Long> {
        var rest = ms.coerceAtLeast(0)
        durations.forEachIndexed { i, d -> if (rest < d || i == durations.lastIndex) return i to rest.coerceAtMost(d); rest -= d }
        return 0 to 0L
    }
    val shownIndex = index.coerceIn(0, chapters.lastIndex)
    val elapsed = if (ended) total else start(shownIndex) + position
    var dragging by remember { mutableStateOf<Float?>(null) }
    val fraction = dragging ?: if (total > 0) (elapsed.toFloat() / total).coerceIn(0f, 1f) else 0f
    val shownElapsed = dragging?.let { (it * total).toLong() } ?: elapsed
    val shownChapter = dragging?.let { locate((it * total).toLong()).first } ?: shownIndex
    val accent = Color(0xFFFFB74D)

    // Read along: the PDF page being read, with the sentence you hear marked
    val abPrefs = remember { ctx.getSharedPreferences("audiobooks", Context.MODE_PRIVATE) }
    var readAlong by remember { mutableStateOf(abPrefs.getBoolean("readAlong", false)) }
    val source = book?.source
    val pdfLines by produceState<Map<Int, List<TextLine>>?>(null, source, readAlong) {
        if (readAlong && source != null && value == null) value = withContext(Dispatchers.IO) { PdfText.extract(source) }
    }
    val chapterFile = chapters[shownIndex]
    val cues by produceState<List<ReadAlong.Cue>?>(null, chapterFile, pdfLines, durations) {
        value = null
        value = withContext(Dispatchers.IO) {
            ReadAlong.load(chapterFile) ?: run {
                val lines = pdfLines
                if (lines != null && source != null && durations.size == chapters.size && File(folder, ".done").exists()) {
                    runCatching { ReadAlong.estimateBook(folder, chapters, durations, source, lines) }
                    ReadAlong.load(chapterFile)
                } else null
            }
        }
    }
    val cue = if (ended) null else cues?.let { ReadAlong.at(it, position) }
    var bookmarkDialog by remember { mutableStateOf(false) }
    var bookmarkList by remember { mutableStateOf(false) }
    var marksVersion by remember { mutableIntStateOf(0) }
    val marks = remember(folder, marksVersion) { AudiobookBookmarks.list(folder) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                IconButton(onClick = onBack, modifier = Modifier.offset(x = (-12).dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
                }
            }
            // The cover takes the room that is left, so the controls always fit on screen.
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                val h = minOf(maxHeight, 420.dp); val w = minOf(maxWidth, h * 0.78f)
                val b = book
                if (readAlong && source != null) ReadAlongPage(source, pdfLines, cue, onOpen = onOpenPage?.let { open -> { p: Int -> open(source, p) } })
                else if (b != null) BookCover(b, Modifier.size(w, w / 0.78f).clip(RoundedCornerShape(18.dp)), widthPx = 720, iconSize = 96)
            }
            Spacer(Modifier.height(8.dp))
            Text(folder.name, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            Text("Chapter ${shownChapter + 1} of ${chapters.size} · ${AudiobookProgress.chapterTitle(chapters[shownChapter])}",
                color = Color.White.copy(alpha = 0.65f), fontSize = 15.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(24.dp))
            Slider(
                value = fraction,
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    val c = controller; val d = dragging
                    if (c != null && d != null) { val (i, pos) = locate((d * total).toLong()); ensureLoaded(c); c.seekTo(i, pos); index = i; position = pos; ended = false }
                    dragging = null
                },
                enabled = controller != null && total > 0,
                colors = SliderDefaults.colors(
                    thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Color.White.copy(alpha = 0.2f),
                    disabledThumbColor = accent, disabledActiveTrackColor = accent, disabledInactiveTrackColor = Color.White.copy(alpha = 0.2f),
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth()) {
                Text(formatTime(shownElapsed), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                Text("-" + formatTime((total - shownElapsed).coerceAtLeast(0)), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
            }
            Spacer(Modifier.height(24.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = {
                    val c = controller ?: return@IconButton
                    ensureLoaded(c); c.seekTo((c.currentMediaItemIndex - 1).coerceAtLeast(0), 0)
                }, enabled = controller != null, modifier = Modifier.size(64.dp)) {
                    Icon(Icons.Default.SkipPrevious, "Previous chapter", tint = Color.White, modifier = Modifier.size(44.dp))
                }
                IconButton(
                    onClick = {
                        val c = controller ?: return@IconButton
                        if (Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        ensureLoaded(c)
                        when {
                            c.playbackState == Player.STATE_ENDED -> { c.seekTo(0, 0); c.play() }
                            c.isPlaying -> c.pause()
                            else -> c.play()
                        }
                    },
                    enabled = controller != null,
                    modifier = Modifier.size(88.dp).clip(CircleShape).background(accent),
                ) {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Pause" else "Play",
                        tint = Color(0xFF2A1800), modifier = Modifier.size(52.dp))
                }
                IconButton(onClick = {
                    val c = controller ?: return@IconButton
                    ensureLoaded(c); if (c.hasNextMediaItem()) c.seekTo(c.currentMediaItemIndex + 1, 0)
                }, enabled = controller != null && shownIndex < chapters.lastIndex, modifier = Modifier.size(64.dp)) {
                    Icon(Icons.Default.SkipNext, "Next chapter", tint = Color.White, modifier = Modifier.size(44.dp))
                }
            }
            Spacer(Modifier.height(12.dp))
            SpeedAndSleep(controller)
            Spacer(Modifier.height(8.dp))
            val chip = Color.White.copy(alpha = 0.12f)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton(onClick = { bookmarkDialog = true }, enabled = total > 0,
                    colors = ButtonDefaults.textButtonColors(containerColor = chip, contentColor = Color.White)) {
                    Icon(Icons.Default.BookmarkAdd, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Bookmark")
                }
                TextButton(onClick = { bookmarkList = true },
                    colors = ButtonDefaults.textButtonColors(containerColor = chip, contentColor = Color.White)) {
                    Icon(Icons.Default.Bookmarks, "Bookmarks", Modifier.size(18.dp))
                    if (marks.isNotEmpty()) { Spacer(Modifier.width(6.dp)); Text("${marks.size}") }
                }
                TextButton(
                    onClick = {
                        if (source == null) android.widget.Toast.makeText(ctx, "The PDF of this audiobook isn't on this phone", android.widget.Toast.LENGTH_SHORT).show()
                        else { readAlong = !readAlong; abPrefs.edit().putBoolean("readAlong", readAlong).apply() }
                    },
                    colors = ButtonDefaults.textButtonColors(containerColor = if (readAlong) accent else chip,
                        contentColor = if (readAlong) Color(0xFF2A1800) else Color.White),
                ) { Icon(Icons.Default.MenuBook, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Read along", maxLines = 1, softWrap = false) }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (bookmarkDialog) {
        val at = shownIndex to position
        var note by remember { mutableStateOf(cue?.text?.take(120) ?: "") }
        AlertDialog(
            onDismissRequest = { bookmarkDialog = false },
            title = { Text("Bookmark") },
            text = {
                Column {
                    Text("Chapter ${at.first + 1} · ${formatTime(at.second)}", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(note, { note = it }, label = { Text("Note (optional)") }, maxLines = 4, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    AudiobookBookmarks.add(folder, AudiobookBookmarks.Mark(at.first, at.second, note.trim(), System.currentTimeMillis()))
                    marksVersion++; bookmarkDialog = false
                    android.widget.Toast.makeText(ctx, "Bookmark saved", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { bookmarkDialog = false }) { Text("Cancel") } },
        )
    }
    if (bookmarkList) {
        AlertDialog(
            onDismissRequest = { bookmarkList = false },
            title = { Text("Bookmarks") },
            text = {
                if (marks.isEmpty()) Text("No bookmarks yet. Tap Bookmark while listening to save the spot.")
                else androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(marks.size) { i ->
                        val m = marks[i]
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable {
                                val c = controller
                                if (c != null) { ensureLoaded(c); c.seekTo(m.chapter.coerceIn(0, chapters.lastIndex), m.positionMs); index = m.chapter; position = m.positionMs; ended = false }
                                else AudiobookProgress.save(folder, m.chapter, m.positionMs, false)
                                bookmarkList = false
                            }.padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Bookmark, null, tint = accent, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(m.note.ifBlank { chapters.getOrNull(m.chapter)?.let { AudiobookProgress.chapterTitle(it) } ?: "Bookmark" },
                                    maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                Text("Chapter ${m.chapter + 1} · ${formatTime(m.positionMs)}", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { AudiobookBookmarks.remove(folder, m); marksVersion++ }) {
                                Icon(Icons.Default.Delete, "Delete bookmark")
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { bookmarkList = false }) { Text("Close") } },
        )
    }
}

/** The PDF page being read, fitted in the space of the cover, with the sentence you hear marked. Tap to open the PDF there. */
@Composable
private fun ReadAlongPage(pdf: File, lines: Map<Int, List<TextLine>>?, cue: ReadAlong.Cue?, onOpen: ((Int) -> Unit)?) {
    val doc by produceState<PdfDoc?>(null, pdf) { value = withContext(Dispatchers.IO) { runCatching { PdfDoc.open(pdf) }.getOrNull() } }
    DisposableEffect(doc) { val d = doc; onDispose { runCatching { d?.close() } } }
    var lastPage by remember(pdf) { mutableIntStateOf(0) }
    if (cue != null) lastPage = cue.page
    val page = lastPage
    val rects = remember(cue, lines) {
        if (cue == null || lines == null) emptyList() else ReadAlong.linesFor(lines[cue.page].orEmpty(), cue.text).map { it.rect }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        val d = doc
        Box(Modifier.weight(1f).fillMaxWidth().then(if (onOpen != null) Modifier.clickable { onOpen(page) } else Modifier), contentAlignment = Alignment.Center) {
            when {
                d == null || lines == null -> CircularProgressIndicator(color = Color.White)
                page < d.pageCount -> PageImage(d, page, Modifier.fillMaxSize(), marks = rects, quality = 2f)
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            when { cue != null -> cue.text; lines == null -> "Opening the PDF…"; else -> "Press play to read along" },
            color = Color.White.copy(alpha = 0.9f), fontSize = 15.sp, textAlign = TextAlign.Center,
            maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
        )
    }
}

private val SPEEDS = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
private fun speedLabel(v: Float) = (if (v % 1f == 0f) v.toInt().toString() else v.toString()) + "×"

/** Playback speed and sleep timer, under the play button. */
@Composable
private fun SpeedAndSleep(controller: MediaController?) {
    val ctx = LocalContext.current
    var speed by remember { mutableFloatStateOf(AudiobookService.speed(ctx)) }
    var speedMenu by remember { mutableStateOf(false) }
    var sleepMenu by remember { mutableStateOf(false) }
    // tick once a second so the sleep countdown moves
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val until = AudiobookService.sleepUntil
    val sleepLabel = when {
        AudiobookService.sleepEndOfChapter -> "End of chapter"
        until != null && until > now -> formatTime(until - now)
        else -> "Sleep timer"
    }
    val chip = Color.White.copy(alpha = 0.12f)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        Box {
            TextButton(onClick = { speedMenu = true }, colors = ButtonDefaults.textButtonColors(containerColor = chip, contentColor = Color.White)) {
                Icon(Icons.Default.Speed, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                Text(speedLabel(speed))
            }
            DropdownMenu(speedMenu, { speedMenu = false }) {
                SPEEDS.forEach { v ->
                    DropdownMenuItem({ Text(speedLabel(v)) }, {
                        speed = v; speedMenu = false
                        AudiobookService.saveSpeed(ctx, v); controller?.setPlaybackSpeed(v)
                    }, leadingIcon = { RadioButton(v == speed, null) })
                }
            }
        }
        Box {
            val on = AudiobookService.sleepEndOfChapter || (until != null && until > now)
            TextButton(onClick = { sleepMenu = true }, colors = ButtonDefaults.textButtonColors(
                containerColor = if (on) Color(0xFFFFB74D) else chip, contentColor = if (on) Color(0xFF2A1800) else Color.White)) {
                Icon(Icons.Default.Bedtime, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(sleepLabel)
            }
            DropdownMenu(sleepMenu, { sleepMenu = false }) {
                listOf(15, 30, 45, 60).forEach { m ->
                    DropdownMenuItem({ Text("$m minutes") }, {
                        sleepMenu = false; AudiobookService.sleepEndOfChapter = false
                        AudiobookService.sleepUntil = System.currentTimeMillis() + m * 60_000L
                    })
                }
                DropdownMenuItem({ Text("End of chapter") }, { sleepMenu = false; AudiobookService.sleepUntil = null; AudiobookService.sleepEndOfChapter = true })
                if (on) DropdownMenuItem({ Text("Turn off") }, { sleepMenu = false; AudiobookService.sleepUntil = null; AudiobookService.sleepEndOfChapter = false })
            }
        }
    }
}
