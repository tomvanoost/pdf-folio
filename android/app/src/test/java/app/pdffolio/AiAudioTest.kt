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

    @Test fun parsesPodcastScript() {
        val lines = Podcasts.parse("""```json
            {"title":"x","lines":[{"host":"A","text":"Welkom bij **de** podcast! 🎙️"},{"host":"B","text":"Waar gaat het over?"},{"host":"A","text":""}]}
            ```""")
        assertEquals(listOf(0 to "Welkom bij de podcast!", 1 to "Waar gaat het over?"), lines)
        assertEquals("Ja, op pagina 2.", GeminiText.forSpeech("- **Ja**, op pagina 2."))
    }

    @Test fun twoDifferentHostVoices() {
        val (a, b) = Podcasts.hosts(Prefs(ctx), "nl")
        assertNotEquals(a, b); assertEquals("nl", NeuralTts.voice(a)!!.lang); assertEquals("nl", NeuralTts.voice(b)!!.lang)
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

    @Test fun liveWritesAPodcastScript() {
        val key = System.getProperty("gemini.key").orEmpty()
        val raw = live { GeminiText.generate(key, "Write a 6-turn podcast in Dutch about this document for hosts Pim (A) and Nathalie (B). JSON only: {\"lines\":[{\"host\":\"A\",\"text\":\"...\"}]}\n" + GeminiText.docText(pdf),
            listOf(true to "Write the episode now."), json = true) }
        val lines = Podcasts.parse(raw)
        println("SCRIPT: $lines")
        assertTrue(lines.size >= 4); assertTrue(lines.any { it.first == 1 })
    }
}
