package app.pdffolio

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NutrientTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    @Before fun setup() { PDFBoxResourceLoader.init(ctx); Fonts.init(ctx) }

    @Test fun photosBecomePages() {
        val a = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val b = Bitmap.createBitmap(600, 900, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val out = File("build/photos.pdf").absoluteFile
        PhotoPdf.create(listOf(a, b), out)
        PDDocument.load(out).use { d ->
            assertEquals(2, d.numberOfPages)
            assertTrue(d.getPage(0).mediaBox.width > d.getPage(0).mediaBox.height) // landscape photo -> landscape page
            assertTrue(d.getPage(1).mediaBox.width < d.getPage(1).mediaBox.height)
        }
    }

    @Test fun liveOcrAndConvert() {
        assumeTrue(System.getProperty("nutrient.live") == "1" && Nutrient.available)
        val scan = File("/tmp/scan.pdf"); assumeTrue(scan.exists())
        val out = File("build/ocr-out.pdf").absoluteFile
        Nutrient.ocr(scan, out)
        val t = PDDocument.load(out).use { PDFTextStripper().getText(it) }
        assertTrue(t, t.contains("Bakkerij De Molen"))
        // the editor can now find the lines
        assertTrue(PdfText.extract(out)[0]!!.any { it.text.contains("217,80") })

        val html = File("build/test.html").absoluteFile.apply { writeText("<h1>Hallo Tom</h1><p>Dit is een test.</p>") }
        val pdf = File("build/conv.pdf").absoluteFile
        Nutrient.convert(html, "test.html", pdf)
        val t2 = PDDocument.load(pdf).use { PDFTextStripper().getText(it) }
        assertTrue(t2, t2.contains("Hallo Tom"))
    }
}
