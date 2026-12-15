package app.pdffolio

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface

/** Fonts you can pick for text in the editor. All are embedded in the saved PDF. */
enum class PdfFont(val label: String, val regular: String, val bold: String?) {
    SANS("Sans", "fonts/Lato-Regular.ttf", "fonts/Lato-Bold.ttf"),
    CLASSIC("Arial-like", Fonts.LIBERATION, null),
    SERIF("Serif", "fonts/PT_Serif-Web-Regular.ttf", "fonts/PT_Serif-Web-Bold.ttf"),
    MONO("Typewriter", "fonts/CourierPrime-Regular.ttf", "fonts/CourierPrime-Bold.ttf"),
    HAND("Handwriting", "fonts/PatrickHand-Regular.ttf", null),
    SCRIPT("Script", "fonts/Pacifico-Regular.ttf", null);

    fun asset(bold: Boolean) = if (bold && this.bold != null) this.bold else regular
    /** True when bold has to be simulated (no real bold file). */
    fun fakeBold(bold: Boolean) = bold && this.bold == null
}

/**
 * The editor draws and saves text with the same font files, so what you see on screen
 * matches the saved PDF.
 */
object Fonts {
    const val LIBERATION = "com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf"
    const val LINE = 1.2f
    private lateinit var appCtx: Context
    private val typefaces = HashMap<String, Typeface>()
    private val ascents = HashMap<String, Float>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    fun typeface(font: PdfFont, bold: Boolean): Typeface {
        val a = font.asset(bold)
        return typefaces.getOrPut(a) {
            runCatching { Typeface.createFromAsset(appCtx.assets, a) }.getOrDefault(Typeface.SANS_SERIF)
        }
    }

    /** Distance from the top of a line to its baseline, as a fraction of the font size. */
    fun ascent(font: PdfFont, bold: Boolean = false): Float {
        val a = font.asset(bold)
        return ascents.getOrPut(a) {
            val p = Paint(); p.typeface = typeface(font, bold); p.textSize = 100f
            (-p.fontMetrics.ascent / 100f).coerceIn(0.6f, 1.3f)
        }
    }

    fun paintFor(p: Paint, font: PdfFont, bold: Boolean, size: Float) {
        p.typeface = typeface(font, bold)
        p.isFakeBoldText = font.fakeBold(bold)
        p.textSize = size
    }

    /** Width and height (in points) of a possibly multi-line text box. */
    fun measure(text: String, size: Float, font: PdfFont = PdfFont.SANS, bold: Boolean = false): Pair<Float, Float> {
        synchronized(paint) {
            paintFor(paint, font, bold, size)
            val lines = text.split('\n')
            val w = lines.maxOf { paint.measureText(it) }.coerceAtLeast(size * 0.5f)
            val h = lines.size * size * LINE
            return w to h
        }
    }
}
