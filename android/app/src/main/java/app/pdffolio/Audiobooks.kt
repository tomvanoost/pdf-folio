package app.pdffolio

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * "Make audiobook": reads the whole PDF with a free natural voice and saves one MP3 per chapter,
 * in a folder named after the book; "Download" saves it as a zip in the phone's Downloads.
 * Runs in the background (with a notification) and picks up where it stopped.
 */
object Audiobooks {
    val progress = mutableStateMapOf<String, Float>()
    val status = mutableStateMapOf<String, String>()
    val errors = mutableStateMapOf<String, String>()
    private val jobs = HashMap<String, Job>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val RATE = 22050

    data class Section(val title: String, val from: Int, val to: Int) // pages [from, to)

    private fun safe(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().take(80).ifBlank { "Audiobook" }
    fun folderFor(ctx: Context, pdf: File) = File(File(ctx.filesDir, "audiobooks"), safe(pdf.nameWithoutExtension))
    /** Finished chapters (MP3s), in order. */
    fun chapters(ctx: Context, pdf: File) = folderFor(ctx, pdf).listFiles { f -> f.name.endsWith(".mp3") }?.sortedBy { it.name }.orEmpty()
    fun isDone(ctx: Context, pdf: File) = File(folderFor(ctx, pdf), ".done").exists()
    fun running(pdf: File) = progress.containsKey(pdf.absolutePath)

    /** An audiobook on this phone: its folder of MP3s and, when known, the PDF it was made from. */
    data class Made(val folder: File, val chapters: List<File>, val done: Boolean, val source: File?) {
        val title: String get() = folder.name
    }

    /** Every audiobook made so far (also ones still being made), newest first. */
    fun all(ctx: Context, library: File? = null): List<Made> {
        val dirs = File(ctx.filesDir, "audiobooks").listFiles { f -> f.isDirectory }.orEmpty()
        var byName: Map<String, File>? = null
        return dirs.mapNotNull { d ->
            val ch = d.listFiles { f -> f.name.endsWith(".mp3") }?.sortedBy { it.name }.orEmpty()
            if (ch.isEmpty()) return@mapNotNull null
            val marker = File(d, ".source")
            var src = marker.takeIf { it.exists() }?.readText()?.trim()?.let(::File)?.takeIf { it.exists() }
            if (src == null && library != null) {
                // made before the PDF was remembered: find the PDF with the same name in the library
                if (byName == null) byName = library.walkTopDown().maxDepth(3)
                    .filter { it.isFile && it.extension.equals("pdf", true) }.associateBy { safe(it.nameWithoutExtension) }
                src = byName!![d.name]?.also { runCatching { marker.writeText(it.absolutePath) } }
            }
            Made(d, ch, File(d, ".done").exists(), src)
        }.sortedByDescending { it.chapters.maxOf { f -> f.lastModified() } }
    }

    /** The PDF an audiobook folder is being made from, if it is being made right now. */
    fun runningFor(m: Made) = m.source?.let { running(it) } == true

    fun cancel(ctx: Context, pdf: File) {
        jobs.remove(pdf.absolutePath)?.cancel(); progress.remove(pdf.absolutePath); status.remove(pdf.absolutePath)
        VoiceDownloadService.update(ctx.applicationContext)
    }

    fun delete(ctx: Context, pdf: File) { cancel(ctx, pdf); folderFor(ctx, pdf).deleteRecursively() }

    /** Chapters from the PDF's own contents, else detected chapter titles, else parts of about 10 pages. */
    fun sections(pdf: File, analysis: DocStructure.Result, pageCount: Int): List<Section> {
        fun build(starts: List<Chapter>): List<Section> {
            val s = starts.filter { it.page in 0 until pageCount }.distinctBy { it.page }.sortedBy { it.page }
            val out = mutableListOf<Section>()
            if (s.first().page > 0) out += Section("Intro", 0, s.first().page)
            s.forEachIndexed { i, c -> out += Section(c.title.trim().ifBlank { "Chapter ${i + 1}" }, c.page, s.getOrNull(i + 1)?.page ?: pageCount) }
            return out
        }
        val outline = PdfText.outline(pdf).filter { it.level == 0 }
        if (outline.distinctBy { it.page }.size >= 2) return build(outline)
        val found = analysis.chapters.filter { it.level == 0 }.ifEmpty { analysis.chapters }
        if (found.distinctBy { it.page }.size >= 2) return build(found)
        val per = 10
        return (0 until pageCount step per).mapIndexed { i, p -> Section("Part ${i + 1}", p, minOf(pageCount, p + per)) }
    }

    fun start(ctx: Context, prefs: Prefs, pdf: File) {
        val app = ctx.applicationContext
        val path = pdf.absolutePath
        if (jobs[path]?.isActive == true) return
        errors.remove(path)
        progress[path] = 0f; status[path] = "Reading the PDF…"
        jobs[path] = scope.launch {
            try {
                if (!VoiceEngine.supported) throw IOException("Audiobooks need a 64-bit phone for the free voices")
                val lines = PdfText.extract(pdf)
                val analysis = DocStructure.analyze(lines)
                val pageCount = (lines.keys.maxOrNull() ?: -1) + 1
                if (analysis.pages.values.sumOf { b -> b.sumOf { it.text.length } } < 20) throw IOException("This PDF has no text to read (scanned? Use OCR first)")
                val lang = DocStructure.language(lines.values.flatten().take(400).joinToString(" ") { it.text })
                val voice = prefs.bookVoice(pdf) ?: prefs.freeVoice(lang) ?: NeuralTts.DEFAULT_VOICE
                if (!NeuralTts.isInstalled(app, voice)) {
                    status[path] = "Downloading the voice ${NeuralTts.label(voice)} (once)…"
                    NeuralTts.install(app, voice) { f -> progress[path] = 0.1f * f; VoiceDownloadService.update(app) }
                }
                val secs = sections(pdf, analysis, pageCount)
                val folder = folderFor(app, pdf).apply { mkdirs() }
                File(folder, ".source").writeText(pdf.absolutePath)
                File(folder, ".done").delete()
                // speech for every chapter, to know the total work
                val work = secs.map { s -> (s.from until s.to).flatMap { p -> buildSpeechParts(analysis.pages[p].orEmpty(), true).map { p to it } } }
                val totalChars = work.sumOf { parts -> parts.sumOf { (it.second as? Say)?.text?.length ?: 0 } }.coerceAtLeast(1)
                var doneChars = 0
                val width = secs.size.toString().length.coerceAtLeast(2)
                secs.forEachIndexed { i, sec ->
                    val parts = work[i]
                    val chars = parts.sumOf { (it.second as? Say)?.text?.length ?: 0 }
                    val name = "${(i + 1).toString().padStart(width, '0')} - ${safe(sec.title)}.mp3"
                    val out = File(folder, name)
                    if (chars == 0 || out.exists()) { doneChars += chars; return@forEachIndexed } // empty, or made before
                    status[path] = "Chapter ${i + 1} of ${secs.size}: ${sec.title.take(40)}"
                    val tmp = File(folder, "$name.part")
                    val cues = mutableListOf<ReadAlong.Cue>() // when each sentence is said, for read along
                    Mp3Writer(tmp, RATE).use { mp3 ->
                        mp3.silence(400)
                        for ((page, part) in parts) {
                            kotlinx.coroutines.yield()
                            when (part) {
                                is Silence -> mp3.silence(part.ms.toInt())
                                is Say -> {
                                    val wav = NeuralTts.speak(app, part.text, voice, part.heading, wavOnly = true)
                                    val from = mp3.ms
                                    mp3.write(pcm(wav))
                                    cues += ReadAlong.split(page, part.text, from, mp3.ms)
                                    doneChars += part.text.length
                                    progress[path] = 0.1f + 0.9f * doneChars / totalChars
                                    VoiceDownloadService.update(app)
                                }
                            }
                        }
                        mp3.silence(800)
                    }
                    ReadAlong.save(out, cues)
                    if (!tmp.renameTo(out)) throw IOException("Couldn't save $name")
                }
                File(folder, ".done").writeText(voice)
                status[path] = "Audiobook ready"
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { errors[path] = e.message ?: "The audiobook couldn't be made"
            } finally { progress.remove(path); jobs.remove(path); VoiceDownloadService.update(app) }
        }
        VoiceDownloadService.start(app)
    }

    /** 16-bit mono PCM from a WAV made by the voice engine, at [RATE]. */
    private fun pcm(wav: File): ByteArray {
        val bytes = wav.readBytes()
        val src = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(24)
        val data = bytes.copyOfRange(44, bytes.size)
        if (src == RATE || src <= 0) return data
        val n = data.size / 2; val m = (n.toLong() * RATE / src).toInt()
        val inS = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val o = ByteBuffer.allocate(m * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until m) {
            val x = i.toDouble() * src / RATE; val j = x.toInt().coerceAtMost(n - 1); val f = x - j
            o.putShort((inS.get(j) * (1 - f) + inS.get((j + 1).coerceAtMost(n - 1)) * f).toInt().toShort())
        }
        return o.array()
    }

    /** Zips the book's folder (one MP3 per chapter) into the cache, for sharing or saving. */
    fun zip(ctx: Context, pdf: File): File = zipFolder(ctx, folderFor(ctx, pdf))

    fun zipFolder(ctx: Context, folder: File): File {
        val z = File(File(ctx.cacheDir, "audiobooks").apply { mkdirs() }, "${folder.name} (audiobook).zip")
        ZipOutputStream(z.outputStream().buffered()).use { zip ->
            for (f in folder.listFiles { f -> f.name.endsWith(".mp3") }?.sortedBy { it.name }.orEmpty()) {
                // MP3 is already compressed: store it
                val e = ZipEntry("${folder.name}/${f.name}").apply {
                    method = ZipEntry.STORED; size = f.length(); compressedSize = f.length()
                    crc = java.util.zip.CRC32().also { c -> f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val k = i.read(b); if (k < 0) break; c.update(b, 0, k) } } }.value
                }
                zip.putNextEntry(e); f.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
            }
        }
        return z
    }

    /** Saves the zip in the phone's Downloads folder; returns where. */
    fun download(ctx: Context, pdf: File): String = downloadFolder(ctx, folderFor(ctx, pdf))

    fun downloadFolder(ctx: Context, folder: File): String {
        val z = zipFolder(ctx, folder)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, z.name); put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val r = ctx.contentResolver
            val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Couldn't save to Downloads")
            r.openOutputStream(uri)?.use { out -> z.inputStream().use { it.copyTo(out) } }
            values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0); r.update(uri, values, null, null)
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
            z.copyTo(File(dir, z.name), overwrite = true)
        }
        z.delete()
        return "Downloads/${z.name}"
    }
}

/** Streams 16-bit mono PCM into an MP3 file (48 kbps, fine for speech), with a pure-Java LAME encoder. */
class Mp3Writer(file: File, private val rate: Int) : AutoCloseable {
    private val enc = Mp3Encoder(rate, 48)
    private val out = file.outputStream().buffered(1 shl 16)
    private val buf = ByteArray(enc.mp3BufferSize())
    private val chunk = enc.pcmBufferSize()

    /** Length written so far. */
    var samples = 0L
        private set
    val ms get() = samples * 1000 / rate

    fun write(pcm: ByteArray) {
        samples += pcm.size / 2
        var off = 0
        while (off < pcm.size) {
            val len = minOf(chunk, pcm.size - off) and 1.inv()
            if (len <= 0) break
            val n = enc.encode(pcm, off, len, buf)
            if (n > 0) out.write(buf, 0, n)
            off += len
        }
    }

    fun silence(ms: Int) = write(ByteArray(rate * ms / 1000 * 2))

    override fun close() {
        val n = enc.finish(buf)
        if (n > 0) out.write(buf, 0, n)
        enc.close(); out.close()
    }
}
