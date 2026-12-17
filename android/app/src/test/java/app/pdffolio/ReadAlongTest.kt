package app.pdffolio

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
class ReadAlongTest {
    @get:Rule val compose = createComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private val page1 = listOf(
        "The storm came in the night. Nobody in the village had seen",
        "anything like it before. The wind tore the roofs from the old",
        "houses by the river, and the boats were carried far inland.",
    )
    private val page2 = listOf(
        "In the morning the people walked out to see what was left.",
        "Anna found her father's boat in the middle of a wheat field.",
    )

    private fun pdf(dir: File): File {
        val f = File(dir, "The Storm Book.pdf")
        PDDocument().use { d ->
            listOf(page1, page2).forEach { lines ->
                val p = PDPage(); d.addPage(p)
                PDPageContentStream(d, p).use { s ->
                    s.beginText(); s.setFont(PDType1Font.TIMES_ROMAN, 13f); s.setLeading(18f); s.newLineAtOffset(72f, 700f)
                    lines.forEach { s.showText(it); s.newLine() }
                    s.endText()
                }
            }
            d.save(f)
        }
        return f
    }

    /** A finished audiobook made from the PDF before read along existed (no timings saved). */
    private fun setup(): Triple<Prefs, File, File> {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val root = Files.createTempDirectory("Download").toFile()
        val pdf = pdf(root)
        val folder = Audiobooks.folderFor(ctx, pdf).apply { deleteRecursively(); mkdirs() }
        javaClass.getResourceAsStream("/abook/01 - The Beginning.mp3")!!.use { i -> File(folder, "01 - Part 1.mp3").outputStream().use { i.copyTo(it) } }
        File(folder, ".done").writeText("voice")
        File(folder, ".source").writeText(pdf.absolutePath)
        File(folder, ".durations").writeText("""{"01 - Part 1.mp3":30000}""")
        return Triple(Prefs(ctx).apply { rootFolder = root }, folder, pdf)
    }

    @Test fun findsTheLinesOfASentence() {
        val (_, _, pdf) = setup()
        val lines = PdfText.extract(pdf)[0]!!
        val hit = ReadAlong.linesFor(lines, "Nobody in the village had seen anything like it before.")
        assertEquals(2, hit.size)
        assertTrue(hit[0].text.startsWith("The storm") && hit[1].text.startsWith("anything"))
        // spoken text that differs a little from the page still finds its lines
        val near = ReadAlong.linesFor(lines, "The wind tore the roofs from the old houses by the river and the boats were carried far inland!")
        assertEquals(2, near.size)
    }

    @Test fun estimatesTimesForAnOlderAudiobook() {
        val (_, folder, pdf) = setup()
        val ch = AudiobookProgress.chapters(folder)
        ReadAlong.estimateBook(folder, ch, listOf(30000L), pdf, PdfText.extract(pdf))
        val cues = ReadAlong.load(ch[0])
        assertNotNull("timings saved", cues)
        cues!!
        assertTrue(cues.size >= 5)
        assertTrue("in order", cues.zipWithNext().all { (a, b) -> a.endMs <= b.startMs + 1 })
        assertTrue("within the chapter", cues.last().endMs <= 30000)
        assertEquals(0, ReadAlong.at(cues, 500)!!.page)
        assertEquals(1, ReadAlong.at(cues, 29000)!!.page)
        assertTrue(ReadAlong.at(cues, 500)!!.text.startsWith("The storm came"))
    }

    @Test fun exactTimesSplitIntoSentences() {
        val cues = ReadAlong.split(3, "One short line. And a second, longer sentence here.", 1000, 4000)
        assertEquals(2, cues.size)
        assertEquals(1000, cues[0].startMs); assertEquals(4000, cues[1].endMs)
        assertTrue(cues[0].endMs < cues[1].endMs - 1000)
    }

    @Test fun bookmarks() {
        val (_, folder, _) = setup()
        AudiobookBookmarks.add(folder, AudiobookBookmarks.Mark(0, 20000, "the boat", 1))
        AudiobookBookmarks.add(folder, AudiobookBookmarks.Mark(0, 5000, "", 2))
        val marks = AudiobookBookmarks.list(folder)
        assertEquals(listOf(5000L, 20000L), marks.map { it.positionMs })
        AudiobookBookmarks.remove(folder, marks[0])
        assertEquals(listOf("the boat"), AudiobookBookmarks.list(folder).map { it.note })
    }

    @Test fun readAlongOnThePlayer() {
        val (prefs, folder, _) = setup()
        AudiobookProgress.save(folder, 0, 3000, false)
        AudiobookBookmarks.add(folder, AudiobookBookmarks.Mark(0, 20000, "Anna finds the boat", 1))
        ctx.getSharedPreferences("audiobooks", 0).edit().putBoolean("readAlong", true).commit()
        compose.setContent { AppTheme { AudiobookPlayerScreen(folder, prefs, onBack = {}, preview = true) } }
        compose.waitForIdle(); Thread.sleep(2500); compose.waitForIdle()
        compose.onNodeWithText("Read along").assertExists()
        compose.onNodeWithText("1").assertExists()
        compose.onRoot().captureRoboImage("build/screenshots/audiobook-read-along.png")
        compose.onNodeWithText("The storm came in the night.").assertExists()
        compose.onNodeWithContentDescription("Bookmarks").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Anna finds the boat").assertExists()
        com.github.takahirom.roborazzi.captureScreenRoboImage("build/screenshots/audiobook-bookmarks.png")
        ctx.getSharedPreferences("audiobooks", 0).edit().putBoolean("readAlong", false).commit()
    }
}
