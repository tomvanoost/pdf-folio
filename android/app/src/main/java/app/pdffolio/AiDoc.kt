package app.pdffolio

import android.content.Context
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ChatMsg(val fromUser: Boolean, val text: String, val isError: Boolean = false)

/** Talks to Google's Gemini API. The key is only stored on the phone (Settings). */
object Gemini {
    const val FAST = "gemini-flash-lite-latest"
    const val SMART = "gemini-3-flash-preview"
    /** Tried in order when a model is busy or unavailable. */
    private val SMART_CHAIN = listOf("gemini-3-flash-preview", "gemini-3.5-flash", "gemini-flash-latest", "gemini-flash-lite-latest")

    private val SYSTEM = """
You are the AI designer inside a PDF app. The user tells you what the PDF should be, or what to change,
and you return the whole PDF as JSON. Your #1 job: do EXACTLY what the user asks, and make it look great.

Answer ONLY with JSON:
{"reply": "1-2 short sentences in the user's language: what you did",
 "document": {
   "pageSize": "A4" | "A4_LANDSCAPE" | "LETTER" | "A5",
   "font": "SANS" | "SERIF" | "MONO" | "HAND" | "SCRIPT" | "CLASSIC",
   "accentColor": "#RRGGBB",        (headings, table headers, bullets, panels)
   "textColor": "#RRGGBB",          (normal text, default #222222)
   "pageColor": "#RRGGBB",          (page background, default #FFFFFF)
   "baseSize": 11,                  (normal text size in pt)
   "margins": "narrow" | "normal" | "wide",
   "header": "text at the top of every page" (optional),
   "footer": "text at the bottom of every page" (optional),
   "pageNumbers": true | false,
   "fitOnePage": true | false,      (true for flyers, posters, invitations, cards: everything is shrunk to fit on one page)
   "blocks": [ ...in reading order, top to bottom... ]
 }}

Block types:
 {"type":"banner","text":"...","subtitle":"..."}   full-width coloured band edge to edge with big text; perfect as the top of a flyer, poster, invitation or cover
 {"type":"title","text":"..."}
 {"type":"subtitle","text":"..."}
 {"type":"heading","text":"...","level":1|2|3}
 {"type":"paragraph","text":"..."}
 {"type":"bullets","items":["...","..."]}
 {"type":"numbered","items":["...","..."]}
 {"type":"checklist","items":["...","..."]}        tick boxes (things to bring, to-do lists)
 {"type":"keyValue","items":[["Label","Value"],...]}   (when/where details, contact details, invoice info)
 {"type":"cards","items":[{"title":"...","text":"..."},...]}   2-3 panels side by side (features, prices, steps, team)
 {"type":"table","header":["...",...],"rows":[["...",...],...]}
 {"type":"box","title":"...","text":"..."}          coloured panel (highlighted info)
 {"type":"quote","text":"..."}
 {"type":"signature","text":"Name / role under the line"}
 {"type":"divider"}
 {"type":"spacer","height":24}
 {"type":"pageBreak"}

EVERY block may also have these style fields. ALL of them really work, so use them for every visual request:
 "size": number in pt (text 11, heading 18, title 26-40; "big" ≈ 36-48, "huge" ≈ 60-80),
 "color": "#RRGGBB" (text colour),
 "background": "#RRGGBB" (fill behind the block; for box, banner and cards this is the panel colour),
 "align": "left" | "center" | "right" | "justify",
 "bold": true | false,
 "font": one of the font names above.
Inline: **bold** for emphasis, "\n" for a new line.

How to follow the user:
- Do what the latest message asks, precisely and completely. Several requests in one message: do all of them.
- When asked to change one thing, change ONLY that. Keep every other block exactly as it was (same text, order and styles).
- "at the top / bottom / after X / before Y": put it exactly there in the blocks list.
- Use the user's own words and details (names, dates, times, prices, places, phone numbers) exactly; never invent other facts.
  Use the user's own title (e.g. "Ethan wordt 13!") rather than a made-up slogan.
- Write in the language the user writes in.
- Always return the COMPLETE document. Never "..." or placeholders.
- Never use emoji or special symbols: the PDF fonts cannot show them. Use words, colours and panels instead.
- Pages and page numbers are laid out automatically; never write coordinates.
- If something is impossible (photos, pictures), do the closest thing with colour and layout, and say so briefly in "reply".

How to make it look great:
- Pick colours that fit the subject: one strong accent colour plus 1-2 matching colours, good contrast
  (white text on dark backgrounds, dark text on light backgrounds).
- Flyers, posters, invitations: start with a "banner", use big centred text, "box"/"cards" for the key info,
  generous spacing, and fill the page (no big empty half page).
- Documents, letters, reports, CVs: clean and calm: title, clear headings, short paragraphs, keyValue for details, tables for numbers.
- Make it feel professional and complete: real, specific, well-written content.
""".trimIndent()

    private class Busy(msg: String) : IOException(msg)

    /** Sends the conversation, retrying when Google is busy; returns the reply and the full new document. */
    fun chat(key: String, model: String, history: List<ChatMsg>, current: JSONObject?): Pair<String, JSONObject> {
        val chain = if (model == FAST) listOf(FAST, SMART) else (listOf(model) + SMART_CHAIN).distinct()
        var last: IOException? = null
        for ((i, m) in chain.withIndex()) {
            try { return chatOnce(key, m, history, current) }
            catch (e: Busy) { last = e; Thread.sleep(if (i == 0) 1500 else 500) }
            catch (e: java.net.SocketTimeoutException) { last = IOException("timeout") }
        }
        throw IOException("Google's AI is very busy right now. Please try again in a minute.", last)
    }

    private fun chatOnce(key: String, model: String, history: List<ChatMsg>, current: JSONObject?): Pair<String, JSONObject> {
        val today = java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale.getDefault()).format(java.util.Date())
        val sys = SYSTEM + "\nToday's date is $today." + "\n\nCurrent document JSON (edit this):\n" + (current?.toString() ?: "(empty, this is a new PDF)")
        val contents = JSONArray()
        history.forEach { m ->
            contents.put(JSONObject().put("role", if (m.fromUser) "user" else "model")
                .put("parts", JSONArray().put(JSONObject().put("text", m.text))))
        }
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0.4)
                .put("thinkingConfig", JSONObject().put("thinkingLevel", if (model.contains("pro")) "low" else "medium")))
        val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 20_000
            conn.readTimeout = 75_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", key.trim())
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 429 || code == 500 || code == 503 || code == 404 ||
                (code == 400 && text.contains("no longer available"))) throw Busy("busy $code")
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text.take(200))
                throw IOException(if (code == 400 || code == 403) "The API key was not accepted: $msg" else "Gemini error $code: $msg")
            }
            val parts = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
            val out = (0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") }
            return parse(out)
        } finally { conn.disconnect() }
    }

    fun parse(raw: String): Pair<String, JSONObject> {
        val s = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = s.indexOf('{'); val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) throw IOException("The AI answer could not be read. Please try again.")
        val obj = JSONObject(s.substring(start, end + 1))
        val doc = obj.optJSONObject("document") ?: if (obj.has("blocks")) obj else throw IOException("The AI did not send a document. Try rephrasing.")
        return obj.optString("reply", "Done.") to doc
    }
}

/** Remembers the AI chat and document next to a PDF, so you can keep chatting later. */
object AiStore {
    private fun file(ctx: Context, pdf: File): File {
        val h = MessageDigest.getInstance("SHA-1").digest(pdf.absolutePath.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(ctx.filesDir, "ai/$h.json")
    }
    fun has(ctx: Context, pdf: File) = file(ctx, pdf).exists()
    fun load(ctx: Context, pdf: File): Pair<JSONObject?, List<ChatMsg>> = runCatching {
        val o = JSONObject(file(ctx, pdf).readText())
        val chat = o.optJSONArray("chat") ?: JSONArray()
        o.optJSONObject("document") to (0 until chat.length()).map {
            val m = chat.getJSONObject(it); ChatMsg(m.getBoolean("user"), m.getString("text"))
        }
    }.getOrDefault(null to emptyList())
    fun save(ctx: Context, pdf: File, doc: JSONObject?, chat: List<ChatMsg>) {
        val f = file(ctx, pdf); f.parentFile?.mkdirs()
        val arr = JSONArray(); chat.forEach { arr.put(JSONObject().put("user", it.fromUser).put("text", it.text)) }
        f.writeText(JSONObject().put("document", doc ?: JSONObject()).put("chat", arr).toString())
    }
    fun move(ctx: Context, from: File, to: File) {
        val f = file(ctx, from); if (f.exists()) { val t = file(ctx, to); t.parentFile?.mkdirs(); f.renameTo(t) }
    }
}

/** Lays out an AI document (flowing blocks) into real PDF pages. */
object AiLayout {
    private class Fnt(val regular: PDType0Font, val bold: PDType0Font, val fakeBold: Boolean)
    private data class Word(val text: String, val bold: Boolean)

    private val emoji = Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE00}-\\x{FE0F}\\x{200D}\\x{20E3}\\x{E0020}-\\x{E007F}]")

    /** Removes emoji (the PDF fonts can't draw them; they would show up as "?"). */
    fun stripEmoji(v: Any?): Any? = when (v) {
        is String -> v.replace(emoji, "").replace(Regex("[ \\t]{2,}"), " ").trim()
        is JSONObject -> JSONObject().also { o -> v.keys().forEach { k -> o.put(k, stripEmoji(v.get(k))) } }
        is JSONArray -> JSONArray().also { a -> for (i in 0 until v.length()) a.put(stripEmoji(v.get(i))) }
        else -> v
    }

    fun render(ctx: Context, rawSpec: JSONObject, out: File, fallbackSize: PDRectangle = PDRectangle.A4) {
        val spec = stripEmoji(rawSpec) as JSONObject
        var pages = renderOnce(ctx, spec, out, fallbackSize)
        // Flyers etc.: shrink everything a little until it fits on one page.
        val oneWanted = spec.optBoolean("fitOnePage", false) && (0 until (spec.optJSONArray("blocks")?.length() ?: 0)).none {
            spec.optJSONArray("blocks")?.optJSONObject(it)?.optString("type") == "pageBreak"
        }
        var f = 1f
        while (oneWanted && pages > 1 && f > 0.45f) {
            f *= 0.88f
            pages = renderOnce(ctx, scaled(spec, f), out, fallbackSize)
        }
    }

    /** A copy of the document with all text sizes and spaces multiplied by [f]. */
    private fun scaled(spec: JSONObject, f: Float): JSONObject {
        val o = JSONObject(spec.toString())
        val base = o.optDouble("baseSize", 11.0).toFloat()
        o.put("baseSize", (base * f).toDouble())
        val blocks = o.optJSONArray("blocks") ?: return o
        for (i in 0 until blocks.length()) {
            val b = blocks.optJSONObject(i) ?: continue
            val def = when (b.optString("type")) {
                "title" -> 26f; "subtitle" -> 14f; "banner" -> 34f; "quote" -> 12f; "box" -> base + 0.5f; "table" -> 10f
                "heading" -> when (b.optInt("level", 1)) { 1 -> 18f; 2 -> 14.5f; else -> 12.5f }
                else -> base
            }
            b.put("size", (b.optDouble("size", def.toDouble()) * f))
            if (b.has("height")) b.put("height", b.optDouble("height") * f * f)
        }
        return o
    }

    private fun renderOnce(ctx: Context, spec: JSONObject, out: File, fallbackSize: PDRectangle): Int {
        return PDDocument().use { doc ->
            val font = runCatching { PdfFont.valueOf(spec.optString("font", "SANS")) }.getOrDefault(PdfFont.SANS)
            val f = Fnt(
                ctx.assets.open(font.asset(false)).use { PDType0Font.load(doc, it) },
                ctx.assets.open(font.asset(true)).use { PDType0Font.load(doc, it) },
                font.bold == null,
            )
            val size = when (spec.optString("pageSize")) {
                "A4" -> PDRectangle.A4; "A4_LANDSCAPE" -> PDRectangle(PDRectangle.A4.height, PDRectangle.A4.width)
                "LETTER" -> PDRectangle.LETTER; "A5" -> PDRectangle.A5; else -> fallbackSize
            }
            val accent = parseColor(spec.optString("accentColor"), 0xC62828)
            Writer(doc, f, size, accent, ctx).apply {
                textColor = parseColor(spec.optString("textColor"), 0x222222)
                pageColor = parseColor(spec.optString("pageColor"), 0xFFFFFF)
                baseSize = spec.optDouble("baseSize", 11.0).toFloat().coerceIn(7f, 24f)
                header = spec.optString("header").takeIf { it.isNotBlank() }
                footer = spec.optString("footer").takeIf { it.isNotBlank() }
                margin = when (spec.optString("margins")) { "narrow" -> 32f; "wide" -> 80f; else -> margin }
                val blocks = spec.optJSONArray("blocks") ?: JSONArray()
                for (i in 0 until blocks.length()) blocks.optJSONObject(i)?.let { block(it) }
                finish(spec.optBoolean("pageNumbers", false))
            }
            doc.save(out)
            doc.numberOfPages
        }
    }

    private fun parseColor(s: String, def: Int): Int =
        runCatching { s.removePrefix("#").toInt(16) and 0xFFFFFF }.getOrDefault(def)

    private class Writer(val doc: PDDocument, var f: Fnt, val size: PDRectangle, val accent: Int, val ctx: Context) {
        var margin = if (size.width < 450) 40f else 56f
        val width get() = size.width - 2 * margin
        var textColor = 0x222222
        var pageColor = 0xFFFFFF
        var baseSize = 11f
        var header: String? = null
        var footer: String? = null
        val docFont = f
        private val fontCache = HashMap<PdfFont, Fnt>()
        fun fontFor(name: String?): Fnt {
            val pf = name?.let { n -> runCatching { PdfFont.valueOf(n) }.getOrNull() } ?: return docFont
            return fontCache.getOrPut(pf) {
                Fnt(ctx.assets.open(pf.asset(false)).use { PDType0Font.load(doc, it) },
                    ctx.assets.open(pf.asset(true)).use { PDType0Font.load(doc, it) }, pf.bold == null)
            }
        }
        var page: PDPage? = null
        var cs: PDPageContentStream? = null
        var y = 0f // distance from top

        fun newPage() {
            cs?.close()
            val p = PDPage(size); doc.addPage(p); page = p
            cs = PDPageContentStream(doc, p)
            if (pageColor != 0xFFFFFF) cs!!.apply {
                rgb(pageColor) { r, g, b -> setNonStrokingColor(r, g, b) }; addRect(0f, 0f, size.width, size.height); fill()
            }
            y = margin
        }
        fun ensure(h: Float) { if (cs == null || y + h > size.height - margin) newPage() }
        fun top(yTop: Float) = size.height - yTop

        fun rgb(c: Int, then: (Float, Float, Float) -> Unit) =
            then(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f)
        fun roundRect(c: PDPageContentStream, x: Float, yb: Float, w: Float, h: Float, r0: Float) {
            val r = minOf(r0, w / 2, h / 2); val k = 0.5523f * r
            c.moveTo(x + r, yb); c.lineTo(x + w - r, yb); c.curveTo(x + w - r + k, yb, x + w, yb + r - k, x + w, yb + r)
            c.lineTo(x + w, yb + h - r); c.curveTo(x + w, yb + h - r + k, x + w - r + k, yb + h, x + w - r, yb + h)
            c.lineTo(x + r, yb + h); c.curveTo(x + r - k, yb + h, x, yb + h - r + k, x, yb + h - r)
            c.lineTo(x, yb + r); c.curveTo(x, yb + r - k, x + r - k, yb, x + r, yb); c.closePath()
        }
        fun isDark(c: Int): Boolean { val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255; return r * 0.299 + g * 0.587 + b * 0.114 < 150 }
        fun mix(c: Int, t: Float): Int { // tint toward white
            val r = ((c shr 16) and 255); val g = ((c shr 8) and 255); val b = c and 255
            return (((r + (255 - r) * t).toInt()) shl 16) or (((g + (255 - g) * t).toInt()) shl 8) or (b + (255 - b) * t).toInt()
        }

        fun font(bold: Boolean) = if (bold) f.bold else f.regular
        private val cleanCache = HashMap<String, String>()
        fun clean(s: String, bold: Boolean) = cleanCache.getOrPut(System.identityHashCode(f).toString() + (if (bold) "b:" else "r:") + s) { PdfWriter.sanitizeFor(s, font(bold)) }
        fun w(s: String, bold: Boolean, sz: Float) = runCatching { font(bold).getStringWidth(clean(s, bold)) / 1000f * sz }.getOrDefault(s.length * sz * 0.5f)

        fun words(text: String, allBold: Boolean): List<List<Word>> =
            text.split("\n").map { line ->
                val out = mutableListOf<Word>()
                line.split("**").forEachIndexed { i, seg ->
                    seg.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { out += Word(it, allBold || i % 2 == 1) }
                }
                out
            }

        /** Breaks text into lines that fit [maxW]. */
        fun wrap(text: String, sz: Float, maxW: Float, bold: Boolean): List<List<Word>> {
            val lines = mutableListOf<List<Word>>()
            for (para in words(text, bold)) {
                var cur = mutableListOf<Word>(); var cw = 0f
                for (wd in para) {
                    val ww = w(wd.text, wd.bold, sz); val sp = if (cur.isEmpty()) 0f else w(" ", false, sz)
                    if (cur.isNotEmpty() && cw + sp + ww > maxW) { lines += cur; cur = mutableListOf(); cw = 0f }
                    cur += wd; cw += (if (cur.size > 1) w(" ", false, sz) else 0f) + ww
                }
                lines += cur
            }
            return lines
        }

        fun drawLine(line: List<Word>, x: Float, baselineTop: Float, sz: Float, color: Int, maxW: Float, align: String, last: Boolean) {
            val c = cs!!
            val space = w(" ", false, sz)
            val total = line.sumOf { w(it.text, it.bold, sz).toDouble() }.toFloat() + space * (line.size - 1).coerceAtLeast(0)
            var gap = space
            var cx = when (align) {
                "center" -> x + (maxW - total) / 2
                "right" -> x + maxW - total
                else -> x
            }
            if (align == "justify" && !last && line.size > 1) gap = space + (maxW - total) / (line.size - 1)
            rgb(color) { r, g, b -> c.setNonStrokingColor(r, g, b); c.setStrokingColor(r, g, b) }
            for (wd in line) {
                c.beginText()
                c.setFont(font(wd.bold), sz)
                if (wd.bold && f.fakeBold) { c.setLineWidth(sz * 0.035f); c.setRenderingMode(RenderingMode.FILL_STROKE) }
                else c.setRenderingMode(RenderingMode.FILL)
                c.newLineAtOffset(cx, top(baselineTop))
                c.showText(clean(wd.text, wd.bold))
                c.endText()
                cx += w(wd.text, wd.bold, sz) + gap
            }
        }

        fun text(t: String, sz: Float, color: Int, bold: Boolean = false, align: String = "left",
                 x: Float = margin, maxW: Float = width, leading: Float = 1.4f, after: Float = sz * 0.6f, background: Int? = null) {
            val lines = wrap(t, sz, maxW, bold)
            lines.forEachIndexed { i, line ->
                ensure(sz * leading)
                if (background != null) cs!!.apply {
                    rgb(background) { r, g, b -> setNonStrokingColor(r, g, b) }
                    addRect(x - 8f, top(y + sz * leading + (if (i == lines.lastIndex) 4f else 0f)), maxW + 16f, sz * leading + (if (i == 0) 4f else 0f) + (if (i == lines.lastIndex) 4f else 0f)); fill()
                }
                drawLine(line, x, y + sz, sz, color, maxW, align, i == lines.lastIndex)
                y += sz * leading
            }
            y += after
        }

        fun block(b: JSONObject) {
            f = fontFor(b.optString("font").takeIf { it.isNotBlank() })
            try { styledBlock(b) } finally { f = docFont }
        }

        private fun styledBlock(b: JSONObject) {
            val dark = textColor
            val sizeOv = if (b.has("size")) b.optDouble("size", 0.0).toFloat().takeIf { it > 0 }?.coerceIn(5f, 160f) else null
            val colorOv = b.optString("color").takeIf { it.isNotBlank() }?.let { parseColor(it, dark) }
            val bg = b.optString("background").takeIf { it.isNotBlank() }?.let { parseColor(it, 0xFFFFFF) }
            val alignOv = b.optString("align").takeIf { it in setOf("left", "center", "right", "justify") }
            val boldOv = if (b.has("bold")) b.optBoolean("bold") else null
            when (b.optString("type")) {
                "title" -> {
                    val sz = sizeOv ?: 26f
                    val align = alignOv ?: "left"
                    ensure(sz * 2.5f)
                    if (bg != null) y += 6f
                    text(b.optString("text"), sz, colorOv ?: accent, bold = boldOv ?: true, align = align, leading = 1.2f, after = 6f, background = bg)
                    val barX = when (align) { "center" -> margin + width / 2 - 30f; "right" -> margin + width - 60f; else -> margin }
                    if (bg == null) cs!!.apply { rgb(colorOv ?: accent) { r, g, bb -> setNonStrokingColor(r, g, bb) }; addRect(barX, top(y + 3f), 60f, 3f); fill() }
                    y += 18f
                }
                "subtitle" -> text(b.optString("text"), sizeOv ?: 14f, colorOv ?: if (isDark(pageColor)) 0xBBBBBB else 0x666666, bold = boldOv ?: false,
                    align = alignOv ?: "left", after = 14f, background = bg)
                "heading" -> {
                    val lvl = b.optInt("level", 1).coerceIn(1, 3)
                    val sz = sizeOv ?: when (lvl) { 1 -> 18f; 2 -> 14.5f; else -> 12.5f }
                    y += if (lvl == 1) 10f else 6f
                    ensure(sz * 3.5f) // keep heading with the next lines
                    text(b.optString("text"), sz, colorOv ?: if (lvl == 1) accent else dark, bold = boldOv ?: true,
                        align = alignOv ?: "left", leading = 1.25f, after = 6f, background = bg)
                }
                "paragraph" -> text(b.optString("text"), sizeOv ?: baseSize, colorOv ?: dark, bold = boldOv ?: false,
                    align = alignOv ?: "left", after = 8f, background = bg)
                "keyValue" -> {
                    val items = b.optJSONArray("items") ?: JSONArray()
                    val sz = sizeOv ?: baseSize
                    val pairs = (0 until items.length()).mapNotNull { i ->
                        items.optJSONArray(i)?.let { it.optString(0) to it.optString(1) }
                            ?: items.optJSONObject(i)?.let { o -> o.optString("label", o.optString("key")) to o.optString("value") }
                    }
                    val labelW = (pairs.maxOfOrNull { w(it.first, true, sz) } ?: 0f).coerceAtMost(width * 0.4f) + 14f
                    pairs.forEach { (k, v) ->
                        ensure(sz * 1.4f)
                        val y0 = y; val p0 = page
                        text(v, sz, colorOv ?: dark, x = margin + labelW, maxW = width - labelW, after = 2f)
                        if (page == p0) wrap(k, sz, labelW - 10f, true).firstOrNull()?.let { drawLine(it, margin, y0 + sz, sz, colorOv ?: accent, labelW - 10f, "left", true) }
                    }
                    y += 8f
                }
                "bullets", "numbered" -> {
                    val items = b.optJSONArray("items") ?: JSONArray()
                    for (i in 0 until items.length()) {
                        val mark = if (b.optString("type") == "bullets") (if (PdfWriter.sanitizeFor("•", f.regular) == "•") "•" else "-") else "${i + 1}."
                        ensure(11f * 1.4f)
                        val markY = y
                        val p = page
                        text(items.optString(i), sizeOv ?: baseSize, colorOv ?: dark, bold = boldOv ?: false, x = margin + 20f, maxW = width - 20f, after = 3f)
                        if (page == p) cs!!.apply {
                            rgb(accent) { r, g, bb -> setNonStrokingColor(r, g, bb) }
                            val ms = sizeOv ?: baseSize
                            beginText(); setFont(f.bold, ms); newLineAtOffset(margin + 4f, top(markY + ms)); showText(mark); endText()
                        }
                    }
                    y += 6f
                }
                "quote" -> {
                    val startY = y; val p0 = page
                    text(b.optString("text"), sizeOv ?: 12f, colorOv ?: if (isDark(pageColor)) 0xBBBBBB else 0x555555, bold = boldOv ?: false, align = alignOv ?: "left", x = margin + 16f, maxW = width - 16f, after = 0f)
                    if (page == p0) cs!!.apply { rgb(accent) { r, g, bb -> setNonStrokingColor(r, g, bb) }; addRect(margin, top(y), 3f, y - startY); fill() }
                    y += 10f
                }
                "box" -> {
                    // a coloured panel: uses the block's own background/colour/size/alignment when given
                    val sz = sizeOv ?: (baseSize + 0.5f)
                    val titleSz = (sz * 1.15f).coerceAtLeast(sz + 1f)
                    val pad = (sz * 1.1f).coerceIn(10f, 28f)
                    val fill = bg ?: mix(accent, 0.88f)
                    val strong = isDark(fill)
                    val bodyColor = colorOv ?: if (strong) 0xFFFFFF else dark
                    val titleColor = colorOv ?: if (strong) 0xFFFFFF else accent
                    val align = alignOv ?: "left"
                    val title = b.optString("title")
                    val innerW = width - 2 * pad - (if (bg == null) 4f else 0f)
                    val titleLines = if (title.isNotBlank()) wrap(title, titleSz, innerW, true) else emptyList()
                    val bodyLines = if (b.optString("text").isNotBlank()) wrap(b.optString("text"), sz, innerW, boldOv ?: false) else emptyList()
                    val h = pad * 2 + titleLines.size * titleSz * 1.3f + (if (titleLines.isNotEmpty() && bodyLines.isNotEmpty()) 4f else 0f) + bodyLines.size * sz * 1.4f
                    ensure(minOf(h, size.height - 2 * margin))
                    cs!!.apply {
                        rgb(fill) { r, g, bb -> setNonStrokingColor(r, g, bb) }; roundRect(this, margin, top(y + h), width, h, 8f); fill()
                        if (bg == null) { rgb(accent) { r, g, bb -> setNonStrokingColor(r, g, bb) }; addRect(margin, top(y + h - 6f), 4f, h - 12f); fill() }
                    }
                    val x = margin + pad + (if (bg == null) 4f else 0f)
                    y += pad
                    if (titleLines.isNotEmpty()) text(title, titleSz, titleColor, bold = true, align = align, x = x, maxW = innerW, leading = 1.3f, after = if (bodyLines.isNotEmpty()) 4f else 0f)
                    if (bodyLines.isNotEmpty()) text(b.optString("text"), sz, bodyColor, bold = boldOv ?: false, align = align, x = x, maxW = innerW, after = 0f)
                    y += pad + 10f
                }
                "banner" -> {
                    // full-width coloured band from edge to edge, with big text: for flyer and poster headers
                    val sz = sizeOv ?: 34f
                    val fill = bg ?: accent
                    val fg = colorOv ?: if (isDark(fill)) 0xFFFFFF else dark
                    val sub = b.optString("subtitle")
                    val lines = wrap(b.optString("text"), sz, width, boldOv ?: true)
                    val subSz = (sz * 0.42f).coerceAtLeast(11f)
                    val subLines = if (sub.isNotBlank()) wrap(sub, subSz, width, false) else emptyList()
                    val padV = sz * 0.7f
                    val h = padV * 2 + lines.size * sz * 1.15f + (if (subLines.isNotEmpty()) 6f + subLines.size * subSz * 1.35f else 0f)
                    val atTop = cs == null || y <= margin + 0.5f
                    ensure(h)
                    val y0 = if (atTop) 0f else y
                    cs!!.apply { rgb(fill) { r, g, bb -> setNonStrokingColor(r, g, bb) }; addRect(0f, top(y0 + h), size.width, h); fill() }
                    y = y0 + padV
                    text(b.optString("text"), sz, fg, bold = boldOv ?: true, align = alignOv ?: "center", leading = 1.15f, after = 0f)
                    if (subLines.isNotEmpty()) { y += 6f; text(sub, subSz, fg, align = alignOv ?: "center", leading = 1.35f, after = 0f) }
                    y = y0 + h + 22f
                }
                "cards" -> {
                    // 2–3 side-by-side panels (features, prices, steps)
                    val items = b.optJSONArray("items") ?: JSONArray()
                    val n = items.length().coerceAtMost(12)
                    if (n == 0) return
                    val perRow = if (n == 4) 2 else minOf(n, 3)
                    val gap = 10f
                    val cw = (width - gap * (perRow - 1)) / perRow
                    val sz = sizeOv ?: (baseSize - 0.5f).coerceAtLeast(8f)
                    val pad = 10f
                    val fill = bg ?: mix(accent, 0.9f)
                    val strong = isDark(fill)
                    for (rowStart in 0 until n step perRow) {
                        val cells = (rowStart until minOf(n, rowStart + perRow)).map { items.optJSONObject(it) ?: JSONObject().put("text", items.optString(it)) }
                        val heights = cells.map { c ->
                            val t = wrap(c.optString("title"), sz * 1.25f, cw - 2 * pad, true).let { if (c.optString("title").isBlank()) emptyList() else it }
                            val body = wrap(c.optString("text"), sz, cw - 2 * pad, false).let { if (c.optString("text").isBlank()) emptyList() else it }
                            pad * 2 + t.size * sz * 1.25f * 1.3f + body.size * sz * 1.4f + (if (t.isNotEmpty() && body.isNotEmpty()) 4f else 0f)
                        }
                        val h = heights.max()
                        ensure(h)
                        val y0 = y
                        cells.forEachIndexed { i, c ->
                            val x = margin + i * (cw + gap)
                            cs!!.apply { rgb(fill) { r, g, bb -> setNonStrokingColor(r, g, bb) }; roundRect(this, x, top(y0 + h), cw, h, 8f); fill() }
                            y = y0 + pad
                            if (c.optString("title").isNotBlank()) text(c.optString("title"), sz * 1.25f, colorOv ?: if (strong) 0xFFFFFF else accent, bold = true,
                                align = alignOv ?: "left", x = x + pad, maxW = cw - 2 * pad, leading = 1.3f, after = 4f)
                            if (c.optString("text").isNotBlank()) text(c.optString("text"), sz, if (strong) 0xFFFFFF else dark, align = alignOv ?: "left",
                                x = x + pad, maxW = cw - 2 * pad, after = 0f)
                        }
                        y = y0 + h + gap
                    }
                    y += 6f
                }
                "checklist" -> {
                    val items = b.optJSONArray("items") ?: JSONArray()
                    val sz = sizeOv ?: baseSize
                    for (i in 0 until items.length()) {
                        ensure(sz * 1.6f)
                        val y0 = y; val p = page
                        text(items.optString(i), sz, colorOv ?: dark, x = margin + sz * 1.8f, maxW = width - sz * 1.8f, after = 4f)
                        if (page == p) cs!!.apply {
                            rgb(accent) { r, g, bb -> setStrokingColor(r, g, bb) }; setLineWidth(1.2f)
                            addRect(margin + 2f, top(y0 + sz * 1.05f), sz * 0.9f, sz * 0.9f); stroke()
                        }
                    }
                    y += 6f
                }
                "signature" -> {
                    val sz = sizeOv ?: baseSize
                    ensure(sz * 5)
                    y += sz * 2.5f
                    cs!!.apply { setStrokingColor(0.4f, 0.4f, 0.4f); setLineWidth(0.8f); moveTo(margin, top(y)); lineTo(margin + minOf(220f, width), top(y)); stroke() }
                    y += 4f
                    text(b.optString("text", "Signature"), sz * 0.9f, colorOv ?: 0x666666, after = 10f)
                }
                "table" -> table(b)
                "divider" -> { ensure(16f); y += 6f; cs!!.apply { setStrokingColor(0.8f, 0.8f, 0.8f); setLineWidth(0.8f); moveTo(margin, top(y)); lineTo(margin + width, top(y)); stroke() }; y += 10f }
                "spacer" -> y += b.optDouble("height", 20.0).toFloat().coerceIn(0f, 400f)
                "pageBreak" -> newPage()
                else -> b.optString("text").takeIf { it.isNotBlank() }?.let { text(it, sizeOv ?: baseSize, colorOv ?: dark, align = alignOv ?: "left") }
            }
        }

        fun table(b: JSONObject) {
            val header = b.optJSONArray("header")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            val rowsArr = b.optJSONArray("rows") ?: JSONArray()
            val rows = (0 until rowsArr.length()).map { r -> rowsArr.optJSONArray(r)?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList() }
            val cols = maxOf(header?.size ?: 0, rows.maxOfOrNull { it.size } ?: 0)
            if (cols == 0) return
            val sz = if (b.has("size")) b.optDouble("size", 10.0).toFloat().coerceIn(6f, 20f) else if (cols > 5) 9f else 10f
            val pad = 6f
            // column widths by content, within limits
            val want = (0 until cols).map { c ->
                ((listOfNotNull(header?.getOrNull(c)) + rows.mapNotNull { it.getOrNull(c) })
                    .maxOfOrNull { w(it, true, sz) } ?: 20f).coerceIn(40f, width * 0.6f)
            }
            val scale = width / want.sum()
            val cw = want.map { it * scale }
            fun row(cells: List<String>, isHeader: Boolean, zebra: Boolean) {
                val wrapped = (0 until cols).map { c -> wrap(cells.getOrElse(c) { "" }, sz, cw[c] - 2 * pad, isHeader) }
                val h = wrapped.maxOf { it.size } * sz * 1.35f + 2 * pad
                ensure(h)
                val c0 = cs!!
                if (isHeader || zebra) {
                    rgb(if (isHeader) accent else mix(accent, 0.94f)) { r, g, bb -> c0.setNonStrokingColor(r, g, bb) }
                    c0.addRect(margin, top(y + h), width, h); c0.fill()
                }
                var x = margin
                for (c in 0 until cols) {
                    wrapped[c].forEachIndexed { i, line ->
                        drawLine(line, x + pad, y + pad + sz + i * sz * 1.35f, sz, if (isHeader) 0xFFFFFF else 0x222222, cw[c] - 2 * pad, "left", true)
                    }
                    x += cw[c]
                }
                c0.setStrokingColor(0.85f, 0.85f, 0.85f); c0.setLineWidth(0.5f)
                c0.moveTo(margin, top(y + h)); c0.lineTo(margin + width, top(y + h)); c0.stroke()
                y += h
            }
            y += 4f
            header?.let { row(it, true, false) }
            rows.forEachIndexed { i, r -> row(r, false, i % 2 == 1) }
            y += 12f
        }

        fun finish(pageNumbers: Boolean) {
            if (cs == null) newPage()
            cs?.close(); cs = null
            f = docFont
            if (header != null || footer != null) for (i in 0 until doc.numberOfPages) {
                PDPageContentStream(doc, doc.getPage(i), PDPageContentStream.AppendMode.APPEND, true, true).use { c ->
                    c.setNonStrokingColor(0.45f, 0.45f, 0.45f)
                    header?.let { h -> c.beginText(); c.setFont(f.regular, 9f); c.newLineAtOffset(margin, size.height - margin / 2 - 4f); c.showText(clean(h.replace("\n", " "), false)); c.endText() }
                    footer?.let { ft -> c.beginText(); c.setFont(f.regular, 9f); c.newLineAtOffset(margin, margin / 2); c.showText(clean(ft.replace("\n", " "), false)); c.endText() }
                }
            }
            if (!pageNumbers) return
            val n = doc.numberOfPages
            for (i in 0 until n) {
                PDPageContentStream(doc, doc.getPage(i), PDPageContentStream.AppendMode.APPEND, true, true).use { c ->
                    val label = "${i + 1} / $n"
                    c.setNonStrokingColor(0.5f, 0.5f, 0.5f)
                    c.beginText(); c.setFont(f.regular, 9f)
                    c.newLineAtOffset(if (footer != null) size.width - margin - w(label, false, 9f) else size.width / 2 - w(label, false, 9f) / 2, margin / 2)
                    c.showText(label); c.endText()
                }
            }
        }
    }
}
