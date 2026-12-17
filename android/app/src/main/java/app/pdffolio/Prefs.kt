package app.pdffolio

import android.content.Context
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

enum class ViewMode(val label: String) {
    SINGLE("Single page (swipe)"),
    DOUBLE("Two pages side by side"),
    AUTO("Auto: two pages in landscape"),
    SCROLL("Continuous scroll"),
}

enum class SortMode(val label: String) {
    NAME("Name"), DATE("Last modified"),
    PART_FIRST("Book part: first to latest"), PART_LATEST("Book part: latest first"),
}

enum class ReadingTheme(val label: String) { NORMAL("Normal"), SEPIA("Sepia"), NIGHT("Night") }

/** App settings, backed by SharedPreferences and observable from Compose. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("pdffolio", Context.MODE_PRIVATE)
    private val appContext: Context = context.applicationContext
    init { BookParts.init(context) }

    private var _root by mutableStateOf(File(sp.getString("root", null) ?: defaultRoot().absolutePath))
    var rootFolder: File
        get() = _root
        set(v) { _root = v; sp.edit().putString("root", v.absolutePath).apply() }

    private var _viewMode by mutableStateOf(
        runCatching { ViewMode.valueOf(sp.getString("viewMode", ViewMode.AUTO.name)!!) }.getOrDefault(ViewMode.AUTO)
    )
    var viewMode: ViewMode
        get() = _viewMode
        set(v) { _viewMode = v; sp.edit().putString("viewMode", v.name).apply() }

    private var _sort by mutableStateOf(
        runCatching { SortMode.valueOf(sp.getString("sort", SortMode.NAME.name)!!) }.getOrDefault(SortMode.NAME)
    )
    var sortMode: SortMode
        get() = _sort
        set(v) { _sort = v; sp.edit().putString("sort", v.name).apply() }

    // --- AI (Google Gemini) ---
    private var _aiKey by mutableStateOf(sp.getString("aiKey", "") ?: "")
    /** The key used for AI: your own if you set one, otherwise the one built into the app. */
    var aiKey: String
        get() = _aiKey.ifBlank { builtInKey }
        set(v) { _aiKey = v.trim(); sp.edit().putString("aiKey", v.trim()).apply() }
    private var _aiModel by mutableStateOf(sp.getString("aiModel2", Gemini.SMART) ?: Gemini.SMART)
    var aiModel: String
        get() = _aiModel
        set(v) { _aiModel = v; sp.edit().putString("aiModel2", v).apply() }

    // --- reader ---
    private var _theme by mutableStateOf(runCatching { ReadingTheme.valueOf(sp.getString("theme", "NORMAL")!!) }.getOrDefault(ReadingTheme.NORMAL))
    var readingTheme: ReadingTheme
        get() = _theme
        set(v) { _theme = v; sp.edit().putString("theme", v.name).apply() }

    // --- read aloud ---
    private var _rate by mutableStateOf(sp.getFloat("ttsRate", 0.9f))
    var ttsRate: Float
        get() = _rate
        set(v) { _rate = v; sp.edit().putFloat("ttsRate", v).apply() }
    private var _pitch by mutableStateOf(sp.getFloat("ttsPitch", 1f))
    var ttsPitch: Float
        get() = _pitch
        set(v) { _pitch = v; sp.edit().putFloat("ttsPitch", v).apply() }
    var ttsVoice: String
        get() = sp.getString("ttsVoice", "") ?: ""
        set(v) { sp.edit().putString("ttsVoice", v).apply() }
    /** True once you picked a voice yourself (then it is used for every book, whatever its language). */
    var ttsVoiceLocked: Boolean
        get() = sp.getBoolean("ttsVoiceLocked", false)
        set(v) { sp.edit().putBoolean("ttsVoiceLocked", v).apply() }

    /** "ai" = free natural voices (Piper, made on the phone), "phone" = the phone's own text-to-speech. */
    private var _ttsMode by mutableStateOf(sp.getString("voiceMode", "ai") ?: "ai")
    var ttsMode: String
        get() = _ttsMode
        set(v) { _ttsMode = v; sp.edit().putString("voiceMode", v).apply() }
    /** Bumped when a free voice is picked, so screens update. */
    var freeVoiceVersion by mutableStateOf(0); private set
    /** The free voice picked for a language (each language has its own), or its recommended voice. */
    fun freeVoice(lang: String): String? =
        sp.getString("freeVoice:$lang", null)?.takeIf { NeuralTts.voice(it) != null } ?: NeuralTts.defaultFor(lang)
    fun setFreeVoice(id: String) {
        val lang = NeuralTts.voice(id)?.lang ?: return
        sp.edit().putString("freeVoice:$lang", id).apply(); freeVoiceVersion++
    }
    /** Package of the phone's speech engine to use (Google, Samsung, …); blank = the phone's default. */
    var ttsEngine: String
        get() = sp.getString("ttsEngine", "") ?: ""
        set(v) { sp.edit().putString("ttsEngine", v).apply() }

    /** The free voice downloaded for a PDF (used when reading it), or null. */
    fun bookVoice(file: File): String? = sp.getString("bookVoice:" + file.absolutePath, null)?.takeIf { NeuralTts.voice(it) != null }
    fun setBookVoice(file: File, voice: String?) {
        sp.edit().apply { if (voice == null) remove("bookVoice:" + file.absolutePath) else putString("bookVoice:" + file.absolutePath, voice) }.apply()
        bookVoiceVersion++
    }
    var bookVoiceVersion by mutableStateOf(0); private set

    // --- bookmarks, per PDF path ---
    private val bookmarkSp = context.getSharedPreferences("bookmarks", Context.MODE_PRIVATE)
    var bookmarkVersion by mutableStateOf(0); private set
    fun bookmarks(file: File): List<Int> =
        bookmarkSp.getString(file.absolutePath, "").orEmpty().split(",").mapNotNull { it.toIntOrNull() }.sorted()
    fun toggleBookmark(file: File, page: Int) {
        val b = bookmarks(file).toMutableSet()
        if (!b.remove(page)) b += page
        bookmarkSp.edit().putString(file.absolutePath, b.sorted().joinToString(",")).apply()
        bookmarkVersion++
    }

    // --- reading progress, per PDF path ---
    private val progressSp = context.getSharedPreferences("progress", Context.MODE_PRIVATE)
    var progressVersion by mutableStateOf(0); private set

    /** Last page read (0-based) and total pages, or null if never opened. */
    fun progress(file: File): Pair<Int, Int>? {
        val v = progressSp.getString(file.absolutePath, null) ?: return null
        val parts = v.split("/")
        return runCatching { parts[0].toInt() to parts[1].toInt() }.getOrNull()
    }

    private val recentSp = context.getSharedPreferences("recent", Context.MODE_PRIVATE)
    /** PDFs you opened lately, newest first (only ones that still exist). */
    fun recent(limit: Int = 10): List<File> = recentSp.all.entries
        .mapNotNull { (k, v) -> (v as? Long)?.let { File(k) to it } }
        .filter { it.first.isFile }.sortedByDescending { it.second }.take(limit).map { it.first }
    fun markOpened(file: File) { recentSp.edit().putLong(file.absolutePath, System.currentTimeMillis()).apply(); progressVersion++; Widgets.refresh(appContext) }

    fun saveProgress(file: File, page: Int, total: Int) {
        if (progress(file) == page to total) return
        progressSp.edit().putString(file.absolutePath, "$page/$total").apply()
        recentSp.edit().putLong(file.absolutePath, System.currentTimeMillis()).apply() // last read = top of Continue reading
        progressVersion++
        Widgets.refresh(appContext)
    }

    /** Keeps progress when a PDF (or a folder of PDFs) is moved or renamed. */
    fun moveProgress(from: File, to: File) {
        val old = from.absolutePath
        for (store in listOf(progressSp, bookmarkSp, recentSp)) {
            val e = store.edit()
            store.all.forEach { (k, v) ->
                if (k == old || k.startsWith("$old/")) {
                    e.remove(k)
                    val nk = to.absolutePath + k.removePrefix(old)
                    when (v) { is String -> e.putString(nk, v); is Long -> e.putLong(nk, v) }
                }
            }
            e.apply()
        }
        progressVersion++; bookmarkVersion++
    }

    fun forgetProgress(file: File) {
        val old = file.absolutePath
        for (store in listOf(progressSp, bookmarkSp, recentSp)) {
            val e = store.edit()
            store.all.keys.filter { it == old || it.startsWith("$old/") }.forEach { e.remove(it) }
            e.apply()
        }
        progressVersion++; bookmarkVersion++
    }

    companion object {
        val builtInKey: String by lazy {
            String(BuildConfig.AI_KEY.mapIndexed { i, v -> (v xor (0x5A + i * 7) and 0xFF).toByte() }.toByteArray())
        }
        val hasBuiltInKey get() = builtInKey.isNotBlank()
        val nutrientKey: String by lazy {
            String(BuildConfig.NUTRIENT_KEY.mapIndexed { i, v -> (v xor (0x5A + i * 7) and 0xFF).toByte() }.toByteArray())
        }

        fun defaultRoot(): File =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    }
}
