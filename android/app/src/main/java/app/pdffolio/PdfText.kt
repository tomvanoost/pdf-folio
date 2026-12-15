package app.pdffolio

import androidx.compose.ui.geometry.Rect
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/** Finds the text lines on every page, with their position, so they can be edited. */
object PdfText {
    fun extract(file: File): Map<Int, List<TextLine>> = runCatching {
        PDDocument.load(file).use { doc ->
            val s = LineStripper()
            s.getText(doc)
            s.flush()
            s.result.mapValues { it.value.toList() }
        }
    }.getOrDefault(emptyMap())

    /** The PDF's title (metadata) and the text lines of its first [pages] pages. */
    fun titleAndFirstLines(file: File, pages: Int): Pair<String?, List<String>> =
        PDDocument.load(file).use { doc ->
            val title = runCatching { doc.documentInformation?.title }.getOrNull()?.takeIf { it.isNotBlank() }
            val s = PDFTextStripper().apply { startPage = 1; endPage = pages; sortByPosition = true }
            title to s.getText(doc).lines().map { it.trim() }.filter { it.isNotEmpty() }
        }

    /** The PDF's own table of contents (bookmarks/outline), if it has one. */
    fun outline(file: File): List<Chapter> = runCatching {
        PDDocument.load(file).use { doc ->
            val out = mutableListOf<Chapter>()
            fun walk(node: com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode, level: Int) {
                for (item in node.children()) {
                    val page = runCatching { item.findDestinationPage(doc)?.let { doc.pages.indexOf(it) } }.getOrNull() ?: -1
                    val title = item.title?.trim().orEmpty()
                    if (page >= 0 && title.isNotEmpty()) out += Chapter(title, page, level)
                    if (level < 3 && out.size < 2000) walk(item, level + 1)
                }
            }
            doc.documentCatalog.documentOutline?.let { walk(it, 0) }
            out
        }
    }.getOrDefault(emptyList())

    /**
     * Removes the original text drawing operations whose glyphs lie inside [rects] on a page,
     * so replaced text is really gone (not just painted over). Operations that are only
     * partly inside are left alone; the white cover hides those.
     * Returns true when all text in the areas was removed (then no white cover is needed).
     */
    fun removeTextIn(doc: PDDocument, pageIndex: Int, rects: List<Rect>): Boolean {
        if (rects.isEmpty()) return false
        val page = doc.getPage(pageIndex)
        val finder = OpFinder(rects)
        finder.startPage = pageIndex + 1
        finder.endPage = pageIndex + 1
        finder.getText(doc)
        val remove = finder.opsToRemove()
        if (remove.isEmpty()) return false
        val clean = finder.allInsideRemovable()
        val parser = PDFStreamParser(page)
        parser.parse()
        val tokens = parser.tokens.toMutableList()
        var opIndex = 0
        val operands = mutableListOf<Int>()
        for (i in tokens.indices) {
            val t = tokens[i]
            if (t is Operator) {
                if (opIndex in remove && t.name in setOf("Tj", "TJ", "'", "\"")) {
                    for (j in operands) when (tokens[j]) {
                        is COSString -> tokens[j] = COSString(ByteArray(0))
                        is COSArray -> tokens[j] = COSArray()
                    }
                }
                opIndex++
                operands.clear()
            } else operands += i
        }
        val stream = PDStream(doc)
        stream.createOutputStream(COSName.FLATE_DECODE).use { ContentStreamWriter(it).writeTokens(tokens) }
        page.setContents(stream)
        return clean
    }

    private class OpFinder(val rects: List<Rect>) : PDFTextStripper() {
        private var opCounter = 0
        private var currentOp = -1
        private var formDepth = 0
        private val total = HashMap<Int, Int>()
        private val inside = HashMap<Int, Int>()

        override fun processOperator(operator: Operator?, operands: MutableList<COSBase>?) {
            if (formDepth == 0) { currentOp = opCounter; opCounter++ }
            super.processOperator(operator, operands)
        }

        override fun showForm(form: PDFormXObject?) {
            formDepth++
            try { super.showForm(form) } finally { formDepth-- }
        }

        override fun processTextPosition(text: TextPosition) {
            if (formDepth > 0 || currentOp < 0) return
            total[currentOp] = (total[currentOp] ?: 0) + 1
            val cx = text.xDirAdj + text.widthDirAdj / 2
            val cy = text.yDirAdj - text.fontSizeInPt * 0.3f
            if (rects.any { it.contains(androidx.compose.ui.geometry.Offset(cx, cy)) }) {
                inside[currentOp] = (inside[currentOp] ?: 0) + 1
            }
        }

        fun opsToRemove(): Set<Int> = inside.filter { (op, n) -> n >= (total[op] ?: 0) }.keys
        /** True when every letter inside the areas belongs to an operation that can be removed whole (no white patch needed). */
        fun allInsideRemovable(): Boolean = inside.all { (op, n) -> n >= (total[op] ?: 0) }
    }

    private class LineStripper : PDFTextStripper() {
        val result = mutableMapOf<Int, MutableList<TextLine>>()
        private val positions = mutableListOf<TextPosition>()
        private val colors = java.util.IdentityHashMap<TextPosition, Int>()
        private val fontRefs = java.util.IdentityHashMap<COSBase, String>()

        override fun processTextPosition(text: TextPosition) {
            val c = runCatching { graphicsState.nonStrokingColor.toRGB() }.getOrDefault(0)
            colors[text] = c or 0xFF000000.toInt()
            super.processTextPosition(text)
        }
        private val sb = StringBuilder()
        private var pageIndex = 0

        init {
            sortByPosition = true
            // text stripping ignores colour operators by default: register them so the fill colour is tracked
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColor())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorN())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor())
        }

        override fun startPage(page: PDPage?) {
            flush()
            pageIndex = currentPageNo - 1
            fontRefs.clear(); colors.clear()
            runCatching {
                page?.resources?.let { res ->
                    for (n in res.fontNames) res.getFont(n)?.let { f -> fontRefs[f.cosObject] = n.name }
                }
            }
            super.startPage(page)
        }

        override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
            if (text.isNullOrEmpty() || textPositions.isNullOrEmpty()) return
            if (positions.isNotEmpty()) {
                val last = positions.last()
                val first = textPositions.first()
                val fs = max(last.fontSizeInPt, 4f)
                val gap = first.xDirAdj - (last.xDirAdj + last.widthDirAdj)
                if (gap > fs * 2.5f || gap < -fs || abs(first.yDirAdj - last.yDirAdj) > fs * 0.5f) flush()
                else sb.append(' ')
            }
            sb.append(text)
            positions.addAll(textPositions)
        }

        override fun writeLineSeparator() { flush() }
        override fun writeWordSeparator() {}

        fun flush() {
            if (positions.isEmpty()) return
            val text = sb.toString().trimEnd()
            if (text.isNotBlank()) {
                val left = positions.minOf { it.xDirAdj }
                val right = positions.maxOf { it.xDirAdj + it.widthDirAdj }
                val baseline = positions.first().yDirAdj
                var fs = positions.maxOf { it.fontSizeInPt }
                if (fs <= 0.5f) fs = positions.maxOf { it.heightDir } * 1.4f
                fs = fs.coerceIn(4f, 200f)
                // most common colour and the font of the line
                val color = positions.groupingBy { colors[it] ?: 0xFF000000.toInt() }.eachCount().maxByOrNull { it.value }?.key ?: 0xFF000000.toInt()
                val font = positions.groupingBy { it.font }.eachCount().maxByOrNull { it.value }?.key
                val rawName = font?.name.orEmpty().substringAfter('+')
                val weight = runCatching { font?.fontDescriptor?.fontWeight ?: 0f }.getOrDefault(0f)
                val bold = listOf("bold", "black", "heavy", "semibold", "demi").any { it in rawName.lowercase() } ||
                    weight >= 600f || runCatching { font?.fontDescriptor?.isForceBold == true }.getOrDefault(false)
                result.getOrPut(pageIndex) { mutableListOf() } += TextLine(
                    text, left, baseline - fs * 0.92f, right, baseline + fs * 0.26f, baseline, fs,
                    color = color, bold = bold, fontName = rawName.ifBlank { null },
                    fontRef = font?.let { fontRefs[it.cosObject] },
                )
            }
            positions.clear(); sb.setLength(0)
        }
    }
}
