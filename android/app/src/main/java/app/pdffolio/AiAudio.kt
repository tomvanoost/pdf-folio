package app.pdffolio

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Plain Gemini text calls (for talking to a PDF and writing podcast scripts), trying the next model when one is busy. */
object GeminiText {
    private val FAST = listOf("gemini-flash-lite-latest", "gemini-flash-latest", "gemini-3.5-flash", "gemini-3-flash-preview")
    private val SMART = listOf("gemini-3-flash-preview", "gemini-3.5-flash", "gemini-flash-latest", "gemini-flash-lite-latest")

    /** [turns]: (fromUser, text), oldest first. Returns the model's text. Slow (network): call off the main thread. */
    fun generate(key: String, system: String, turns: List<Pair<Boolean, String>>, json: Boolean = false, smart: Boolean = false): String {
        var last: Exception? = null
        for ((i, m) in (if (smart) SMART else FAST).withIndex()) {
            try { return once(key, m, system, turns, json) }
            catch (e: Busy) { last = e; Thread.sleep(if (i == 0) 1200 else 400) }
            catch (e: java.net.SocketTimeoutException) { last = e }
        }
        throw IOException("Google's AI is busy or its free limit is used up right now. Please try again in a minute.", last)
    }

    private class Busy(msg: String) : IOException(msg)

    private fun once(key: String, model: String, system: String, turns: List<Pair<Boolean, String>>, json: Boolean): String {
        val contents = JSONArray()
        turns.forEach { (user, t) -> contents.put(JSONObject().put("role", if (user) "user" else "model").put("parts", JSONArray().put(JSONObject().put("text", t)))) }
        val cfg = JSONObject().put("temperature", if (json) 0.8 else 0.4)
        if (json) cfg.put("responseMimeType", "application/json")
        if (model.startsWith("gemini-3")) cfg.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents).put("generationConfig", cfg)
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 20_000; c.readTimeout = 90_000
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("x-goog-api-key", key.trim())
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 429 || code >= 500 || code == 404 || (code == 400 && text.contains("no longer available"))) throw Busy("busy $code")
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text.take(200))
                throw IOException("Gemini error $code: $msg")
            }
            val parts = JSONObject(text).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
            return (0 until parts.length()).filterNot { parts.getJSONObject(it).optBoolean("thought") }
                .joinToString("") { parts.getJSONObject(it).optString("text") }.trim()
        } finally { c.disconnect() }
    }

    /** The PDF's text, page by page, cut to [max] characters. */
    fun docText(file: File, max: Int = 150_000): String {
        val sb = StringBuilder()
        for ((p, lines) in PdfText.extract(file).toSortedMap()) {
            sb.append("\n--- Page ${p + 1} ---\n")
            lines.sortedWith(compareBy({ it.top }, { it.left })).forEach { sb.append(it.text).append('\n') }
            if (sb.length > max) break
        }
        return sb.toString().take(max)
    }

    /** Spoken text: no markdown, lists or emoji. */
    fun forSpeech(s: String) = (AiLayout.stripEmoji(s) as? String ?: s)
        .replace(Regex("[*#_`>]+"), "").replace(Regex("(?m)^\\s*[-•]\\s+"), "").replace(Regex("\\s+"), " ").trim()

    fun localeTag(lang: String) = when (lang) { "nl" -> "nl-NL"; "en" -> "en-US"; "de" -> "de-DE"; "fr" -> "fr-FR"; "es" -> "es-ES"; else -> lang }
}

/**
 * "Talk to this PDF": a hands-free voice conversation about the open document.
 * Listens (speech recognition) → Gemini answers from the document's text → the answer is spoken → listens again,
 * until you stop it or say "stop".
 */
class TalkToPdf(ctx: Context, private val prefs: Prefs, private val file: File, private val lang: String) {
    enum class State { IDLE, LISTENING, THINKING, SPEAKING }
    private val app = ctx.applicationContext
    var state by mutableStateOf(State.IDLE); private set
    /** What you are saying right now (live caption). */
    var heard by mutableStateOf(""); private set
    var error by mutableStateOf<String?>(null)
    /** (fromYou, text), oldest first. */
    val turns = mutableStateListOf<Pair<Boolean, String>>()
    val running get() = state != State.IDLE

    private val scope = kotlinx.coroutines.MainScope()
    private var docText: String? = null
    private var job: Job? = null
    private var player: android.media.MediaPlayer? = null
    private var ttsReady = false
    private val tts: TextToSpeech = TextToSpeech(app) { ttsReady = it == TextToSpeech.SUCCESS; if (ttsReady) setTtsLanguage() }
    private fun setTtsLanguage() { runCatching { tts.setLanguage(java.util.Locale.forLanguageTag(GeminiText.localeTag(lang))) } }
    private var ttsDone: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private val recognizer: SpeechRecognizer? = if (SpeechRecognizer.isRecognitionAvailable(app)) SpeechRecognizer.createSpeechRecognizer(app) else null
    private var keepGoing = false

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { ttsDone?.complete(Unit) }
            @Deprecated("Deprecated in Java") override fun onError(id: String?) { ttsDone?.complete(Unit) }
        })
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { error = null }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partial: Bundle?) {
                partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { heard = it }
            }
            override fun onResults(results: Bundle?) {
                val q = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                heard = ""
                if (q.isBlank()) { if (keepGoing) listen() else state = State.IDLE; return }
                if (q.lowercase().trimEnd('.', '!') in setOf("stop", "stoppen", "klaar", "dat was het", "that's all", "thats all")) { stop(); return }
                ask(q)
            }
            override fun onError(code: Int) {
                if (!keepGoing) { state = State.IDLE; return }
                when (code) {
                    // silence: just keep listening (hands-free)
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> listen()
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { error = "Allow the microphone to talk to your PDF."; stop() }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> scope.launch { kotlinx.coroutines.delay(400); if (keepGoing) listen() }
                    else -> { error = "Couldn't hear you (speech recognition error $code). Tap the microphone to try again."; stop() }
                }
            }
        })
    }

    val available get() = recognizer != null

    /** Starts the conversation: listens for a question. */
    fun start() {
        if (recognizer == null) { error = "This phone has no speech recognition (install the Google app)."; return }
        if (prefs.aiKey.isBlank()) { error = "Add a Gemini API key in Settings."; return }
        keepGoing = true; error = null
        if (docText == null) scope.launch { docText = withContext(Dispatchers.IO) { runCatching { GeminiText.docText(file) }.getOrDefault("") } }
        listen()
    }

    /** Tap while it is talking: stop the answer and listen to you. */
    fun interrupt() { job?.cancel(); stopAudio(); if (keepGoing) listen() }

    fun stop() {
        keepGoing = false; job?.cancel(); stopAudio()
        runCatching { recognizer?.cancel() }
        heard = ""; state = State.IDLE
    }

    fun shutdown() { stop(); scope.coroutineContext[Job]?.cancel(); runCatching { recognizer?.destroy() }; runCatching { tts.shutdown() } }

    private fun listen() {
        val r = recognizer ?: return
        state = State.LISTENING; heard = ""
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, GeminiText.localeTag(lang))
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        runCatching { r.cancel(); r.startListening(i) }.onFailure { error = it.message; state = State.IDLE }
    }

    private fun system(doc: String) = """
        You are a friendly voice assistant. The user is listening, not reading (maybe cooking or driving), and asks questions out loud about their PDF "${file.nameWithoutExtension}".
        Answer in the language of the question. Speak naturally: short answers of 1 to 4 sentences, no markdown, no lists, no emoji, no symbols.
        Base your answers on the document below and mention the page when it helps ("on page 12 ..."). If the answer is not in the document, say so in one short sentence and then help with general knowledge if that is useful.
        If the question was misheard and makes no sense, ask briefly what they meant.

        THE DOCUMENT:
        $doc
    """.trimIndent()

    private fun ask(q: String) {
        turns += true to q
        state = State.THINKING
        job = scope.launch {
            val doc = docText ?: withContext(Dispatchers.IO) { GeminiText.docText(file) }.also { docText = it }
            val answer = withContext(Dispatchers.IO) { runCatching { GeminiText.forSpeech(GeminiText.generate(prefs.aiKey, system(doc), turns.takeLast(12))) } }
            answer.onFailure { error = it.message; turns.removeAt(turns.lastIndex); stop(); return@launch }
            val a = answer.getOrThrow().ifBlank { "Sorry, I have no answer to that." }
            turns += false to a
            speak(a)
            if (keepGoing) listen()
        }
    }

    /** Speaks with the free natural voice when it is on the phone, otherwise with the phone's voice. */
    private suspend fun speak(text: String) {
        state = State.SPEAKING
        val voice = prefs.freeVoice(lang)?.takeIf { VoiceEngine.supported && NeuralTts.isInstalled(app, it) }
        if (voice != null) {
            for (piece in pieces(text)) {
                val f = withContext(Dispatchers.IO) { runCatching { NeuralTts.speak(app, piece, voice, false) }.getOrNull() } ?: return speakPhone(text)
                play(f)
            }
        } else speakPhone(text)
    }

    private fun pieces(text: String): List<String> {
        val out = mutableListOf<String>(); val sb = StringBuilder()
        for (s in ReadAloud.sentences(text)) { if (sb.isNotEmpty() && sb.length + s.length > 250) { out += sb.toString(); sb.setLength(0) }; sb.append(s).append(' ') }
        if (sb.isNotBlank()) out += sb.toString().trim()
        return out
    }

    private suspend fun speakPhone(text: String) {
        if (!ttsReady) return
        val d = kotlinx.coroutines.CompletableDeferred<Unit>(); ttsDone = d
        tts.setSpeechRate(prefs.ttsRate)
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "talk")
        try { d.await() } finally { ttsDone = null }
    }

    private suspend fun play(f: File) = kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
        stopAudio()
        val mp = android.media.MediaPlayer()
        player = mp
        runCatching {
            mp.setDataSource(f.absolutePath); mp.prepare()
            runCatching { mp.playbackParams = mp.playbackParams.setSpeed((prefs.ttsRate / 0.9f).coerceIn(0.5f, 2.2f)) }
            mp.setOnCompletionListener { if (cont.isActive) cont.resumeWith(Result.success(Unit)) }
            mp.start()
        }.onFailure { if (cont.isActive) cont.resumeWith(Result.success(Unit)) }
        cont.invokeOnCancellation { stopAudio() }
    }

    private fun stopAudio() {
        player?.let { runCatching { it.stop() }; runCatching { it.release() } }; player = null
        runCatching { tts.stop() }; ttsDone?.complete(Unit)
    }
}

/**
 * "PDF to podcast": Gemini writes a conversation between two hosts about the PDF,
 * two free natural voices read it, and it is saved as an M4A audio file you can play and share.
 */
object Podcasts {
    val progress = mutableStateMapOf<String, Float>()
    val status = mutableStateMapOf<String, String>()
    val errors = mutableStateMapOf<String, String>()
    private val jobs = HashMap<String, Job>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun fileFor(ctx: Context, pdf: File) = File(File(ctx.filesDir, "podcasts").apply { mkdirs() },
        pdf.nameWithoutExtension.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_") + " (podcast).m4a")
    fun scriptFor(ctx: Context, pdf: File) = File(fileFor(ctx, pdf).path.removeSuffix(".m4a") + ".json")
    fun running(pdf: File) = progress.containsKey(pdf.absolutePath)

    /** The two hosts' voices for a language: two different voices when the language has them. */
    fun hosts(prefs: Prefs, lang: String): Pair<String, String> {
        val inLang = NeuralTts.voices.filter { it.lang == lang }.map { it.id }.ifEmpty { NeuralTts.voices.filter { it.lang == "en" }.map { it.id } }
        val a = prefs.freeVoice(lang)?.takeIf { it in inLang } ?: inLang.first()
        val b = inLang.firstOrNull { it != a } ?: a
        return a to b
    }

    fun cancel(pdf: File) { jobs.remove(pdf.absolutePath)?.cancel(); progress.remove(pdf.absolutePath); status.remove(pdf.absolutePath) }

    fun start(ctx: Context, prefs: Prefs, pdf: File) {
        val app = ctx.applicationContext
        val path = pdf.absolutePath
        if (jobs[path]?.isActive == true) return
        errors.remove(path)
        progress[path] = 0f; status[path] = "Reading the PDF…"
        jobs[path] = scope.launch {
            try {
                if (!VoiceEngine.supported) throw IOException("Podcasts need a 64-bit phone for the free voices")
                val doc = GeminiText.docText(pdf, 120_000)
                if (doc.replace(Regex("--- Page \\d+ ---|\\s"), "").length < 80) throw IOException("This PDF has (almost) no text to talk about")
                val lang = DocStructure.language(doc.take(4000)).let { if (NeuralTts.hasLanguage(it)) it else "en" }
                val (va, vb) = hosts(prefs, lang)
                val nameA = NeuralTts.label(va); val nameB = NeuralTts.label(vb).let { if (it == nameA) "$it 2" else it }
                status[path] = "Writing the script…"; progress[path] = 0.03f
                val raw = GeminiText.generate(prefs.aiKey, script(pdf.nameWithoutExtension, lang, nameA, nameB, doc),
                    listOf(true to "Write the episode now."), json = true, smart = true)
                val lines = parse(raw)
                if (lines.size < 4) throw IOException("The AI wrote no usable script. Please try again.")
                scriptFor(app, pdf).writeText(raw)
                // voices (downloaded once)
                for (v in setOf(va, vb)) if (!NeuralTts.isInstalled(app, v)) {
                    status[path] = "Downloading the voice ${NeuralTts.label(v)} (once)…"
                    NeuralTts.install(app, v) { f -> progress[path] = 0.05f + 0.15f * f }
                }
                status[path] = "Recording the voices…"
                val rate = 22050
                val out = java.io.ByteArrayOutputStream()
                fun silence(ms: Int) = out.write(ByteArray(rate * ms / 1000 * 2))
                silence(300)
                lines.forEachIndexed { i, (host, text) ->
                    kotlinx.coroutines.yield()
                    val wav = NeuralTts.speak(app, text, if (host == 0) va else vb, false, wavOnly = true)
                    out.write(pcm(wav, rate))
                    silence(if (text.endsWith("?")) 250 else 380)
                    progress[path] = 0.2f + 0.75f * (i + 1) / lines.size
                }
                silence(600)
                status[path] = "Saving…"
                val wav = File(app.cacheDir, "podcast.wav"); wav.writeBytes(NeuralTts.wav(out.toByteArray(), rate))
                val target = fileFor(app, pdf); val tmp = File(target.path + ".tmp")
                if (!AudioEncode.wavToM4a(wav, tmp) || !tmp.renameTo(target)) { tmp.delete(); throw IOException("Couldn't save the podcast") }
                wav.delete()
                status[path] = "Podcast ready"
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { errors[path] = e.message ?: "The podcast couldn't be made"
            } finally { progress.remove(path); jobs.remove(path) }
        }
    }

    private fun script(title: String, lang: String, a: String, b: String, doc: String) = """
        You write the script of a short, lively podcast episode (a "deep dive") about a document, for two hosts: $a and $b.
        Language: ${java.util.Locale(lang).getDisplayLanguage(java.util.Locale.ENGLISH)} (write everything in this language).
        The listener hasn't read the document. The hosts explain what it is about, the most important and surprising points,
        and what it means for the listener, in a natural, warm conversation: they react to each other, ask questions, use examples,
        and sometimes summarise. $a leads; $b is curious and asks the questions a listener would ask.
        Length: 28 to 40 turns, about 900 to 1300 words. Each turn is 1 to 3 spoken sentences.
        Start with a short welcome that names the document ("$title"); end with a short recap and goodbye.
        Plain spoken text only: no markdown, no stage directions, no sound effects, no emoji, no names in front of the text.
        Only use facts from the document.
        Answer with JSON only: {"title": "...", "lines": [{"host": "A", "text": "..."}, {"host": "B", "text": "..."}]}
        where host A is $a and host B is $b.

        THE DOCUMENT:
        $doc
    """.trimIndent()

    /** (host 0 or 1, text) per line. */
    fun parse(raw: String): List<Pair<Int, String>> = runCatching {
        val o = JSONObject(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1))
        val arr = o.getJSONArray("lines")
        (0 until arr.length()).mapNotNull { i ->
            val l = arr.getJSONObject(i)
            val t = GeminiText.forSpeech(l.optString("text"))
            if (t.isBlank()) null else (if (l.optString("host").trim().uppercase().startsWith("B")) 1 else 0) to t
        }
    }.getOrDefault(emptyList())

    /** 16-bit mono PCM from a WAV, converted to [rate] if needed. */
    private fun pcm(wav: File, rate: Int): ByteArray {
        val bytes = wav.readBytes()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val src = bb.getInt(24)
        val data = bytes.copyOfRange(44, bytes.size)
        if (src == rate) return data
        val n = data.size / 2; val m = (n.toLong() * rate / src).toInt()
        val inS = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val o = ByteBuffer.allocate(m * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until m) {
            val x = i.toDouble() * src / rate; val j = x.toInt().coerceAtMost(n - 1); val f = x - j
            val v = inS.get(j) * (1 - f) + inS.get((j + 1).coerceAtMost(n - 1)) * f
            o.putShort(v.toInt().toShort())
        }
        return o.array()
    }
}
