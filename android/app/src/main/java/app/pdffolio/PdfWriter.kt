package app.pdffolio

import android.content.Context
import android.graphics.Bitmap
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.util.Matrix
import java.io.File

/** Burns editor items into the PDF with PdfBox. */
object PdfWriter {

    /** Applies [items] to [work] in place. */
    fun applyToFile(ctx: Context, work: File, items: List<EditItem>) {
        if (items.isEmpty()) return
        val tmp = File(work.path + ".tmp")
        PDDocument.load(work).use { doc ->
            doc.isAllSecurityToBeRemoved = true
            apply(ctx, doc, items)
            doc.save(tmp)
        }
        replace(tmp, work)
    }

    /** Runs a structural change (add/delete/rotate page) on [work] in place. */
    fun modify(work: File, block: (PDDocument) -> Unit) {
        val tmp = File(work.path + ".tmp")
        PDDocument.load(work).use { doc ->
            doc.isAllSecurityToBeRemoved = true
            block(doc)
            doc.save(tmp)
        }
        replace(tmp, work)
    }

    /**
     * Writes a copy of [work] with the original words of changed lines taken out, for the editor to show.
     * Returns the covers that still need a white patch (text that couldn't be removed cleanly).
     */
    fun previewWithout(work: File, out: File, covers: Map<Int, List<androidx.compose.ui.geometry.Rect>>): Set<androidx.compose.ui.geometry.Rect> {
        val patches = mutableSetOf<androidx.compose.ui.geometry.Rect>()
        PDDocument.load(work).use { doc ->
            doc.isAllSecurityToBeRemoved = true
            for ((p, rs) in covers) {
                if (p !in 0 until doc.numberOfPages) continue
                for (r in rs) if (!runCatching { PdfText.removeTextIn(doc, p, listOf(r)) }.getOrDefault(false)) patches += r
            }
            doc.save(out)
        }
        return patches
    }

    private fun replace(tmp: File, target: File) {
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true); tmp.delete()
        }
    }

    private fun apply(ctx: Context, doc: PDDocument, items: List<EditItem>) {
        val fonts = HashMap<String, PDType0Font>()
        fun font(t: TextItem) = fonts.getOrPut(t.font.asset(t.bold)) {
            ctx.assets.open(t.font.asset(t.bold)).use { PDType0Font.load(doc, it) }
        }
        items.groupBy { it.page }.forEach { (pageIndex, pageItems) ->
            if (pageIndex !in 0 until doc.numberOfPages) return@forEach
            val covers = pageItems.filterIsInstance<TextItem>().mapNotNull { it.cover }
            // Take the old words out of the page. Only where that isn't fully possible is a white patch painted
            // (so changed text on a photo or coloured background stays on that background).
            val patches = covers.filterNot { r -> runCatching { PdfText.removeTextIn(doc, pageIndex, listOf(r)) }.getOrDefault(false) }
            val page = doc.getPage(pageIndex)
            PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                val hd = setupDisplaySpace(page, cs)
                // White covers for changed text first, so new text goes on top.
                patches.forEach { r ->
                    cs.setNonStrokingColor(1f, 1f, 1f)
                    cs.addRect(r.left, hd - r.bottom, r.width, r.height)
                    cs.fill()
                }
                for (item in pageItems) {
                    cs.saveGraphicsState()
                    when (item) {
                        is TextItem -> drawText(cs, item, hd, font(item), originalFont(page, item))
                        is ImageItem -> drawImage(doc, cs, item, hd)
                        is InkItem -> drawInk(cs, item, hd)
                        is BoxItem -> drawBox(cs, item, hd)
                        is ShapeItem -> drawShape(cs, item, hd)
                    }
                    cs.restoreGraphicsState()
                }
            }
        }
    }

    /**
     * Sets a transform so we can draw in "display" space: x to the right, y up,
     * origin at the bottom-left of the page as the user sees it (handles /Rotate and the crop box).
     * Returns the display height.
     */
    private fun setupDisplaySpace(page: PDPage, cs: PDPageContentStream): Float {
        val box = page.cropBox
        val w = box.width; val h = box.height
        val llx = box.lowerLeftX; val lly = box.lowerLeftY
        val rot = ((page.rotation % 360) + 360) % 360
        val m = when (rot) {
            90 -> Matrix(0f, 1f, -1f, 0f, w + llx, lly)
            180 -> Matrix(-1f, 0f, 0f, -1f, w + llx, h + lly)
            270 -> Matrix(0f, -1f, 1f, 0f, llx, h + lly)
            else -> Matrix(1f, 0f, 0f, 1f, llx, lly)
        }
        cs.transform(m)
        return if (rot == 90 || rot == 270) w else h
    }

    private fun rgb(color: Int) = Triple(
        ((color shr 16) and 0xFF) / 255f, ((color shr 8) and 0xFF) / 255f, (color and 0xFF) / 255f,
    )

    /** The PDF's own font for this text, if it is still on the page and has every letter we need. */
    private fun originalFont(page: PDPage, t: TextItem): com.tom_roush.pdfbox.pdmodel.font.PDFont? {
        val ref = t.pdfFontRef ?: return null
        val f = runCatching { page.resources?.getFont(com.tom_roush.pdfbox.cos.COSName.getPDFName(ref)) }.getOrNull() ?: return null
        // Fonts that aren't embedded (e.g. standard Helvetica) are drawn by the viewer: only the encoding matters.
        val embedded = runCatching { f.isEmbedded }.getOrDefault(false)
        if (embedded && f !is com.tom_roush.pdfbox.pdmodel.font.PDVectorFont) return null
        val ok = t.text.replace("\n", "").all { ch ->
            runCatching {
                val bytes = f.encode(ch.toString())
                if (!embedded) return@runCatching bytes.isNotEmpty()
                var code = 0
                for (x in bytes) code = (code shl 8) or (x.toInt() and 0xFF)
                ch == ' ' || (f as com.tom_roush.pdfbox.pdmodel.font.PDVectorFont).hasGlyph(code)
            }.getOrDefault(false)
        }
        return if (ok) f else null
    }

    private fun drawText(cs: PDPageContentStream, t: TextItem, hd: Float, font: PDType0Font,
                         original: com.tom_roush.pdfbox.pdmodel.font.PDFont? = null) {
        val (r, g, b) = rgb(t.color)
        cs.setNonStrokingColor(r, g, b)
        if (original != null) {
            // Reuse the document's own font: looks exactly like the text around it.
            cs.beginText()
            cs.setFont(original, t.size)
            t.text.split('\n').forEachIndexed { i, line ->
                val baseline = t.y + t.ascent * t.size + i * Fonts.LINE * t.size
                cs.setTextMatrix(Matrix.getTranslateInstance(t.x, hd - baseline))
                if (line.isNotEmpty()) cs.showText(line)
            }
            cs.endText()
            return
        }
        cs.beginText()
        cs.setFont(font, t.size)
        if (t.font.fakeBold(t.bold)) {
            cs.setStrokingColor(r, g, b)
            cs.setLineWidth(t.size * 0.035f)
            cs.setRenderingMode(com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode.FILL_STROKE)
        }
        t.text.split('\n').forEachIndexed { i, raw ->
            val line = sanitize(raw, font)
            val baseline = t.y + t.ascent * t.size + i * Fonts.LINE * t.size
            cs.setTextMatrix(Matrix.getTranslateInstance(t.x, hd - baseline))
            if (line.isNotEmpty()) cs.showText(line)
        }
        cs.endText()
    }

    fun sanitizeFor(s: String, font: PDType0Font) = sanitize(s, font)

    /** Replaces characters the font can't draw (e.g. emoji), which would otherwise fail the save. */
    private fun sanitize(s: String, font: PDType0Font): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val ch = String(Character.toChars(cp))
            val ok = cp >= 32 && runCatching { font.encode(ch); true }.getOrDefault(false)
            sb.append(if (ok) ch else if (cp == '\t'.code) "    " else "?")
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    private fun drawImage(doc: PDDocument, cs: PDPageContentStream, it: ImageItem, hd: Float) {
        val bmp = it.bitmap
        val img = if (bmp.hasAlpha()) LosslessFactory.createFromImage(doc, bmp)
        else JPEGFactory.createFromImage(doc, bmp, 0.9f)
        cs.drawImage(img, it.x, hd - (it.y + it.h), it.w, it.h)
    }

    private fun drawInk(cs: PDPageContentStream, ink: InkItem, hd: Float) {
        if (ink.points.isEmpty()) return
        val (r, g, b) = rgb(ink.color)
        cs.setStrokingColor(r, g, b)
        cs.setLineWidth(ink.width)
        cs.setLineCapStyle(1)
        cs.setLineJoinStyle(1)
        val first = ink.points.first()
        cs.moveTo(first.x, hd - first.y)
        if (ink.points.size == 1) cs.lineTo(first.x + 0.1f, hd - first.y)
        ink.points.drop(1).forEach { p -> cs.lineTo(p.x, hd - p.y) }
        cs.stroke()
    }

    private fun drawShape(cs: PDPageContentStream, sh: ShapeItem, hd: Float) {
        val (r, g, b) = rgb(sh.color)
        cs.setStrokingColor(r, g, b)
        cs.setLineWidth(sh.width)
        cs.setLineCapStyle(1); cs.setLineJoinStyle(1)
        val x1 = sh.x1; val y1 = hd - sh.y1; val x2 = sh.x2; val y2 = hd - sh.y2
        fun finish() {
            val f = sh.fill
            if (f != null) { val (fr, fg, fb) = rgb(f); cs.setNonStrokingColor(fr, fg, fb); cs.fillAndStroke() } else cs.stroke()
        }
        when (sh.kind) {
            ShapeKind.RECT -> { cs.addRect(minOf(x1, x2), minOf(y1, y2), kotlin.math.abs(x2 - x1), kotlin.math.abs(y2 - y1)); finish() }
            ShapeKind.ELLIPSE -> {
                val cx = (x1 + x2) / 2; val cy = (y1 + y2) / 2
                val rx = kotlin.math.abs(x2 - x1) / 2; val ry = kotlin.math.abs(y2 - y1) / 2
                val k = 0.5523f
                cs.moveTo(cx + rx, cy)
                cs.curveTo(cx + rx, cy + ry * k, cx + rx * k, cy + ry, cx, cy + ry)
                cs.curveTo(cx - rx * k, cy + ry, cx - rx, cy + ry * k, cx - rx, cy)
                cs.curveTo(cx - rx, cy - ry * k, cx - rx * k, cy - ry, cx, cy - ry)
                cs.curveTo(cx + rx * k, cy - ry, cx + rx, cy - ry * k, cx + rx, cy)
                cs.closePath(); finish()
            }
            ShapeKind.LINE, ShapeKind.ARROW -> {
                cs.moveTo(x1, y1); cs.lineTo(x2, y2); cs.stroke()
                if (sh.kind == ShapeKind.ARROW) {
                    val ang = kotlin.math.atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
                    val len = sh.width * 4 + 6
                    val a1 = ang + Math.PI * 0.85; val a2 = ang - Math.PI * 0.85
                    cs.setNonStrokingColor(r, g, b)
                    cs.moveTo(x2, y2)
                    cs.lineTo(x2 + (len * kotlin.math.cos(a1)).toFloat(), y2 + (len * kotlin.math.sin(a1)).toFloat())
                    cs.lineTo(x2 + (len * kotlin.math.cos(a2)).toFloat(), y2 + (len * kotlin.math.sin(a2)).toFloat())
                    cs.closePath(); cs.fill()
                }
            }
        }
    }

    private fun drawBox(cs: PDPageContentStream, box: BoxItem, hd: Float) {
        if (box.alpha < 1f) {
            val gs = PDExtendedGraphicsState()
            gs.nonStrokingAlphaConstant = box.alpha
            gs.strokingAlphaConstant = box.alpha
            cs.setGraphicsStateParameters(gs)
        }
        val (r, g, b) = rgb(box.color)
        cs.setNonStrokingColor(r, g, b)
        cs.addRect(box.x, hd - (box.y + box.h), box.w, box.h)
        cs.fill()
    }

    @Suppress("unused")
    private fun Bitmap.safe(): Bitmap =
        if (config == Bitmap.Config.HARDWARE) copy(Bitmap.Config.ARGB_8888, false) else this
}
