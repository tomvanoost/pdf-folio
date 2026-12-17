package app.pdffolio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/**
 * Read along: which sentence of the PDF an audiobook is saying at each moment.
 * New audiobooks remember exact times while they are made; for older ones the times are estimated from the PDF.
 */
object ReadAlong {
    data class Cue(val startMs: Long, val endMs: Long, val page: Int, val text: String)

    /** One spoken piece of a chapter (or a pause, when [text] is null). */
    data class Piece(val page: Int, val text: String?, val ms: Long)

    fun timingFile(chapter: File) = File(chapter.parentFile, ".timing-${chapter.nameWithoutExtension}.json")

    fun load(chapter: File): List<Cue>? = runCatching {
        val a = JSONArray(timingFile(chapter).readText())
        (0 until a.length()).map { i -> a.getJSONObject(i).let { Cue(it.getLong("s"), it.getLong("e"), it.getInt("p"), it.getString("t")) } }
    }.getOrNull()

    fun save(chapter: File, cues: List<Cue>) {
        val a = JSONArray()
        cues.forEach { a.put(JSONObject().put("s", it.startMs).put("e", it.endMs).put("p", it.page).put("t", it.text)) }
        runCatching { timingFile(chapter).writeText(a.toString()) }
    }

    /** Splits a spoken piece into sentences, sharing its time by length. */
    fun split(page: Int, text: String, start: Long, end: Long): List<Cue> {
        val parts = ReadAloud.sentences(text).ifEmpty { listOf(text) }
        val weights = parts.map { it.length + 8 }
        val total = weights.sum().toDouble()
        var t = start.toDouble()
        return parts.mapIndexed { i, s ->
            val e = t + (end - start) * weights[i] / total
            Cue(t.toLong(), e.toLong(), page, s).also { t = e }
        }
    }

    /** Times for a chapter, from its pieces: pauses take their known length, speech shares the rest by length. */
    fun estimate(pieces: List<Piece>, durationMs: Long, leadMs: Long = 400, tailMs: Long = 800): List<Cue> {
        val pauses = leadMs + tailMs + pieces.filter { it.text == null }.sumOf { it.ms }
        val chars = pieces.sumOf { it.text?.length ?: 0 }.coerceAtLeast(1)
        val speech = (durationMs - pauses).coerceAtLeast(durationMs * 3 / 10)
        val perChar = speech.toDouble() / chars
        var t = leadMs.toDouble()
        val out = mutableListOf<Cue>()
        for (p in pieces) {
            if (p.text == null) { t += p.ms; continue }
            val e = t + p.text.length * perChar
            out += split(p.page, p.text, t.toLong(), e.toLong()); t = e
        }
        return out
    }

    /** The cue being spoken at [ms], if any (the last one that started). */
    fun at(cues: List<Cue>, ms: Long): Cue? {
        var lo = 0; var hi = cues.lastIndex; var found = -1
        while (lo <= hi) { val m = (lo + hi) / 2; if (cues[m].startMs <= ms) { found = m; lo = m + 1 } else hi = m - 1 }
        return cues.getOrNull(found)
    }

    /**
     * Times for every chapter of an older audiobook, rebuilt from its PDF the same way it was made, and remembered.
     * [lines] is the PDF's text; [durations] the chapter lengths.
     */
    fun estimateBook(folder: File, chapters: List<File>, durations: List<Long>, pdf: File, lines: Map<Int, List<TextLine>>) {
        val analysis = DocStructure.analyze(lines)
        val pageCount = (lines.keys.maxOrNull() ?: -1) + 1
        val secs = Audiobooks.sections(pdf, analysis, pageCount)
        chapters.forEachIndexed { i, ch ->
            if (timingFile(ch).exists()) return@forEachIndexed
            val n = Regex("^(\\d+)").find(ch.name)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEachIndexed
            val sec = secs.getOrNull(n - 1) ?: return@forEachIndexed
            val pieces = piecesFor(sec, analysis)
            val d = durations.getOrNull(i) ?: 0L
            if (d > 0 && pieces.any { it.text != null }) save(ch, estimate(pieces, d))
        }
    }

    /** The spoken pieces of a chapter: exactly what the audiobook maker says, page by page. */
    fun piecesFor(sec: Audiobooks.Section, analysis: DocStructure.Result): List<Piece> =
        (sec.from until sec.to).flatMap { p ->
            buildSpeechParts(analysis.pages[p].orEmpty(), true).map { part ->
                when (part) { is Say -> Piece(p, part.text, 0); is Silence -> Piece(p, null, part.ms) }
            }
        }

    // ---- finding the sentence on the page ----

    private fun key(s: String): String = buildString(s.length) {
        for (ch in s) {
            val base = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD).firstOrNull() ?: ch
            if (base.isLetterOrDigit()) append(base.lowercaseChar())
        }
    }

    /** The lines of a page that hold [sentence] (matched on letters and digits only, so line breaks and hyphens don't matter). */
    fun linesFor(lines: List<TextLine>, sentence: String): List<TextLine> {
        if (lines.isEmpty()) return emptyList()
        val starts = IntArray(lines.size)
        val sb = StringBuilder()
        lines.forEachIndexed { i, l -> starts[i] = sb.length; sb.append(key(l.text)) }
        val page = sb.toString()
        val want = key(sentence)
        if (want.length < 2) return emptyList()
        var from = page.indexOf(want)
        var to = if (from >= 0) from + want.length else -1
        if (from < 0) {
            // the PDF's text and the spoken text differ a little: find where it starts and where it ends
            val head = want.take(24); val tail = want.takeLast(24)
            from = page.indexOf(head)
            val end = if (from >= 0) page.indexOf(tail, from) else page.indexOf(tail)
            if (from < 0 && end < 0) return emptyList()
            if (from < 0) from = (end + tail.length - want.length).coerceAtLeast(0)
            to = if (end >= 0) end + tail.length else (from + want.length).coerceAtMost(page.length)
        }
        return lines.filterIndexed { i, _ ->
            val s = starts[i]; val e = if (i + 1 < lines.size) starts[i + 1] else page.length
            e > from && s < to
        }
    }
}

/** Places you saved in an audiobook, with a note. */
object AudiobookBookmarks {
    data class Mark(val chapter: Int, val positionMs: Long, val note: String, val created: Long)

    private fun file(folder: File) = File(folder, ".bookmarks")

    fun list(folder: File): List<Mark> = runCatching {
        val a = JSONArray(file(folder).readText())
        (0 until a.length()).map { i -> a.getJSONObject(i).let { Mark(it.getInt("chapter"), it.getLong("ms"), it.optString("note"), it.optLong("created")) } }
    }.getOrDefault(emptyList()).sortedWith(compareBy({ it.chapter }, { it.positionMs }))

    private fun write(folder: File, marks: List<Mark>) {
        val a = JSONArray()
        marks.forEach { a.put(JSONObject().put("chapter", it.chapter).put("ms", it.positionMs).put("note", it.note).put("created", it.created)) }
        file(folder).writeText(a.toString())
    }

    @Synchronized fun add(folder: File, mark: Mark) = write(folder, list(folder) + mark)
    @Synchronized fun remove(folder: File, mark: Mark) = write(folder, list(folder).filterNot { it == mark })
    @Synchronized fun update(folder: File, old: Mark, note: String) = write(folder, list(folder).map { if (it == old) it.copy(note = note) else it })
}
