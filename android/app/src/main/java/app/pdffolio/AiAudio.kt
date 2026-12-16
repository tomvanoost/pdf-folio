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

