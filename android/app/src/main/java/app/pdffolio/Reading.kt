package app.pdffolio

import android.content.Context
import java.io.File
import java.text.Normalizer

/** A piece of a page for reading aloud: a title/chapter heading, or a paragraph of body text. */
data class Block(val heading: Boolean, val text: String)

/** A chapter or section found in the document (for the contents list and read aloud). */
data class Chapter(val title: String, val page: Int, val level: Int = 0)

/**
 * Works out the structure of a document from its text lines: which lines are headings
 * (bigger or bold text, "Chapter 3", "Hoofdstuk 2", "Part II", …), where paragraphs start,
 * and which lines are page numbers or running headers that shouldn't be read out.
 */
object DocStructure {
    private val NUM = "(\\d{1,3}|[ivxlc]{1,7}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|" +
        "thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|een|twee|drie|vier|vijf|zes|zeven|acht|negen|tien|" +
        "elf|twaalf|dertien|veertien|vijftien|zestien|zeventien|achttien|negentien|twintig|first|second|third|eerste|tweede|derde)"
    private const val WORDS = "chapter|hoofdstuk|chapitre|kapitel|cap[ií]tulo|capitolo|part|deel|book|boek|section|sectie|act|episode|aflevering"
    /** "Chapter 3", "Hoofdstuk drie: De reis", "PART II" — at the start of a line. */
    val chapterStart = Regex("^($WORDS)\\s+$NUM\\b[.:\\-–—]?", RegexOption.IGNORE_CASE)
    private val namedSection = Regex(
        "^(prologue|proloog|prolog|epilogue|epiloog|epilog|introduction|inleiding|preface|voorwoord|foreword|afterword|nawoord|" +
            "contents|inhoud|inhoudsopgave|table of contents|appendix|bijlage|acknowledg(e)?ments|dankwoord|conclusion|conclusie|summary|samenvatting)\\b.{0,50}$",
        RegexOption.IGNORE_CASE,
    )
    private val pageNumber = Regex("^(page|pagina|p\\.)?\\s*\\d{1,4}(\\s*(of|/|van)\\s*\\d{1,4})?$|^[-–—]\\s*\\d{1,4}\\s*[-–—]$|^[ivxlc]{1,6}$", RegexOption.IGNORE_CASE)

    data class Result(val pages: Map<Int, List<Block>>, val chapters: List<Chapter>)

    fun analyze(lines: Map<Int, List<TextLine>>): Result {
        val all = lines.values.flatten()
        if (all.isEmpty()) return Result(emptyMap(), emptyList())
        val body = bodySize(all)
        val boldBody = all.sumOf { if (it.bold) it.text.length else 0 } > all.sumOf { it.text.length } / 2
        val furniture = runningHeaders(lines)
        // "says" in the book's language, for speech bubbles ("Hi! says Ethan")
        val says = when (language(all.take(600).joinToString(" ") { it.text })) { "nl" -> "zegt"; "de" -> "sagt"; "fr" -> "dit"; "es" -> "dice"; else -> "says" }
        val pages = mutableMapOf<Int, List<Block>>()
        val chapters = mutableListOf<Chapter>()
        for ((p, raw) in lines.toSortedMap()) {
            val ls = raw.sortedWith(compareBy({ it.top }, { it.left }))
            val blocks = mutableListOf<Block>()
            val para = StringBuilder()
            var heading = StringBuilder()
            var prev: TextLine? = null
            val maxRight = ls.maxOfOrNull { it.right } ?: 0f
            // the name above a speech bubble: said after the message ("… Geen mens kan dat! zegt de verkoper.")
            var speakerName: String? = null
            fun flushPara() {
                if (para.isNotBlank()) {
                    var t = para.toString().trim()
                    speakerName?.let { n ->
                        t = when (t.last()) {
                            '.' -> t.dropLast(1) + ", $says $n."
                            '!', '?', '…' -> "$t $says $n."
                            else -> "$t, $says $n."
                        }
                    }
                    blocks += Block(false, t)
                }
                para.setLength(0); speakerName = null
            }
            fun flushHeading() {
                val h = heading.toString().trim()
                if (h.isNotEmpty()) {
                    blocks += Block(true, h)
                    chapters += Chapter(h.take(90), p, if (chapterStart.containsMatchIn(h) || namedSection.matches(h)) 0 else 1)
                }
                heading = StringBuilder()
            }
            ls.forEachIndexed { i, l ->
                val t = l.text.trim()
                if (t.isEmpty()) return@forEachIndexed
                val big = l.fontSize >= body * 1.25f
                val edge = i < 2 || i >= ls.size - 2
                if (edge && !big && (pageNumber.matches(t) || norm(t) in furniture)) return@forEachIndexed
                val short = t.length <= 90
                val isHeading = short && (
                    (big && (t.count { it.isLetterOrDigit() } >= 2 || t.all { it.isDigit() }) && !(t.last() in ".!?," && !chapterStart.containsMatchIn(t)) && !(speaker(t) && (l.fontSize < body * 1.6f || !t.contains(' ')))) ||
                        chapterStart.matches(t) || (chapterStart.containsMatchIn(t) && t.length <= 60 && !t.endsWith(",")) ||
                        namedSection.matches(t) && t.length <= 40 ||
                        (l.bold && !boldBody && !speaker(t) && t.length <= 70 && !t.endsWith(".") && !t.endsWith(",") && t.split(' ').size in 2..10 &&
                            l.fontSize >= body * 0.95f && (prev == null || l.top - prev!!.bottom > l.fontSize * 0.4f))
                    )
                // "Chapter 1 I was on a computer…" on one line: split off the chapter label.
                val inline = if (!isHeading && t.length > 60) chapterStart.find(t)?.takeIf { it.range.first == 0 } else null
                when {
                    isHeading -> {
                        flushPara()
                        if (heading.isNotEmpty()) heading.append(if (heading.last().isLetterOrDigit()) ". " else " ")
                        heading.append(t)
                    }
                    inline != null -> {
                        flushPara(); flushHeading()
                        heading.append(inline.value.trimEnd('.', ':', '-', '–', '—')); flushHeading()
                        para.append(t.substring(inline.range.last + 1).trim())
                    }
                    else -> {
                        flushHeading()
                        val pv = prev
                        val newPara = pv != null && para.isNotEmpty() && (
                            l.top - pv.bottom > l.fontSize * 0.9f || speakerName == null && (
                                (pv.text.trimEnd().lastOrNull() in setOf('.', '!', '?', '"', '”', ':') && pv.right < maxRight - body * 4) ||
                                (l.left - pv.left > body * 1.2f && pv.text.trimEnd().lastOrNull() in setOf('.', '!', '?', '"', '”')))
                            )
                        if (newPara) flushPara()
                        if (para.endsWith("-") && t.firstOrNull()?.isLowerCase() == true) para.setLength(para.length - 1)
                        else if (para.isNotEmpty()) para.append(' ')
                        // a name above a speech bubble ("MILA", "DE VERKOPER") is said after the message
                        if (speaker(t)) { flushPara(); speakerName = t.lowercase().replaceFirstChar { it.uppercase() } }
                        else para.append(t)
                    }
                }
                prev = l
            }
            flushHeading(); flushPara()
            pages[p] = blocks
        }
        // A heading on almost every page is a running title, not a chapter.
        val counts = chapters.groupingBy { norm(it.title) }.eachCount()
        val pageCount = lines.size
        val real = chapters.filter { (counts[norm(it.title)] ?: 0) <= maxOf(2, pageCount / 4) }
        return Result(pages, real)
    }

    /** A name in capitals (one to three words), like the speaker above a speech bubble. */
    private fun speaker(t: String) = t.length in 2..30 && t.split(' ').size <= 3 && t.any { it.isLetter() } &&
        t.all { it.isUpperCase() || it == '-' || it == ' ' || it == '.' || it == '\'' } && !chapterStart.containsMatchIn(t) && !namedSection.matches(t)

    /** The most common text size (weighted by amount of text). */
    fun bodySize(all: List<TextLine>): Float {
        val bySize = all.groupBy { (it.fontSize * 2).toInt() / 2f }.mapValues { e -> e.value.sumOf { it.text.length } }
        return bySize.maxByOrNull { it.value }?.key?.coerceAtLeast(4f) ?: 11f
    }

    /** Lines that repeat at the top or bottom of many pages (book title, author, …). */
    private fun runningHeaders(lines: Map<Int, List<TextLine>>): Set<String> {
        if (lines.size < 4) return emptySet()
        val seen = mutableMapOf<String, Int>()
        for (ls in lines.values) {
            val sorted = ls.sortedBy { it.top }
            (sorted.take(2) + sorted.takeLast(2)).map { norm(it.text) }.filter { it.isNotEmpty() }.toSet().forEach { seen[it] = (seen[it] ?: 0) + 1 }
        }
        return seen.filter { it.value >= 3 && it.value >= lines.size * 0.3 }.keys
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[0-9ivxlc]+$|^[0-9]+"), "").replace(Regex("[^\\p{L}]+"), " ").trim()

    /** Rough language guess for picking a voice: "nl", "en", "de", "fr" or "es". */
    fun language(text: String): String {
        val words = text.lowercase().split(Regex("[^\\p{L}]+")).take(4000)
        val sets = mapOf(
            "nl" to setOf("de", "het", "een", "en", "van", "ik", "niet", "dat", "is", "op", "je", "zijn", "met", "voor", "maar", "wat", "naar", "ook"),
            "en" to setOf("the", "and", "of", "to", "a", "is", "i", "that", "it", "was", "you", "he", "she", "with", "for", "but", "what", "this"),
            "de" to setOf("der", "die", "das", "und", "ist", "nicht", "ich", "ein", "eine", "zu", "mit", "auf", "sie", "es"),
            "fr" to setOf("le", "la", "les", "et", "est", "un", "une", "je", "pas", "que", "des", "du", "dans", "il", "elle"),
            "es" to setOf("el", "la", "los", "las", "y", "es", "un", "una", "que", "no", "de", "en", "por", "con"),
        )
        val score = sets.mapValues { (_, s) -> words.count { it in s } }
        return score.maxByOrNull { it.value }?.takeIf { it.value > 3 }?.key ?: "en"
    }
}

/**
 * Finds which part of a book series a PDF is: "Part 2", "Deel 3", "Book II", "Volume 4", "… 2.pdf".
 * Looks at the file name first, then the PDF's title, then the first pages. No number means part 1.
 */
object BookParts {
    data class Info(val series: String, val part: Int, val found: Boolean)

    private val words = mapOf(
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        "eleven" to 11, "twelve" to 12, "first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5, "sixth" to 6,
        "een" to 1, "twee" to 2, "drie" to 3, "vier" to 4, "vijf" to 5, "zes" to 6, "zeven" to 7, "acht" to 8, "negen" to 9, "tien" to 10,
        "elf" to 11, "twaalf" to 12, "eerste" to 1, "tweede" to 2, "derde" to 3, "vierde" to 4, "vijfde" to 5,
    )
    private const val NUM = "(\\d{1,3}|[ivxlc]{1,7}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|" +
        "een|twee|drie|vier|vijf|zes|zeven|acht|negen|tien|elf|twaalf)"
    private val labelled = Regex(
        "(?:^|[\\s_\\-.(\\[#,])(?:part|pt|deel|dl|volume|vol|book|boek|tome|tomo|band|bd|episode|ep|nr|no|number|nummer|#)\\.?\\s*$NUM(?=$|[\\s_\\-.)\\]:,])",
        RegexOption.IGNORE_CASE,
    )
    private val ordinal = Regex("(?:^|[\\s_\\-(])(first|second|third|fourth|fifth|eerste|tweede|derde|vierde|vijfde)\\s+(?:part|book|volume|deel|boek)\\b", RegexOption.IGNORE_CASE)
    private val trailing = Regex("[\\s_\\-(#]+(\\d{1,2}|[ivx]{1,4})\\)?$", RegexOption.IGNORE_CASE)
    private val leading = Regex("^(\\d{1,2})\\s*[-._)]\\s+")

    fun toNumber(s: String): Int? {
        val l = s.lowercase()
        l.toIntOrNull()?.let { return it.takeIf { n -> n in 1..999 } }
        words[l]?.let { return it }
        if (l.all { it in "ivxlc" }) return roman(l)
        return null
    }

    private fun roman(s: String): Int? {
        val v = mapOf('i' to 1, 'v' to 5, 'x' to 10, 'l' to 50, 'c' to 100)
        var total = 0
        for (i in s.indices) {
            val a = v[s[i]] ?: return null
            val b = if (i + 1 < s.length) v[s[i + 1]] ?: 0 else 0
            total += if (a < b) -a else a
        }
        return total.takeIf { it in 1..399 }
    }

    /** Part number in a title or file name, and the name with the part removed (to group a series). */
    fun fromTitle(title: String): Pair<String, Int?> {
        val t = title.replace('_', ' ').trim()
        // The series name is what comes before the part number ("Wings of Fire 2 - The Lost Heir" -> "wings of fire").
        fun key(m: MatchResult): String {
            val before = seriesKey(t.substring(0, m.range.first))
            return before.ifBlank { seriesKey(t.removeRange(m.range)) }
        }
        labelled.find(t)?.let { m -> toNumber(m.groupValues[1])?.let { return key(m) to it } }
        ordinal.find(t)?.let { m -> words[m.groupValues[1].lowercase()]?.let { return key(m) to it } }
        trailing.find(t)?.let { m -> toNumber(m.groupValues[1])?.let { return key(m) to it } }
        Regex("\\s(\\d{1,2})\\s*[-–—:]\\s").find(t)?.let { m -> toNumber(m.groupValues[1])?.let { return key(m) to it } }
        leading.find(t)?.let { m -> toNumber(m.groupValues[1])?.let { return seriesKey(t.removeRange(m.range)) to it } }
        return seriesKey(t) to null
    }

    /** Part number found in the first pages ("Part Two", "Deel 3", "Book II" on its own line). */
    fun fromText(firstLines: List<String>): Int? {
        val re = Regex("^(?:part|deel|book|boek|volume|tome|band)\\s+$NUM$", RegexOption.IGNORE_CASE)
        for (l in firstLines) {
            val t = l.trim().trimEnd('.', ':')
            if (t.length > 30) continue
            re.find(t)?.let { m -> toNumber(m.groupValues[1])?.let { return it } }
            ordinal.find(" $t")?.let { m -> words[m.groupValues[1].lowercase()]?.let { return it } }
        }
        return null
    }

    fun seriesKey(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").lowercase()
        .replace(Regex("\\b(the|de|het|een|a|an)\\b"), " ")
        .replace(Regex("[^a-z0-9]+"), " ").trim()

    // --- cache of what was found inside the PDFs (the file name needs no cache) ---
    private var sp: android.content.SharedPreferences? = null
    private val mem = mutableMapOf<String, Int?>()
    fun init(ctx: Context) { if (sp == null) sp = ctx.getSharedPreferences("parts", Context.MODE_PRIVATE) }

    private fun cacheKey(f: File) = f.absolutePath + "|" + f.lastModified()

    /** Part info using the name and whatever is already cached about the content. */
    fun quick(f: File): Info {
        val (series, n) = fromTitle(f.nameWithoutExtension)
        if (n != null) return Info(series, n, true)
        val cached = cachedContent(f)
        return if (cached != null && cached > 0) Info(series, cached, true) else Info(series, 1, false)
    }

    private fun cachedContent(f: File): Int? {
        val k = cacheKey(f)
        if (k in mem) return mem[k]
        val v = sp?.getInt(k, -1)?.takeIf { it >= 0 }
        if (v != null) mem[k] = v
        return v
    }

    fun needsScan(f: File) = fromTitle(f.nameWithoutExtension).second == null && cachedContent(f) == null

    /** Reads the PDF's title and first pages (slow: call off the main thread). Returns true if it found a part number. */
    fun scan(f: File): Boolean {
        val n = runCatching { PdfText.titleAndFirstLines(f, 3) }.getOrNull()?.let { (title, lines) ->
            title?.let { fromTitle(it).second } ?: fromText(lines)
        }
        val k = cacheKey(f)
        mem[k] = n ?: 0
        sp?.edit()?.putInt(k, n ?: 0)?.apply()
        return n != null
    }

    /**
     * Which series each PDF belongs to. A PDF without a number joins a series when its name starts with
     * that series' name ("Wings of Fire - The Dragonet Prophecy" joins "Wings of Fire 2 - The Lost Heir").
     */
    fun groups(files: List<File>): Map<File, String> {
        val info = files.associateWith { quick(it) }
        val seriesNames = info.values.filter { it.found && it.series.isNotBlank() }.map { it.series }.toSet()
        return files.associateWith { f ->
            val i = info[f]!!
            val key = i.series.ifBlank { seriesKey(f.nameWithoutExtension) }
            seriesNames.filter { key == it || key.startsWith("$it ") }.minByOrNull { it.length } ?: key.ifBlank { f.name.lowercase() }
        }
    }

    /** Sorts PDFs by series, then part (first → latest, or latest → first). */
    fun sort(files: List<File>, latestFirst: Boolean): List<File> {
        val info = files.associateWith { quick(it) }
        val group = groups(files)
        val seriesOrder = compareBy<File> { group[it]!! }
        val partOrder = if (latestFirst) compareByDescending<File> { info[it]!!.part } else compareBy { info[it]!!.part }
        return files.sortedWith(seriesOrder.then(partOrder).thenBy { it.name.lowercase() })
    }

    /** Whether the PDF belongs to a series: a part number was found, or another PDF in the list has the same name. */
    fun inSeries(f: File, siblings: List<File>, groups: Map<File, String> = groups(siblings + f)): Boolean {
        if (quick(f).found) return true
        val g = groups[f] ?: return false
        return siblings.any { it != f && groups[it] == g && quick(it).found }
    }
}
