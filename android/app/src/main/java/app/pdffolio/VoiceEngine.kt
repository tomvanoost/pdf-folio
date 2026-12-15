package app.pdffolio

import android.content.Context
import android.os.Build
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * The engine behind the free natural voices (sherpa-onnx + piper-phonemize, both open source).
 * It is not in the APK, to keep the app small: it is downloaded once (about 70 MB, of which about 25 MB is kept)
 * from the projects' official GitHub releases, together with the first voice.
 */
object VoiceEngine {
    private const val SHERPA = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar"
    private const val PHONEMIZE = "https://github.com/csukuangfj/piper-phonemize/releases/download/v1.6.1/piper-phonemize-1.6.1.aar"
    private const val ABI = "arm64-v8a"
    /** Pronunciation data is kept only for the languages that have free voices. */
    private val dicts = setOf("nl_dict", "en_dict", "de_dict", "fr_dict", "es_dict")
    private val libs = listOf("libonnxruntime.so", "libsherpa-onnx-jni.so", "libpiper-phonemize-jni.so")

    @Volatile private var dir: File? = null
    @Volatile private var loaded = false

    /** Free natural voices need a 64-bit phone (nearly every phone from 2017 on). */
    val supported get() = Build.SUPPORTED_ABIS.contains(ABI)

    private fun engineDir(ctx: Context) = File(ctx.filesDir, "voice-engine")
    fun espeakDir(ctx: Context) = File(engineDir(ctx), "espeak-ng-data")
    fun isInstalled(ctx: Context): Boolean {
        val d = engineDir(ctx)
        return libs.all { File(d, it).length() > 100_000 } && File(espeakDir(ctx), "phontab").exists() && File(d, "ok").exists()
    }
    fun bytes(ctx: Context) = engineDir(ctx).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Downloads the engine once. [onProgress] gets 0..1. Call off the main thread. */
    @Synchronized
    fun install(ctx: Context, onProgress: (Float) -> Unit = {}) {
        if (isInstalled(ctx)) { dir = engineDir(ctx); return }
        if (!supported) throw NeuralTts.TtsError("Free natural voices need a 64-bit phone; this phone uses the phone's own voices")
        val tmp = File(ctx.filesDir, "voice-engine.part").apply { deleteRecursively(); mkdirs() }
        try {
            download(SHERPA, { onProgress(it * 0.8f) }) { name, input ->
                val lib = name.removePrefix("jni/$ABI/")
                if (name.startsWith("jni/$ABI/") && lib in libs) File(tmp, lib).outputStream().use { input.copyTo(it) }
            }
            download(PHONEMIZE, { onProgress(0.8f + it * 0.2f) }) { name, input ->
                when {
                    name == "jni/$ABI/libpiper-phonemize-jni.so" -> File(tmp, "libpiper-phonemize-jni.so").outputStream().use { input.copyTo(it) }
                    name.startsWith("assets/espeak-ng-data/") && !name.endsWith("/") -> {
                        val rel = name.removePrefix("assets/")
                        val base = rel.substringAfterLast('/')
                        if (base.endsWith("_dict") && base !in dicts) return@download
                        File(tmp, rel).apply { parentFile?.mkdirs() }.outputStream().use { input.copyTo(it) }
                    }
                }
            }
            if (!libs.all { File(tmp, it).length() > 100_000 }) throw NeuralTts.TtsError("The voice engine download was incomplete")
            File(tmp, "ok").writeText("sherpa-onnx 2.0.4, piper-phonemize 1.6.1")
            val d = engineDir(ctx); d.deleteRecursively()
            if (!tmp.renameTo(d)) throw NeuralTts.TtsError("Couldn't save the voice engine")
            dir = d
            onProgress(1f)
        } catch (e: NeuralTts.TtsError) { throw e
        } catch (e: Exception) { throw NeuralTts.TtsError("Couldn't download the voice engine: ${e.message ?: e.javaClass.simpleName}")
        } finally { tmp.deleteRecursively() }
    }

    /** Loads the native engine (called by the voice classes before first use). */
    @JvmStatic @Synchronized
    fun load() {
        if (loaded) return
        val d = dir ?: throw UnsatisfiedLinkError("Voice engine not downloaded yet")
        for (l in libs) System.load(File(d, l).absolutePath) // onnxruntime first: the others need it
        loaded = true
    }

    /** Remembers where the engine is, once installed (so [load] can find it). */
    fun prepare(ctx: Context) { if (isInstalled(ctx)) dir = engineDir(ctx) }

    private fun download(url: String, onProgress: (Float) -> Unit, onEntry: (String, InputStream) -> Unit) {
        var u = URL(url)
        var c: HttpURLConnection
        var hops = 0
        while (true) { // GitHub redirects to its file servers
            c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = true; c.connectTimeout = 15000; c.readTimeout = 30000
            val code = c.responseCode
            if (code in 300..399 && hops++ < 5) { u = URL(u, c.getHeaderField("Location")); c.disconnect(); continue }
            if (code !in 200..299) throw NeuralTts.TtsError("Couldn't download the voice engine (HTTP $code)")
            break
        }
        val total = c.contentLengthLong.takeIf { it > 0 } ?: 60_000_000L
        val counting = object : java.io.FilterInputStream(c.inputStream.buffered(1 shl 16)) {
            var n = 0L; var last = 0L
            private fun tick(k: Int) { if (k > 0) { n += k; if (n - last > 512 * 1024) { last = n; onProgress((n.toFloat() / total).coerceIn(0f, 1f)) } } }
            override fun read(): Int = super.read().also { if (it >= 0) tick(1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { tick(it) }
        }
        ZipInputStream(counting).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (!e.isDirectory) onEntry(e.name, zip)
            }
        }
    }
}
