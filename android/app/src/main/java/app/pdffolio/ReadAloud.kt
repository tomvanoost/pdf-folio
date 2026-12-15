package app.pdffolio

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reads a PDF out loud, page after page, like an audiobook:
 * - calm default speed, the best (most natural) voice installed for the book's language,
 * - sentence by sentence with short breathing pauses, a longer pause between paragraphs,
 * - chapter titles are read a bit slower with a clear pause before and after,
 * - page numbers and running headers are skipped.
 */
class ReadAloud(
    ctx: Context,
    private val prefs: Prefs,
    private val pageBlocks: (Int) -> List<Block>,
    private val pageCount: Int,
    private val language: String,
    /** The PDF being read: if a voice was downloaded for it, that voice is used. */
    private val book: File? = null,
) {
    private val app = ctx.applicationContext
    var active by mutableStateOf(false); private set
    var paused by mutableStateOf(false); private set
    var page by mutableIntStateOf(0); private set
    /** The sentence being read right now (shown as a caption). */
    var sentence by mutableStateOf(""); private set
    var chapter by mutableStateOf<String?>(null); private set
    var error by mutableStateOf<String?>(null)
    /** True while waiting for the natural voice to make the next bit of speech. */
    var loading by mutableStateOf(false); private set
    var voices by mutableStateOf<List<Voice>>(emptyList()); private set
    var voice by mutableStateOf<Voice?>(null); private set
    var engines by mutableStateOf<List<TextToSpeech.EngineInfo>>(emptyList()); private set
    var onPageChange: (Int) -> Unit = {}
    /** Free natural voices, when there is one for the book's language (otherwise the phone's voice). */
    val aiMode get() = prefs.ttsMode == "ai" && VoiceEngine.supported && aiVoiceOrNull() != null

    private val main = Handler(Looper.getMainLooper())
    private val scope = kotlinx.coroutines.MainScope()
    private var aiJob: kotlinx.coroutines.Job? = null
    private var player: android.media.MediaPlayer? = null
    private var ready = false
    private var pendingStart: Int? = null
    private var session = 0
    /** Index of the last part started on the current page, to resume where you paused. */
    private var resumeAt = 0
    private var parts: List<Part> = emptyList()
    private val waiting = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Unit>>()
    private var aiFailedOnce = false
    /** Audio being made or already made, shared across pages so reading ahead is never wasted. */
    private val audio = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Result<File>>>()
    private val downloads = kotlinx.coroutines.sync.Semaphore(2)
    private var downloadJob: kotlinx.coroutines.Job? = null
    /** 0..1 while the voice itself is being downloaded (once per voice), null when idle. */
    var downloadProgress by mutableStateOf<Float?>(null); private set

    private fun audioFor(part: Say, voice: String): kotlinx.coroutines.Deferred<Result<File>> {
        val key = "$voice|${part.heading}|${part.text}"
        return audio.getOrPut(key) {
            scope.async(Dispatchers.IO) {
                downloads.acquire()
                val r = try { runCatching { NeuralTts.speak(app, part.text, voice, part.heading) } } finally { downloads.release() }
                if (r.isFailure) audio.remove(key) // try again next time
                r
            }
        }
    }

    /** Gets the voice (one-time download) and makes [pages] pages from [from] in the background, so reading never waits. */
    fun downloadAhead(from: Int, pages: Int = 2) {
        if (!aiMode) return
        downloadJob?.cancel()
        val voice = aiVoiceNow()
        downloadJob = scope.launch {
            if (!NeuralTts.isInstalled(app, voice)) {
                downloadProgress = 0f
                val ok = withContext(Dispatchers.IO) { runCatching { NeuralTts.install(app, voice) { f -> main.post { if (downloadProgress != null) downloadProgress = f } } } }
                downloadProgress = null
                ok.onFailure { error = it.message; return@launch }
            }
            val says = (from until minOf(pageCount, from + pages)).flatMap { buildParts(pageBlocks(it), true).filterIsInstance<Say>() }
            says.map { audioFor(it, voice) }
        }
    }


    private var tts: TextToSpeech = makeTts()

    private fun makeTts(): TextToSpeech {
        ready = false
        val listener = TextToSpeech.OnInitListener { status ->
            main.post {
                ready = status == TextToSpeech.SUCCESS
                if (!ready) { if (!aiMode) { error = "No text-to-speech voice is available on this phone"; active = false } }
                else {
                    engines = runCatching { tts.engines }.getOrNull().orEmpty()
                    loadVoices()
                    pendingStart?.let { pendingStart = null; speakPage(it, 0) }
                }
            }
        }
        val t = prefs.ttsEngine.takeIf { it.isNotBlank() }?.let { TextToSpeech(app, listener, it) } ?: TextToSpeech(app, listener)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId?.startsWith("w:") == true) return
                val (s, _, i) = parse(utteranceId) ?: return
                main.post {
                    if (s != session) return@post
                    resumeAt = i
                    (parts.getOrNull(i) as? Say)?.let { sentence = it.text; if (it.heading) chapter = it.text }
                }
            }
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) { onDone(utteranceId) }
            override fun onDone(utteranceId: String?) {
                if (utteranceId?.startsWith("w:") == true) { waiting.remove(utteranceId)?.complete(Unit); return }
                val (s, p, i) = parse(utteranceId) ?: return
                main.post { if (s == session && active && !paused && !aiMode && i >= parts.lastIndex) next(p) }
            }
        })
        return t
    }

    private fun parse(id: String?): Triple<Int, Int, Int>? {
        val x = id?.split(":") ?: return null
        if (x.size != 3) return null
        return Triple(x[0].toIntOrNull() ?: return null, x[1].toIntOrNull() ?: return null, x[2].toIntOrNull() ?: return null)
    }

    // --- voices ---
    private fun loadVoices() {
        // includes voices that still need downloading: picking one makes the engine download it
        val all = runCatching { tts.voices?.toList() }.getOrNull().orEmpty()
        voices = all.sortedWith(compareBy<Voice>({ it.locale.language != language }, { it.locale.displayName }, { -it.quality }, { it.name }))
        val chosen = prefs.ttsVoice.takeIf { it.isNotBlank() }?.let { n -> all.firstOrNull { it.name == n } }
        val v = chosen?.takeIf { it.locale.language == language || prefs.ttsVoiceLocked } ?: best(all.filter { installed(it) }, language)
        v?.let { runCatching { tts.voice = it }; voice = it }
            ?: runCatching { tts.language = Locale(language) }
    }

    /** The most natural voice for a language: highest quality, natural (network) voices preferred, then the phone's region. */
    private fun best(all: List<Voice>, lang: String): Voice? {
        val inLang = all.filter { it.locale.language == lang }
        if (inLang.isEmpty()) return null
        val region = Locale.getDefault().country
        return inLang.maxWithOrNull(
            compareBy<Voice>({ it.quality }, { it.isNetworkConnectionRequired }, { it.locale.country == region || (lang == "nl" && it.locale.country == "NL") }, { !it.name.contains("legacy") }),
        )
    }

    fun installed(v: Voice) = !v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)

    fun chooseVoice(v: Voice) {
        prefs.ttsVoice = v.name; prefs.ttsVoiceLocked = true; prefs.ttsMode = "phone"
        runCatching { tts.voice = v }; voice = v
        restartIfPlaying()
    }

    /** The voice for this book: the one downloaded for it, otherwise the one picked for its language. */
    private fun aiVoiceOrNull(): String? = book?.let { prefs.bookVoice(it) } ?: prefs.freeVoice(language)
    fun aiVoiceNow(): String = aiVoiceOrNull() ?: NeuralTts.DEFAULT_VOICE
    /** The book's language has a free natural voice. */
    val hasFreeVoice get() = NeuralTts.hasLanguage(language) || book?.let { prefs.bookVoice(it) } != null
    val bookLanguage get() = language

    fun chooseAiVoice(name: String, fromPage: Int = page) {
        prefs.setFreeVoice(name); prefs.ttsMode = "ai"
        book?.let { if (prefs.bookVoice(it) != null && prefs.bookVoice(it) != name) prefs.setBookVoice(it, null) }
        restartIfPlaying()
        downloadAhead(if (active) page else fromPage)
    }

    fun usePhoneVoices() { prefs.ttsMode = "phone"; restartIfPlaying() }

    /** Switches the phone's speech engine (Google, Samsung, …), which brings its own voices. */
    fun chooseEngine(pkg: String) {
        if (pkg == prefs.ttsEngine) return
        val wasPlaying = active && !paused
        if (wasPlaying) pause()
        prefs.ttsEngine = pkg; prefs.ttsVoice = ""; prefs.ttsVoiceLocked = false; prefs.ttsMode = "phone"
        runCatching { tts.shutdown() }
        voices = emptyList(); voice = null
        tts = makeTts()
        if (wasPlaying) pendingStart = page
    }

    private fun sample(lang: String) = when (lang) {
        "nl" -> "Hoofdstuk één. Het was een stille avond, en de stad sliep al."
        "de" -> "Kapitel eins. Es war ein stiller Abend, und die Stadt schlief schon."
        "fr" -> "Chapitre un. C'était une soirée calme, et la ville dormait déjà."
        "es" -> "Capítulo uno. Era una tarde tranquila y la ciudad ya dormía."
        else -> "Chapter one. It was a quiet evening, and the city was already asleep."
    }

    fun preview(v: Voice) {
        if (active && !paused) pause()
        stopPlayer()
        runCatching { tts.voice = v }
        tts.setSpeechRate(prefs.ttsRate); tts.setPitch(prefs.ttsPitch)
        tts.speak(sample(v.locale.language), TextToSpeech.QUEUE_FLUSH, null, "preview")
        voice?.let { cur -> if (cur != v) main.postDelayed({ if (!active || paused) runCatching { tts.voice = cur } }, 50) }
    }

    /** Plays a sample of a free voice (downloads it first if needed). */
    fun previewAi(name: String) {
        if (active && !paused) pause()
        tts.stop(); stopPlayer()
        loading = true
        scope.launch {
            if (!NeuralTts.isInstalled(app, name)) downloadProgress = 0f
            val f = runCatching { withContext(Dispatchers.IO) {
                NeuralTts.install(app, name) { p -> main.post { if (downloadProgress != null) downloadProgress = p } }
                NeuralTts.speak(app, sample(NeuralTts.voice(name)?.lang ?: language), name, false)
            } }
            loading = false; downloadProgress = null
            f.onSuccess { play(it) }.onFailure { error = it.message ?: "Voice not available" }
        }
    }

    fun setRate(r: Float) { prefs.ttsRate = r; player?.let { runCatching { it.playbackParams = it.playbackParams.setSpeed(aiSpeed()) } }; if (!aiMode) restartIfPlaying() }
    fun setPitch(p: Float) { prefs.ttsPitch = p; if (!aiMode) restartIfPlaying() }
    private fun aiSpeed() = (prefs.ttsRate / 0.9f).coerceIn(0.5f, 2.2f)

    private fun restartIfPlaying() { if (active && !paused) speakPage(page, resumeAt) }

    // --- playback ---
    fun start(fromPage: Int) {
        active = true; paused = false; error = null; chapter = null; aiFailedOnce = false
        if (ready || aiMode) speakPage(fromPage, 0) else { page = fromPage; pendingStart = fromPage }
    }

    fun pause() { paused = true; session++; aiJob?.cancel(); stopPlayer(); tts.stop(); loading = false }
    fun resume() { paused = false; speakPage(page, resumeAt) }
    fun stop() {
        active = false; paused = false; session++; pendingStart = null; sentence = ""; loading = false
        aiJob?.cancel(); stopPlayer(); tts.stop()
    }
    fun shutdown() { stop(); downloadJob?.cancel(); scope.cancel(); tts.shutdown() }

    /** Skips to the next or previous sentence. */
    fun skip(forward: Boolean) {
        if (!active) return
        val sayIdx = parts.indices.filter { parts[it] is Say }
        val target = if (forward) sayIdx.firstOrNull { it > resumeAt } else sayIdx.lastOrNull { it < resumeAt }
        when {
            target != null -> { paused = false; speakPage(page, target) }
            forward -> next(page)
            page > 0 -> { paused = false; speakPage(page - 1, 0) }
        }
    }

    private fun next(p: Int) { if (p + 1 < pageCount) speakPage(p + 1, 0) else stop() }

    private fun buildParts(blocks: List<Block>, ai: Boolean): List<Part> = buildSpeechParts(blocks, ai)

    private fun speakPage(p: Int, from: Int) {
        page = p
        onPageChange(p)
        session++
        val s = session
        tts.stop(); aiJob?.cancel(); stopPlayer()
        val ai = aiMode
        parts = buildParts(pageBlocks(p), ai)
        if (from == 0) resumeAt = 0
        if (parts.none { it is Say }) {
            // nothing to read on this page (e.g. an image): move on after a short pause
            main.postDelayed({ if (s == session && active && !paused) next(p) }, 600)
            return
        }
        if (ai) { speakPageAi(s, p, from); return }
        val rate = prefs.ttsRate; val pitch = prefs.ttsPitch
        for (i in from.coerceIn(0, parts.lastIndex)..parts.lastIndex) {
            val id = "$s:$p:$i"
            when (val part = parts[i]) {
                is Silence -> tts.playSilentUtterance((part.ms / rate.coerceAtLeast(0.5f)).toLong(), TextToSpeech.QUEUE_ADD, id)
                is Say -> {
                    // headings a little slower and lower, like a narrator announcing a chapter
                    tts.setSpeechRate(if (part.heading) rate * 0.88f else rate)
                    tts.setPitch(if (part.heading) pitch * 0.96f else pitch)
                    tts.speak(part.text, TextToSpeech.QUEUE_ADD, Bundle(), id)
                }
            }
        }
    }

    /** Natural voices: makes the audio a few pieces ahead while playing, so there are no gaps. */
    private fun speakPageAi(s: Int, p: Int, from: Int) {
        val myParts = parts
        val voice = aiVoiceNow()
        aiJob = scope.launch {
            val says = myParts.indices.filter { myParts[it] is Say && it >= from }
            // first time with this voice: download it once (shows progress), then everything runs on the phone
            if (!NeuralTts.isInstalled(app, voice)) {
                downloadProgress = 0f; loading = true
                val ok = withContext(Dispatchers.IO) { runCatching { NeuralTts.install(app, voice) { f -> main.post { if (downloadProgress != null) downloadProgress = f } } } }
                downloadProgress = null; loading = false
                if (ok.isFailure) {
                    error = "${ok.exceptionOrNull()?.message}. Using the phone's voice for now."
                    prefs.ttsMode = "phone"; speakPage(p, from); return@launch
                }
            }
            // start making this page's audio right away
            says.forEach { i -> audioFor(myParts[i] as Say, voice) }
            // and keep the next pages ready in the background
            downloadAhead(p + 1, 1)
            for (i in from.coerceIn(0, myParts.lastIndex)..myParts.lastIndex) {
                resumeAt = i
                when (val part = myParts[i]) {
                    is Silence -> delay((part.ms / aiSpeed()).toLong())
                    is Say -> {
                        sentence = part.text; if (part.heading) chapter = part.text
                        val job = audioFor(part, voice)
                        if (!job.isCompleted) loading = true
                        val res = job.await()
                        loading = false
                        val e = res.exceptionOrNull()
                        if (e == null) play(res.getOrThrow())
                        else {
                            if (!aiFailedOnce) { aiFailedOnce = true; error = "Natural voice couldn't read this part (${e.message?.take(80)}). Using the phone's voice for it." }
                            speakWithPhone(part)
                        }
                    }
                }
            }
            if (s == session && active && !paused) next(p)
        }
    }

    private suspend fun speakWithPhone(part: Say) {
        if (!ready) return
        val id = "w:${System.nanoTime()}"
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        waiting[id] = done
        tts.setSpeechRate(prefs.ttsRate); tts.setPitch(prefs.ttsPitch)
        tts.speak(part.text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
        try { done.await() } finally { waiting.remove(id) }
    }

    /** Plays a WAV file and waits until it has finished. */
    private suspend fun play(f: File) = kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
        stopPlayer()
        val mp = android.media.MediaPlayer()
        player = mp
        try {
            mp.setDataSource(f.absolutePath)
            mp.setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            mp.prepare()
            runCatching { mp.playbackParams = mp.playbackParams.setSpeed(aiSpeed()) }
            mp.setOnCompletionListener { if (cont.isActive) cont.resumeWith(Result.success(Unit)) }
            mp.setOnErrorListener { _, _, _ -> if (cont.isActive) cont.resumeWith(Result.success(Unit)); true }
            mp.start()
        } catch (e: Exception) {
            if (cont.isActive) cont.resumeWith(Result.success(Unit))
        }
        cont.invokeOnCancellation { main.post { if (player === mp) stopPlayer() } }
    }

    private fun stopPlayer() {
        player?.let { runCatching { it.stop() }; runCatching { it.release() } }
        player = null
    }

    companion object {
        private val abbreviations = setOf("mr", "mrs", "ms", "dr", "prof", "st", "vs", "etc", "e.g", "i.e", "dhr", "mevr", "bijv", "o.a", "nr", "ca", "jr", "sr", "fig", "blz", "p")

        /** Splits a paragraph into sentences (keeping "Mr. Smith" and "3.5" together). Long sentences are split at commas. */
        fun sentences(text: String): List<String> {
            val out = mutableListOf<String>()
            val sb = StringBuilder()
            var i = 0
            while (i < text.length) {
                val c = text[i]
                sb.append(c)
                if (c in ".!?…" ) {
                    while (i + 1 < text.length && text[i + 1] in ".!?…\"”’')") { i++; sb.append(text[i]) }
                    val nextIsSpace = i + 1 >= text.length || text[i + 1].isWhitespace()
                    val word = sb.toString().trimEnd('.', '!', '?', '…', '"', '”', '’', '\'', ')').substringAfterLast(' ').lowercase()
                    if (nextIsSpace && !(c == '.' && (word in abbreviations || word.length == 1 && word[0].isLetter()))) {
                        out += sb.toString().trim(); sb.setLength(0)
                    }
                }
                i++
            }
            if (sb.isNotBlank()) out += sb.toString().trim()
            val max = 280
            return out.filter { it.isNotBlank() }.flatMap { s ->
                if (s.length <= max) listOf(s) else {
                    val pieces = mutableListOf<String>(); val cur = StringBuilder()
                    for (w in s.split(Regex("(?<=[,;:])\\s+"))) {
                        if (cur.length + w.length > max && cur.isNotEmpty()) { pieces += cur.toString().trim(); cur.setLength(0) }
                        cur.append(w).append(' ')
                    }
                    if (cur.isNotBlank()) pieces += cur.toString().trim()
                    pieces.flatMap { if (it.length > 3900) it.chunked(3900) else listOf(it) }
                }
            }
        }

        /** Joins the lines of a page into readable text (re-joins words split with a hyphen). */
        fun joinLines(lines: List<TextLine>): String {
            val sb = StringBuilder()
            for (l in lines) {
                val t = l.text.trim()
                if (sb.endsWith("-") && t.firstOrNull()?.isLowerCase() == true) sb.setLength(sb.length - 1)
                else if (sb.isNotEmpty()) sb.append(' ')
                sb.append(t)
            }
            return sb.toString()
        }

        /** A friendly name for a voice, e.g. "Nederlands (Nederland) · Voice D · Natural · online". */
        fun label(v: Voice): String {
            val code = v.name.substringAfter("-x-", "").substringBefore("-").takeIf { it.isNotBlank() }?.uppercase()
                ?: v.name.substringAfterLast('#').substringAfterLast('-').take(8)
            val q = when {
                v.quality >= Voice.QUALITY_VERY_HIGH -> "Most natural"
                v.quality >= Voice.QUALITY_HIGH -> "Natural"
                v.quality >= Voice.QUALITY_NORMAL -> "Standard"
                else -> "Basic"
            }
            return "${v.locale.getDisplayName(v.locale).replaceFirstChar { it.uppercase() }} · $code · $q" +
                (if (v.isNetworkConnectionRequired) " · online" else "") +
                (if (v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) " · tap to download" else "")
        }
    }
}


internal sealed interface Part
internal data class Say(val text: String, val heading: Boolean) : Part
internal data class Silence(val ms: Long) : Part

/** Splits the blocks of a page into what is spoken and the pauses in between (same pieces for playing and downloading). */
internal fun buildSpeechParts(blocks: List<Block>, ai: Boolean): List<Part> {
        val out = mutableListOf<Part>()
        blocks.forEachIndexed { bi, b ->
            if (b.heading) {
                out += Silence(if (bi == 0) 500 else 900)
                out += Say(b.text.trimEnd('.', ':') + ".", true)
                out += Silence(1100)
            } else if (ai) {
                // Natural voices: a few sentences per piece (up to ~300 letters) = natural flow, and each piece is made quickly.
                // Only the first piece of a page is kept short, so speech starts quickly.
                val firstOfPage = out.none { it is Say }
                val sb = StringBuilder()
                val last = out.lastOrNull()
                if (last is Silence && out.size >= 2 && out[out.size - 2].let { it is Say && !it.heading } && !(firstOfPage)) {
                    // continue the previous piece if there is room (paragraph pause becomes a natural full stop)
                    val prev = out[out.size - 2] as Say
                    if (prev.text.length + b.text.length < 300) { out.removeAt(out.lastIndex); out.removeAt(out.lastIndex); sb.append(prev.text).append(' ') }
                }
                for (s in ReadAloud.sentences(b.text)) {
                    val limit = if (firstOfPage && out.none { it is Say }) 1 else 300
                    if (sb.isNotEmpty() && sb.length + s.length > limit) { out += Say(sb.toString().trim(), false); out += Silence(150); sb.setLength(0) }
                    sb.append(s).append(' ')
                }
                if (sb.isNotBlank()) out += Say(sb.toString().trim(), false)
                out += Silence(450)
            } else {
                ReadAloud.sentences(b.text).forEach { s -> out += Say(s, false); out += Silence(if (s.endsWith(",") || s.endsWith(";")) 120 else 260) }
                out += Silence(450)
            }
        }
        return out
    }

