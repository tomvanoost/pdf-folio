package app.pdffolio

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class NewFeaturesTest {
    @get:Rule val compose = createComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()

    private fun pdf(dir: File, name: String, vararg pages: String): File {
        val f = File(dir, "$name.pdf")
        PDDocument().use { d ->
            pages.forEach { text ->
                val p = PDPage(); d.addPage(p)
                PDPageContentStream(d, p).use { s -> s.beginText(); s.setFont(PDType1Font.HELVETICA, 12f); s.newLineAtOffset(72f, 700f); s.showText(text); s.endText() }
            }
            d.save(f)
        }
        return f
    }

    @Test fun findsWordsInAllPdfs() {
        PDFBoxResourceLoader.init(ctx)
        val root = Files.createTempDirectory("lib").toFile()
        File(root, "Work").mkdirs()
        pdf(root, "Recipes", "Apple pie with cinnamon", "Pancakes for breakfast")
        pdf(File(root, "Work"), "Invoice", "Invoice for the CAFE order", "Total 120 euro")
        val files = LibrarySearch.libraryPdfs(root)
        assertEquals(2, files.size)
        val hits = files.associate { it.nameWithoutExtension to LibrarySearch.find(LibrarySearch.pages(ctx.cacheDir, it), "café") }
        assertEquals(1, hits["Invoice"]!!.size) // accents and case don't matter
        assertEquals(0, hits["Invoice"]!![0].page)
        val pan = LibrarySearch.find(LibrarySearch.pages(ctx.cacheDir, files.first { it.name == "Recipes.pdf" }), "pancakes")
        assertEquals(1, pan.size); assertEquals(1, pan[0].page)
        val h = pan[0]; assertEquals("pancakes", h.snippet.substring(h.start, h.end).lowercase())
    }

    @Test fun searchScreen() {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val root = Files.createTempDirectory("lib").toFile()
        pdf(root, "Recipes", "Apple pie with cinnamon", "Pancakes with apple syrup")
        pdf(root, "Shopping", "Apples, milk, bread")
        val prefs = Prefs(ctx).apply { rootFolder = root }
        compose.setContent { AppTheme { SearchScreen(prefs, onBack = {}, onOpen = { _, _ -> }) } }
        compose.onNodeWithText("Find in all PDFs").assertExists()
    }

    /** Home screen widgets may only use the views RemoteViews allows; anything else shows "Problem loading widget". */
    @Test fun widgetLayoutUsesOnlyAllowedViews() {
        val allowed = setOf("FrameLayout", "LinearLayout", "RelativeLayout", "GridLayout", "TextView", "ImageView", "Button",
            "ImageButton", "ProgressBar", "Chronometer", "AnalogClock", "TextClock", "ListView", "GridView", "StackView",
            "AdapterViewFlipper", "ViewFlipper")
        val layout = File("src/main/res/layout/widget_continue.xml").readText()
        val tags = Regex("<([A-Za-z.]+)[\\s>]").findAll(layout).map { it.groupValues[1] }.filter { it != "xml" }.toSet()
        assertTrue("Not allowed in a widget: ${tags - allowed}", (tags - allowed).isEmpty())
    }

    @Test fun widgetShowsReadingAndListening() {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val root = Files.createTempDirectory("lib").toFile()
        val book = pdf(root, "The Long Road Home", "Once upon a time", "Two", "Three", "Four")
        val prefs = Prefs(ctx).apply { rootFolder = root; saveProgress(book, 1, 4) }
        val folder = Audiobooks.folderFor(ctx, book).apply { deleteRecursively(); mkdirs() }
        listOf("01 - The Beginning.mp3", "02 - The Storm.mp3").forEach { n ->
            javaClass.getResourceAsStream("/abook/$n")!!.use { i -> File(folder, n).outputStream().use { i.copyTo(it) } }
        }
        File(folder, ".done").writeText("v")
        File(folder, ".durations").writeText("""{"01 - The Beginning.mp3":600000,"02 - The Storm.mp3":900000}""")
        AudiobookProgress.save(folder, 1, 300_000, false)
        val r = Widgets.reading(prefs)!!
        assertEquals("The Long Road Home.pdf", r.file.name); assertEquals(1, r.page); assertEquals(4, r.total)
        val l = Widgets.listening(ctx, prefs)!!
        assertEquals(folder, l.book.folder); assertEquals(1, l.place.chapter)
        // the layout inflates (as the launcher would)
        val v = View.inflate(ctx, R.layout.widget_continue, null)
        assertTrue(v.findViewById<TextView>(R.id.listen_button_text) != null)
        v.findViewById<TextView>(R.id.read_title).text = r.file.nameWithoutExtension
        v.findViewById<TextView>(R.id.read_info).text = "Page 2 of 4 · 50%"
        v.findViewById<TextView>(R.id.listen_title).text = l.book.title
        v.findViewById<TextView>(R.id.listen_info).text = "Chapter 2 of 2 · 10:00 left"
        v.findViewById<TextView>(R.id.listen_button_text).text = "Resume"
        val w = (330 * ctx.resources.displayMetrics.density).toInt(); val hgt = (170 * ctx.resources.displayMetrics.density).toInt()
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(hgt, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, hgt)
        val bmp = android.graphics.Bitmap.createBitmap(w, hgt, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bmp).also { it.drawColor(0xFF6A8CAF.toInt()); v.draw(it) }
        File("build/screenshots").mkdirs(); File("build/screenshots/widget.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
}
