package app.pdffolio

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import java.util.concurrent.atomic.AtomicLong

private val ids = AtomicLong(1)
fun newId() = ids.getAndIncrement()

/** Everything the editor can place on a page. Coordinates are PDF points, top-left origin. */
sealed interface EditItem {
    val id: Long
    val page: Int
    fun bounds(): Rect
    fun moved(dx: Float, dy: Float): EditItem
}

data class TextItem(
    override val id: Long,
    override val page: Int,
    val x: Float,
    val y: Float,
    val text: String,
    val size: Float,
    val color: Int,
    /** For changed original text: area painted white to hide the old words. */
    val cover: Rect? = null,
    /** Which recognized line this replaces ("page:index"), if any. */
    val sourceKey: String? = null,
    val font: PdfFont = PdfFont.SANS,
    val bold: Boolean = false,
    /** Name of the PDF's own font (page resource) to reuse when saving, for changed original text. */
    val pdfFontRef: String? = null,
    val pdfFontName: String? = null,
) : EditItem {
    val ascent get() = Fonts.ascent(font, bold)
    override fun bounds(): Rect {
        val (w, h) = Fonts.measure(text, size, font, bold)
        return Rect(x, y, x + w, y + h)
    }
    override fun moved(dx: Float, dy: Float) = copy(x = x + dx, y = y + dy)
}

data class ImageItem(
    override val id: Long,
    override val page: Int,
    val x: Float, val y: Float, val w: Float, val h: Float,
    val bitmap: Bitmap,
) : EditItem {
    override fun bounds() = Rect(x, y, x + w, y + h)
    override fun moved(dx: Float, dy: Float) = copy(x = x + dx, y = y + dy)
}

data class InkItem(
    override val id: Long,
    override val page: Int,
    val points: List<Offset>,
    val color: Int,
    val width: Float,
) : EditItem {
    override fun bounds(): Rect {
        val pad = width / 2 + 2
        return Rect(
            points.minOf { it.x } - pad, points.minOf { it.y } - pad,
            points.maxOf { it.x } + pad, points.maxOf { it.y } + pad,
        )
    }
    override fun moved(dx: Float, dy: Float) = copy(points = points.map { Offset(it.x + dx, it.y + dy) })
}

/** Filled rectangle: a translucent highlight, or an opaque white "eraser" patch. */
data class BoxItem(
    override val id: Long,
    override val page: Int,
    val x: Float, val y: Float, val w: Float, val h: Float,
    val color: Int,
    val alpha: Float,
) : EditItem {
    override fun bounds() = Rect(x, y, x + w, y + h)
    override fun moved(dx: Float, dy: Float) = copy(x = x + dx, y = y + dy)
}

enum class ShapeKind(val label: String) { RECT("Box"), ELLIPSE("Circle"), LINE("Line"), ARROW("Arrow") }

/** A rectangle, ellipse, line or arrow from (x1, y1) to (x2, y2). */
data class ShapeItem(
    override val id: Long,
    override val page: Int,
    val kind: ShapeKind,
    val x1: Float, val y1: Float, val x2: Float, val y2: Float,
    val color: Int,
    val width: Float,
    /** Fill colour for boxes and circles, or null for an outline only. */
    val fill: Int? = null,
) : EditItem {
    override fun bounds(): Rect {
        val pad = width / 2 + if (kind == ShapeKind.ARROW) width * 3 else 0f
        return Rect(minOf(x1, x2) - pad, minOf(y1, y2) - pad, maxOf(x1, x2) + pad, maxOf(y1, y2) + pad)
    }
    override fun moved(dx: Float, dy: Float) = copy(x1 = x1 + dx, y1 = y1 + dy, x2 = x2 + dx, y2 = y2 + dy)
}

/** A line of existing text found in the PDF. */
data class TextLine(
    val text: String,
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val baseline: Float,
    val fontSize: Float,
    val color: Int = 0xFF000000.toInt(),
    val bold: Boolean = false,
    val fontName: String? = null,
    val fontRef: String? = null,
) {
    val rect get() = Rect(left, top, right, bottom)

    /** The bundled font that looks most like the PDF's font (used on screen, and if the original can't be reused). */
    fun closestFont(): PdfFont {
        val n = fontName.orEmpty().lowercase()
        return when {
            listOf("courier", "mono", "consol", "typewriter").any { it in n } -> PdfFont.MONO
            listOf("times", "serif", "georgia", "garamond", "cambria", "minion", "roman", "book", "palatino", "baskerville")
                .any { it in n } && "sans" !in n -> PdfFont.SERIF
            listOf("lato", "calibri", "segoe", "roboto", "open", "source", "noto", "verdana", "tahoma").any { it in n } -> PdfFont.SANS
            else -> PdfFont.CLASSIC
        }
    }
}
