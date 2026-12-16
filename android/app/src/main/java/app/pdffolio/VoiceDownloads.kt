package app.pdffolio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.ui.unit.dp

/**
 * "Download voice": downloads a free natural voice (once) and makes its audio for a whole PDF in the background,
 * so reading it never waits, also offline.
 * Keeps running while you use the rest of the app (and with the screen off), with a progress notification.
 */
object VoiceDownloads {
    /** Progress (0..1) of the downloads running now, by PDF path. */
    val progress = mutableStateMapOf<String, Float>()
    /** Short status per PDF ("Waiting for Google…"), by PDF path. */
    val status = mutableStateMapOf<String, String>()
    private val jobs = HashMap<String, Job>()
    /** Why the last download of a PDF stopped, by PDF path. */
    val lastError = mutableStateMapOf<String, String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun running(f: File) = progress.containsKey(f.absolutePath)

    fun start(ctx: Context, prefs: Prefs, file: File, voice: String) {
        val app = ctx.applicationContext
        val path = file.absolutePath
        if (jobs[path]?.isActive == true) return
        lastError.remove(path)
        progress[path] = 0f; status[path] = "Reading the text…"
        prefs.setBookVoice(file, voice)
        jobs[path] = scope.launch {
            try {
                if (!NeuralTts.isInstalled(app, voice)) {
                    status[path] = "Downloading the voice (once)…"
                    NeuralTts.install(app, voice) { f -> progress[path] = f * 0.2f; VoiceDownloadService.update(app) }
                }
                val lines = PdfText.extract(file)
                val pages = DocStructure.analyze(lines).pages
                val says = pages.toSortedMap().values.flatMap { buildSpeechParts(it, true).filterIsInstance<Say>() }.distinct()
                if (says.isEmpty()) { status[path] = "No readable text"; delay(2500); return@launch }
                val done = java.util.concurrent.atomic.AtomicInteger(says.count { NeuralTts.has(app, it.text, voice, it.heading) })
                progress[path] = 0.2f + 0.8f * done.get() / says.size
                status[path] = "Making the audio"
                for (say in says.filter { !NeuralTts.has(app, it.text, voice, it.heading) }) {
                    kotlinx.coroutines.yield()
                    NeuralTts.speak(app, say.text, voice, say.heading, keep = true)
                    progress[path] = 0.2f + 0.8f * done.incrementAndGet() / says.size
                    VoiceDownloadService.update(app)
                }
                status[path] = "Voice downloaded"
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                status[path] = "Stopped"; lastError[path] = e.message ?: "The voice download stopped"
            } finally {
                progress.remove(path); jobs.remove(path)
                VoiceDownloadService.update(app)
            }
        }
        VoiceDownloadService.start(app)
    }

    fun cancel(ctx: Context, file: File) {
        jobs.remove(file.absolutePath)?.cancel()
        progress.remove(file.absolutePath); status.remove(file.absolutePath)
        VoiceDownloadService.update(ctx.applicationContext)
    }

    /** Space used by downloaded voices. */
    fun usedBytes(ctx: Context) = (NeuralTts.keptDir(ctx).listFiles()?.sumOf { it.length() } ?: 0L) + NeuralTts.installedBytes(ctx)
}

/** Keeps voice downloads going in the background, showing a progress notification. */
class VoiceDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = build(this)
        runCatching {
            ServiceCompat.startForeground(this, ID, n,
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        }
        if (!busy()) stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        private const val ID = 4711
        private const val CHANNEL = "voice"
        /** Voice downloads and audiobooks being made. */
        private fun busy() = VoiceDownloads.progress.isNotEmpty() || Audiobooks.progress.isNotEmpty()

        fun start(ctx: Context) {
            runCatching {
                val i = Intent(ctx, VoiceDownloadService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            }
        }

        fun update(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (!busy()) {
                runCatching { ctx.stopService(Intent(ctx, VoiceDownloadService::class.java)) }
                nm.cancel(ID)
            } else runCatching { nm.notify(ID, build(ctx)) }
        }

        private fun build(ctx: Context): Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26 && nm?.getNotificationChannel(CHANNEL) == null)
                nm?.createNotificationChannel(NotificationChannel(CHANNEL, "Voice downloads", NotificationManager.IMPORTANCE_LOW))
            val books = Audiobooks.progress.entries.toList()
            val entries = VoiceDownloads.progress.entries.toList() + books
            val p = if (entries.isEmpty()) 1f else entries.map { it.value }.average().toFloat()
            val title = when {
                entries.size == 1 && books.isNotEmpty() -> "Making audiobook: " + File(books[0].key).nameWithoutExtension
                entries.size == 1 -> "Downloading voice: " + File(entries[0].key).nameWithoutExtension
                else -> "Making audio for ${entries.size} PDFs"
            }
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText("${(p * 100).toInt()}% · " + (entries.firstOrNull()?.let { VoiceDownloads.status[it.key] ?: Audiobooks.status[it.key] } ?: ""))
                .setProgress(100, (p * 100).toInt(), false)
                .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
                .setContentIntent(open)
                .build()
        }
    }
}

/** Compresses speech (16-bit mono WAV) to AAC in an .m4a file, with Android's own encoder. */
object AudioEncode {
    fun wavToM4a(wav: File, out: File): Boolean {
        val bytes = wav.readBytes()
        if (bytes.size < 44 || String(bytes, 0, 4) != "RIFF") return false
        val hdr = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val channels = hdr.getShort(22).toInt()
        val rate = hdr.getInt(24)
        // find the "data" chunk
        var pos = 12; var dataStart = -1; var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4); val len = hdr.getInt(pos + 4)
            if (id == "data") { dataStart = pos + 8; dataLen = minOf(len, bytes.size - pos - 8); break }
            pos += 8 + len + (len and 1)
        }
        if (dataStart < 0) return false
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 40000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var track = -1; var muxing = false
            var offset = dataStart; val end = dataStart + dataLen
            var inputDone = false; var outputDone = false
            val bytesPerSec = rate * 2 * channels
            while (!outputDone) {
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        buf.clear()
                        val n = minOf(buf.remaining(), end - offset, 8192)
                        val ptsUs = (offset - dataStart).toLong() * 1_000_000L / bytesPerSec
                        if (n <= 0) { codec.queueInputBuffer(ii, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { buf.put(bytes, offset, n); codec.queueInputBuffer(ii, 0, n, ptsUs, 0); offset += n }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = muxer.addTrack(codec.outputFormat); muxer.start(); muxing = true }
                    oi >= 0 -> {
                        val ob = codec.getOutputBuffer(oi)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxing) { ob.position(info.offset); ob.limit(info.offset + info.size); muxer.writeSampleData(track, ob, info) }
                        codec.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            return muxing && out.length() > 0
        } finally {
            runCatching { codec.stop() }; runCatching { codec.release() }
            runCatching { muxer.stop() }; runCatching { muxer.release() }
        }
    }
}


/** Pick a free voice and download it for the whole PDF. */
@androidx.compose.runtime.Composable
fun VoiceDownloadDialog(file: File, prefs: Prefs, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var voice by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(prefs.bookVoice(file) ?: prefs.freeVoice("nl") ?: NeuralTts.DEFAULT_VOICE) }
    var lang by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    androidx.compose.runtime.LaunchedEffect(file) {
        // the book's language: its voices are listed first and its recommended voice is picked
        val l = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { DocStructure.language(PdfText.extract(file).values.flatten().take(400).joinToString(" ") { it.text }) }.getOrNull() }
        lang = l
        if (l != null && prefs.bookVoice(file) == null) prefs.freeVoice(l)?.let { voice = it }
    }
    val notify = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    val running = VoiceDownloads.running(file)
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        icon = { androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Default.Headphones, null) },
        title = { androidx.compose.material3.Text(if (running) "Downloading voice" else "Download voice") },
        text = {
            androidx.compose.foundation.layout.Column {
                if (running) {
                    val p = VoiceDownloads.progress[file.absolutePath] ?: 0f
                    androidx.compose.material3.Text("${(p * 100).toInt()}% · ${VoiceDownloads.status[file.absolutePath].orEmpty()}")
                    androidx.compose.material3.LinearProgressIndicator(progress = { p }, modifier = androidx.compose.ui.Modifier.fillMaxWidth().padding(vertical = 8.dp))
                    androidx.compose.material3.Text("You can keep using the app; it carries on in the background.",
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                } else {
                    VoiceDownloads.lastError[file.absolutePath]?.let { msg ->
                        androidx.compose.material3.Text(msg, color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                            style = androidx.compose.material3.MaterialTheme.typography.bodySmall, modifier = androidx.compose.ui.Modifier.padding(bottom = 8.dp))
                    }
                    androidx.compose.material3.Text("Pick a free voice. Its audio is made for the whole PDF, so reading aloud starts at once and works offline. " +
                        "The first time, the voice is downloaded (about 60 MB, plus about 70 MB for the voice engine with your first voice). Long books take a while; it keeps going in the background.",
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    androidx.compose.foundation.lazy.LazyColumn(androidx.compose.ui.Modifier.heightIn(max = 320.dp).padding(top = 8.dp)) {
                        val list = NeuralTts.voices.sortedBy { it.lang != lang }
                        items(list.size) { i ->
                            val v = list[i]
                            androidx.compose.foundation.layout.Row(
                                androidx.compose.ui.Modifier.fillMaxWidth().clickable { voice = v.id }.padding(vertical = 2.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            ) {
                                androidx.compose.material3.RadioButton(voice == v.id, { voice = v.id })
                                androidx.compose.material3.Text(v.label, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                                androidx.compose.material3.Text("  " + v.style + (if (v.id == NeuralTts.defaultFor(v.lang)) " · recommended" else "") +
                                    if (NeuralTts.isInstalled(ctx, v.id)) " · on phone" else "",
                                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (running) androidx.compose.material3.TextButton(onClick = onDismiss) { androidx.compose.material3.Text("OK") }
            else androidx.compose.material3.TextButton(onClick = {
                if (Build.VERSION.SDK_INT >= 33) notify.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                prefs.setFreeVoice(voice); prefs.ttsMode = "ai"
                VoiceDownloads.start(ctx, prefs, file, voice); onDismiss()
            }) { androidx.compose.material3.Text("Download") }
        },
        dismissButton = {
            if (running) androidx.compose.material3.TextButton(onClick = { VoiceDownloads.cancel(ctx, file); onDismiss() }) { androidx.compose.material3.Text("Stop download") }
            else androidx.compose.material3.TextButton(onClick = onDismiss) { androidx.compose.material3.Text("Cancel") }
        },
    )
}

