package app.pdffolio

import android.content.Context
import com.github.csukuangfj.piper.phonemize.piperPhonemizeInitialize
import com.github.csukuangfj.piper.phonemize.piperPhonemizeText
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Free natural voices for read aloud: open-source Piper neural voices, run on the phone by sherpa-onnx.
 * No account, no key, no daily limit. Each voice is downloaded once (about 60 MB) and then works offline;
 * the engine itself is downloaded with the first voice (see [VoiceEngine]).
 * Every piece of text becomes a short WAV file, cached so it is only made once.
 */
object NeuralTts {
    data class FreeVoice(val id: String, val label: String, val lang: String, val style: String) {
        val url get() = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-$id.tar.bz2"
    }

    /** Free voices, the best per language first. */
    val voices = listOf(
        FreeVoice("nl_NL-pim-medium", "Pim", "nl", "Dutch · calm"),
        FreeVoice("nl_NL-ronnie-medium", "Ronnie", "nl", "Dutch · lively"),
        FreeVoice("nl_BE-nathalie-medium", "Nathalie", "nl", "Flemish · soft"),
        FreeVoice("nl_BE-rdh-medium", "Rdh", "nl", "Flemish · deep"),
        FreeVoice("en_US-lessac-medium", "Lessac", "en", "American · warm"),
        FreeVoice("en_US-amy-medium", "Amy", "en", "American · bright"),
        FreeVoice("en_US-ryan-medium", "Ryan", "en", "American · deep"),
        FreeVoice("en_US-joe-medium", "Joe", "en", "American · easy-going"),
        FreeVoice("en_US-hfc_female-medium", "Hannah", "en", "American · clear"),
        FreeVoice("en_GB-cori-medium", "Cori", "en", "British · storyteller"),
        FreeVoice("en_GB-alba-medium", "Alba", "en", "Scottish · gentle"),
        FreeVoice("en_GB-northern_english_male-medium", "Northern", "en", "British · deep"),
        FreeVoice("de_DE-thorsten-medium", "Thorsten", "de", "German"),
        FreeVoice("fr_FR-siwis-medium", "Siwis", "fr", "French"),
        FreeVoice("es_ES-davefx-medium", "Davefx", "es", "Spanish"),
    )
    const val DEFAULT_VOICE = "nl_NL-pim-medium"

    fun voice(id: String) = voices.firstOrNull { it.id == id }
    fun label(id: String) = voice(id)?.label ?: id
    /** The recommended voice for a language, or null when there is no free voice for it. */
    fun defaultFor(lang: String) = voices.firstOrNull { it.lang == lang }?.id
    fun hasLanguage(lang: String) = voices.any { it.lang == lang }

    class TtsError(msg: String) : Exception(msg)

    // --- voice files ---
    private fun voicesDir(ctx: Context) = File(ctx.filesDir, "piper").apply { mkdirs() }
    private fun dirOf(ctx: Context, id: String) = File(voicesDir(ctx), id)
    fun isInstalled(ctx: Context, id: String) = VoiceEngine.isInstalled(ctx) && File(dirOf(ctx, id), "$id.onnx").length() > 1_000_000 && File(dirOf(ctx, id), "tokens.txt").exists()
    fun installedBytes(ctx: Context) = voicesDir(ctx).walkTopDown().filter { it.isFile }.sumOf { it.length() } + VoiceEngine.bytes(ctx)
    fun remove(ctx: Context, id: String) { synchronized(lock) { if (engineId == id) { engine?.release(); engine = null; engineId = null } }; dirOf(ctx, id).deleteRecursively() }

    /** Voices downloading right now: id → 0..1. */
    val installing = androidx.compose.runtime.mutableStateMapOf<String, Float>()
    private val installLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * Downloads a voice once (about 60 MB) from the sherpa-onnx project's GitHub releases.
     * Keeps only the model and its tokens (the archive also holds data the app already has). Call off the main thread.
     */
    fun install(ctx: Context, id: String, onProgress: (Float) -> Unit = {}) {
        if (isInstalled(ctx, id)) { VoiceEngine.prepare(ctx); return }
        val v = voice(id) ?: throw TtsError("Unknown voice $id")
        synchronized(installLocks.getOrPut(id) { Any() }) {
            if (isInstalled(ctx, id)) { VoiceEngine.prepare(ctx); return }
            installing[id] = 0f
            // first natural voice ever: the engine comes along (about 70 MB download, once)
            val engineShare = if (VoiceEngine.isInstalled(ctx)) 0f else 0.5f
            try { VoiceEngine.install(ctx) { f -> val g = f * engineShare; installing[id] = g; onProgress(g) } }
            catch (e: Exception) { installing.remove(id); throw e }
            if (File(dirOf(ctx, id), "$id.onnx").length() > 1_000_000) { installing.remove(id); onProgress(1f); return }
            val tmp = File(voicesDir(ctx), "$id.part").apply { deleteRecursively(); mkdirs() }
            try {
                var url = URL(v.url)
                var c: HttpURLConnection
                var hops = 0
                while (true) { // GitHub redirects to its file servers
                    c = url.openConnection() as HttpURLConnection
                    c.instanceFollowRedirects = true; c.connectTimeout = 15000; c.readTimeout = 30000
                    val code = c.responseCode
                    if (code in 300..399 && hops++ < 5) { url = URL(url, c.getHeaderField("Location")); c.disconnect(); continue }
                    if (code !in 200..299) throw TtsError("Couldn't download the voice (HTTP $code)")
                    break
                }
                val total = c.contentLengthLong.takeIf { it > 0 } ?: 67_000_000L
                val counting = object : java.io.FilterInputStream(c.inputStream.buffered(1 shl 16)) {
                    var n = 0L; var last = 0L
                    private fun tick(k: Int) { if (k > 0) { n += k; if (n - last > 512 * 1024) { last = n; val f = engineShare + (1 - engineShare) * (n.toFloat() / total).coerceIn(0f, 1f); installing[id] = f; onProgress(f) } } }
                    override fun read(): Int = super.read().also { if (it >= 0) tick(1) }
                    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { tick(it) }
                }
                TarArchiveInputStream(BZip2CompressorInputStream(counting)).use { tar ->
                    while (true) {
                        val e = tar.nextEntry ?: break
                        val name = e.name.substringAfterLast('/')
                        if (e.isDirectory || e.name.contains("espeak-ng-data") || name !in setOf("$id.onnx", "$id.onnx.json", "tokens.txt")) continue
                        File(tmp, name).outputStream().use { tar.copyTo(it) }
                    }
                }
                if (File(tmp, "$id.onnx").length() < 1_000_000) throw TtsError("The voice download was incomplete")
                val dir = dirOf(ctx, id); dir.deleteRecursively()
                if (!tmp.renameTo(dir)) throw TtsError("Couldn't save the voice")
                onProgress(1f)
            } catch (e: TtsError) { throw e
            } catch (e: Exception) { throw TtsError("Couldn't download the voice: ${e.message ?: e.javaClass.simpleName}")
            } finally { tmp.deleteRecursively(); installing.remove(id) }
        }
    }

    // --- speech ---
    private val lock = Any()
    private var engine: OfflineTts? = null
    private var engineId: String? = null
    @Volatile private var phonemizerReady = false

    private fun engineFor(ctx: Context, id: String): OfflineTts {
        engine?.takeIf { engineId == id }?.let { return it }
        engine?.release(); engine = null; engineId = null
        VoiceEngine.prepare(ctx)
        if (!phonemizerReady) { piperPhonemizeInitialize(VoiceEngine.espeakDir(ctx).absolutePath); phonemizerReady = true }
        val dir = dirOf(ctx, id)
        val cfg = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(model = File(dir, "$id.onnx").absolutePath, tokens = File(dir, "tokens.txt").absolutePath),
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
            ),
            maxNumSentences = 1,
        )
        return OfflineTts(null, cfg).also { engine = it; engineId = id }
    }

    /** Where audio made for "Download voice" is kept (not cleared like the cache). */
    fun keptDir(ctx: Context) = File(ctx.filesDir, "voices").apply { mkdirs() }

    /** Already made (kept or cached)? */
    fun has(ctx: Context, text: String, voice: String, heading: Boolean): Boolean {
        val h = hash(text, voice, heading)
        return File(keptDir(ctx), "$h.m4a").length() > 0 || File(keptDir(ctx), "$h.wav").length() > 44 || File(File(ctx.cacheDir, "voice"), "$h.wav").length() > 44
    }

    private fun hash(text: String, voice: String, heading: Boolean) =
        MessageDigest.getInstance("SHA-1").digest("piper|$voice|$heading|$text".toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * Returns an audio file with [text] spoken by [voice]. Downloads the voice first if needed.
     * Runs on the phone (a few times faster than real time): call off the main thread.
     * With [keep], the audio is stored compressed with the app's files (for "Download voice").
     */
    fun speak(ctx: Context, text: String, voice: String, heading: Boolean, keep: Boolean = false, wavOnly: Boolean = false): File {
        val hash = hash(text, voice, heading)
        if (!wavOnly) File(keptDir(ctx), "$hash.m4a").takeIf { it.length() > 0 }?.let { return it }
        File(keptDir(ctx), "$hash.wav").takeIf { it.length() > 44 }?.let { return it }
        val dir = File(ctx.cacheDir, "voice").apply { mkdirs() }
        val out = File(dir, "$hash.wav")
        if (out.length() <= 44) {
            install(ctx, voice)
            val (samples, rate) = synchronized(lock) {
                val tts = engineFor(ctx, voice)
                val lang = tts.lang().ifBlank { voice(voice)?.lang ?: "en-us" }
                val ph = piperPhonemizeText(text, lang) ?: throw TtsError("Couldn't read this text")
                val sentences = try { Array(ph.numSentences) { ph.getPhonemes(it) } } finally { ph.close() }
                // chapter titles a little slower, like a narrator announcing them
                val gen = GenerationConfig(speed = if (heading) 0.85f else 1.0f, silenceScale = 0.3f).apply { phonemeCodepoints = sentences }
                val a = tts.generateWithConfig("", gen)
                a.samples to a.sampleRate
            }
            if (samples.isEmpty()) throw TtsError("The voice made no sound for this text")
            val pcm = java.nio.ByteBuffer.allocate(samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (s in samples) pcm.putShort((s.coerceIn(-1f, 1f) * 32767).toInt().toShort())
            val tmp = File(dir, "$hash.tmp"); tmp.writeBytes(wav(pcm.array(), rate)); tmp.renameTo(out)
            trimCache(dir)
        }
        return if (keep) keepIt(ctx, out, hash) else out
    }

    /** Compresses to AAC (about 15x smaller) into the kept folder; keeps the WAV if the phone can't encode. */
    private fun keepIt(ctx: Context, wav: File, hash: String): File {
        val m4a = File(keptDir(ctx), "$hash.m4a")
        val tmp = File(keptDir(ctx), "$hash.m4a.tmp")
        return if (runCatching { AudioEncode.wavToM4a(wav, tmp) }.getOrDefault(false) && tmp.renameTo(m4a)) { wav.delete(); m4a }
        else { tmp.delete(); File(keptDir(ctx), "$hash.wav").also { wav.copyTo(it, true) } }
    }

    /** Wraps raw 16-bit mono PCM in a WAV header. */
    fun wav(pcm: ByteArray, rate: Int): ByteArray {
        val b = java.nio.ByteBuffer.allocate(44 + pcm.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return b.array()
    }

    /** Keeps the voice cache under about 150 MB. */
    private fun trimCache(dir: File) {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) { if (total < 150L * 1024 * 1024) break; total -= f.length(); f.delete() }
    }
}
