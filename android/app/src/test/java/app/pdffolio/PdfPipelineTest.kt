package app.pdffolio

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PdfPipelineTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var dir: File

    @Before fun setup() {
        PDFBoxResourceLoader.init(ctx)
        Fonts.init(ctx)
        dir = Files.createTempDirectory("pdft").toFile()
    }

    private fun textOf(f: File) = PDDocument.load(f).use { PDFTextStripper().getText(it) }

    @Test fun createFolderNewPdfAndMove() {
        val folder = FileOps.createFolder(dir, "Invoices")
        val pdf = FileOps.createBlankPdf(dir, "My doc", PageSize.A4)
        assertEquals("My doc.pdf", pdf.name)
        val second = FileOps.createBlankPdf(dir, "My doc", PageSize.A4)
        assertEquals("My doc (2).pdf", second.name)
        val moved = FileOps.move(pdf, folder)
        assertTrue(moved.exists()); assertFalse(pdf.exists())
        assertEquals(1, FileOps.countPdfs(folder))
        val l = FileOps.list(dir, SortMode.NAME)
        assertEquals(listOf("Invoices"), l.folders.map { it.name })
        assertEquals(listOf("My doc (2).pdf"), l.pdfs.map { it.name })
        val renamed = FileOps.rename(second, "Report")
        assertEquals("Report.pdf", renamed.name)
    }

    @Test fun addTextInkBoxAndSave() {
        val f = FileOps.createBlankPdf(dir, "t", PageSize.A4)
        PdfWriter.applyToFile(ctx, f, listOf(
            TextItem(newId(), 0, 72f, 72f, "Hello Tom\nSecond line ✓ é", 18f, 0xFF000000.toInt()),
            TextItem(newId(), 0, 72f, 200f, "Serif bold", 14f, 0xFF1565C0.toInt(), font = PdfFont.SERIF, bold = true),
            TextItem(newId(), 0, 72f, 240f, "Script fake bold", 14f, 0xFF000000.toInt(), font = PdfFont.SCRIPT, bold = true),
            InkItem(newId(), 0, listOf(Offset(10f, 10f), Offset(100f, 120f), Offset(150f, 60f)), 0xFFD32F2F.toInt(), 2.5f),
            BoxItem(newId(), 0, 50f, 300f, 200f, 20f, 0xFFFFEB3B.toInt(), 0.35f),
        ))
        val t = textOf(f)
        assertTrue(t, t.contains("Hello Tom"))
        assertTrue(t, t.contains("Second line"))
        assertTrue(t, t.contains("é"))
        assertTrue(t, t.contains("Serif bold")); assertTrue(t, t.contains("Script fake bold"))
    }

    @Test fun recognizeAndReplaceText() {
        val f = File(dir, "orig.pdf")
        PDDocument().use { d ->
            val p = PDPage(PDRectangle.A4); d.addPage(p)
            PDPageContentStream(d, p).use { cs ->
                cs.beginText(); cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(72f, 700f); cs.showText("Total due: 100 EUR"); cs.endText()
                cs.beginText(); cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(72f, 680f); cs.showText("Thank you"); cs.endText()
            }
            d.save(f)
        }
        val lines = PdfText.extract(f)[0]!!
        assertEquals(listOf("Total due: 100 EUR", "Thank you"), lines.map { it.text })
        val line = lines[0]
        // top-left coords: baseline at 842-700 = 142
        assertEquals(142f, line.baseline, 1f)
        assertEquals(72f, line.left, 1f)
        assertEquals(12f, line.fontSize, 0.5f)
        PdfWriter.applyToFile(ctx, f, listOf(
            TextItem(newId(), 0, line.left, line.baseline - Fonts.ascent(PdfFont.CLASSIC) * line.fontSize, "Total due: 250 EUR", line.fontSize,
                0xFF000000.toInt(), cover = Rect(line.left - 1, line.top - 1, line.right + 1.5f, line.bottom + 1), sourceKey = "0:0", font = PdfFont.CLASSIC),
        ))
        val after = PdfText.extract(f)[0]!!.map { it.text }
        assertEquals(listOf("Total due: 250 EUR", "Thank you"), after)
    }

    @Test fun editKeepsOriginalFontColourAndWeight() {
        val f = File(dir, "styled.pdf")
        PDDocument().use { d ->
            val p = PDPage(PDRectangle.A4); d.addPage(p)
            val lato = ctx.assets.open("fonts/Lato-Regular.ttf").use { com.tom_roush.pdfbox.pdmodel.font.PDType0Font.load(d, it) } // subset
            PDPageContentStream(d, p).use { cs ->
                cs.beginText(); cs.setFont(PDType1Font.HELVETICA_BOLD, 14f); cs.setNonStrokingColor(0.8f, 0f, 0f)
                cs.newLineAtOffset(72f, 700f); cs.showText("Price 100 EUR"); cs.endText()
                cs.beginText(); cs.setFont(lato, 12f); cs.setNonStrokingColor(0f, 0f, 0.6f)
                cs.newLineAtOffset(72f, 650f); cs.showText("Hello world"); cs.endText()
            }
            d.save(f)
        }
        val lines = PdfText.extract(f)[0]!!
        val red = lines.first { it.text.startsWith("Price") }
        val blue = lines.first { it.text.startsWith("Hello") }
        assertTrue("bold detected", red.bold)
        assertEquals(0xFFCC0000.toInt(), red.color)
        assertEquals(0xFF000099.toInt(), blue.color)
        assertNotNull(red.fontRef); assertNotNull(blue.fontRef)
        assertTrue(blue.fontName!!.contains("Lato"))

        fun item(l: TextLine, text: String, key: String) = TextItem(newId(), 0, l.left, l.baseline - Fonts.ascent(l.closestFont(), l.bold) * l.fontSize,
            text, l.fontSize, l.color, cover = Rect(l.left - 1, l.top - 1, l.right + 1.5f, l.bottom + 1), sourceKey = key,
            font = l.closestFont(), bold = l.bold, pdfFontRef = l.fontRef, pdfFontName = l.fontName)
        // "Hold row" uses only letters already in the Lato subset -> original font is reused
        PdfWriter.applyToFile(ctx, f, listOf(item(red, "Price 250 EUR", "0:0"), item(blue, "Hold row", "0:1")))
        val after = PdfText.extract(f)[0]!!
        val r2 = after.first { it.text.startsWith("Price") }; val b2 = after.first { it.text.startsWith("Hold") }
        assertEquals("Price 250 EUR", r2.text)
        assertEquals(red.fontName, r2.fontName); assertEquals(red.color, r2.color); assertTrue(r2.bold)
        assertEquals(blue.fontName, b2.fontName); assertEquals(blue.color, b2.color)
        assertEquals(red.baseline, r2.baseline, 0.5f)
        // letters missing from the subset ("Q", "z") -> falls back to a bundled font, but keeps size and colour
        val l3 = after.first { it.text.startsWith("Hold") }
        PdfWriter.applyToFile(ctx, f, listOf(item(l3, "Quiz", "0:1")))
        val q = PdfText.extract(f)[0]!!.first { it.text == "Quiz" }
        assertEquals(blue.color, q.color); assertEquals(blue.fontSize, q.fontSize, 0.5f)
    }

    @Test fun rotatedPageMapping() {
        val f = FileOps.createBlankPdf(dir, "r", PageSize.A4)
        PdfWriter.modify(f) { it.getPage(0).rotation = 90 }
        PdfWriter.applyToFile(ctx, f, listOf(TextItem(newId(), 0, 100f, 50f, "Rotated", 20f, 0xFF000000.toInt())))
        val l = PdfText.extract(f)[0]!!
        assertEquals("Rotated", l[0].text)
        assertEquals(100f, l[0].left, 3f)
        assertEquals(50f + Fonts.ascent(PdfFont.SANS) * 20f, l[0].baseline, 3f)
    }

    @Test fun readingProgressFollowsMoves() {
        val prefs = Prefs(ctx)
        val folder = FileOps.createFolder(dir, "Books")
        val f = FileOps.createBlankPdf(dir, "Novel", PageSize.A4)
        prefs.saveProgress(f, 41, 300)
        val moved = FileOps.move(f, folder); prefs.moveProgress(f, moved)
        assertEquals(41 to 300, prefs.progress(moved))
        assertNull(prefs.progress(f))
        val renamedDir = FileOps.rename(folder, "Reading"); prefs.moveProgress(folder, renamedDir)
        assertEquals(41 to 300, prefs.progress(File(renamedDir, "Novel.pdf")))
        prefs.forgetProgress(renamedDir)
        assertNull(prefs.progress(File(renamedDir, "Novel.pdf")))
    }

    @Test fun addAndDeletePages() {
        val f = FileOps.createBlankPdf(dir, "p", PageSize.A4)
        PdfWriter.modify(f) { d -> val r = d.getPage(0); d.pages.insertAfter(PDPage(r.mediaBox), r) }
        PDDocument.load(f).use { assertEquals(2, it.numberOfPages) }
        PdfWriter.modify(f) { it.removePage(0) }
        PDDocument.load(f).use { assertEquals(1, it.numberOfPages) }
    }
}
