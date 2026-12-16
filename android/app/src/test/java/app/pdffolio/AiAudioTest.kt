package app.pdffolio

import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AiAudioTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var pdf: File

    @Before fun setUp() {
        PDFBoxResourceLoader.init(ctx)
        pdf = File(ctx.cacheDir, "Kookboek.pdf")
        PDDocument().use { d ->
            listOf(
                listOf("Pannenkoeken", "Voor 4 personen: 250 gram bloem, 3 eieren en een halve liter melk.", "Bak ze in boter op middelhoog vuur, twee minuten per kant."),
                listOf("Erwtensoep", "Week 500 gram spliterwten een nacht in water.", "Kook de soep drie uur zachtjes met een rookworst en knolselderij."),
            ).forEach { lines ->
                val p = PDPage(PDRectangle.A5); d.addPage(p)
                PDPageContentStream(d, p).use { cs ->
                    cs.beginText(); cs.setFont(PDType1Font.HELVETICA, 11f); cs.newLineAtOffset(30f, 540f)
                    lines.forEach { cs.showText(it); cs.newLineAtOffset(0f, -18f) }; cs.endText()
                }
            }
            d.save(pdf)
        }
    }

    @Test fun docTextHasPages() {
        val t = GeminiText.docText(pdf)
        assertTrue(t, t.contains("--- Page 2 ---") && t.contains("spliterwten"))
    }

    @Test fun speechTextIsClean() { assertEquals("Ja, op pagina 2.", GeminiText.forSpeech("- **Ja**, op pagina 2.")) }

    @Test fun audiobookChaptersAndMp3() {
        val lines = PdfText.extract(pdf)
        val a = DocStructure.analyze(lines)
        val secs = Audiobooks.sections(pdf, a, 2)
        println("SECTIONS: $secs")
        assertTrue(secs.isNotEmpty()); assertEquals(0, secs.first().from); assertEquals(2, secs.last().to)
        // MP3 encoding (pure Java): a second of tone becomes valid MP3 frames
        val f = File(ctx.cacheDir, "t.mp3")
        Mp3Writer(f, 22050).use { w ->
            val pcm = java.nio.ByteBuffer.allocate(22050 * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 22050) pcm.putShort((Math.sin(i * 2 * Math.PI * 440 / 22050) * 8000).toInt().toShort())
            w.write(pcm.array()); w.silence(500)
        }
        val b = f.readBytes()
        assertTrue("mp3 size ${b.size}", b.size in 4000..20000)
        assertEquals(0xFF, b[0].toInt() and 0xFF); assertEquals(0xE0, b[1].toInt() and 0xE0)
        // zip with a folder of chapter MP3s
        val folder = Audiobooks.folderFor(ctx, pdf).apply { mkdirs() }
        f.copyTo(File(folder, "01 - Pannenkoeken.mp3"), true); f.copyTo(File(folder, "02 - Erwtensoep.mp3"), true)
        val z = Audiobooks.zip(ctx, pdf)
        val names = java.util.zip.ZipFile(z).use { zf -> zf.entries().toList().map { it.name } }
        assertEquals(listOf("Kookboek/01 - Pannenkoeken.mp3", "Kookboek/02 - Erwtensoep.mp3"), names)
    }

    private fun <T> live(f: () -> T): T {
        val key = System.getProperty("gemini.key").orEmpty()
        Assume.assumeTrue(key.isNotBlank())
        return try { f() } catch (e: java.io.IOException) { Assume.assumeFalse("Google busy/quota", e.message.orEmpty().contains("busy")); throw e }
    }

    @Test fun liveAnswersFromTheDocument() {
        val key = System.getProperty("gemini.key").orEmpty()
        val a = live { GeminiText.generate(key, "Answer short, in the language of the question, from this document:\n" + GeminiText.docText(pdf),
            listOf(true to "Hoeveel eieren heb ik nodig voor de pannenkoeken?")) }
        println("ANSWER: $a")
        assertTrue(a, a.contains("3") || a.lowercase().contains("drie"))
    }
}
