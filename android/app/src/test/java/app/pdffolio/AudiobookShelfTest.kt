package app.pdffolio

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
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
class AudiobookShelfTest {
    @get:Rule val compose = createComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** A library with one PDF and a finished audiobook made from it. */
    private fun setup(): Pair<Prefs, File> {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val root = Files.createTempDirectory("Download").toFile()
        val pdf = FileOps.createBlankPdf(root, "The Long Road Home", PageSize.A4)
        val folder = Audiobooks.folderFor(ctx, pdf).apply { deleteRecursively(); mkdirs() }
        listOf("01 - The Beginning.mp3", "02 - The Storm.mp3", "03 - Home Again.mp3").forEach { n ->
            javaClass.getResourceAsStream("/abook/$n")!!.use { i -> File(folder, n).outputStream().use { i.copyTo(it) } }
        }
        File(folder, ".done").writeText("voice")
        // Robolectric can't measure MP3s: give the chapters lengths
        File(folder, ".durations").writeText("""{"01 - The Beginning.mp3":1500000,"02 - The Storm.mp3":2000000,"03 - Home Again.mp3":2600000}""")
        AudiobookProgress.save(folder, 1, 600_000, false)
        return Prefs(ctx).apply { rootFolder = root } to folder
    }

    @Test fun listsAudiobooksWithSourcePdfAndProgress() {
        val (prefs, folder) = setup()
        val all = Audiobooks.all(ctx, prefs.rootFolder)
        assertEquals(1, all.size)
        assertEquals("The Long Road Home", all[0].title)
        assertEquals(3, all[0].chapters.size)
        assertTrue("finds the PDF it was made from", all[0].source?.name == "The Long Road Home.pdf")
        assertEquals(1, AudiobookProgress.place(folder).chapter)
        assertEquals(listOf(1500000L, 2000000L, 2600000L), AudiobookProgress.durations(folder))
        assertEquals("The Storm", AudiobookProgress.chapterTitle(AudiobookProgress.chapters(folder)[1]))
    }

    @Test fun audiobooksBarOnHome() {
        val (prefs, _) = setup()
        compose.setContent { AppTheme { HomeScreen(prefs, {}, {}, {}) } }
        compose.waitForIdle()
        Thread.sleep(1500); compose.waitForIdle()
        compose.onNodeWithText("Audiobooks").assertExists()
        compose.onNodeWithText("Chapter 2 of 3 · 1:06:40 left").assertExists()
        compose.onNodeWithContentDescription("Download").assertExists()
        compose.onRoot().captureRoboImage("build/screenshots/home-audiobooks.png")
    }

    @Test fun playerScreen() {
        val (prefs, folder) = setup()
        compose.setContent { AppTheme { AudiobookPlayerScreen(folder, prefs, onBack = {}, preview = true) } }
        compose.waitForIdle(); Thread.sleep(1500); compose.waitForIdle()
        compose.onNodeWithContentDescription("Play").assertExists()
        compose.onNodeWithText("Chapter 2 of 3 · The Storm").assertExists()
        compose.onRoot().captureRoboImage("build/screenshots/audiobook-player.png")
    }

    @Test @Config(qualifiers = "w400dp-h640dp-xxhdpi")
    fun playerFitsShortScreen() {
        val (prefs, folder) = setup()
        compose.setContent { AppTheme { AudiobookPlayerScreen(folder, prefs, onBack = {}, preview = true) } }
        compose.waitForIdle()
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        listOf("Play", "Next chapter", "Previous chapter").forEach {
            val b = compose.onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot
            assertTrue("$it is cut off", b.bottom <= screen.bottom)
        }
        listOf("Read along", "Bookmark").forEach {
            val b = compose.onNodeWithText(it).fetchSemanticsNode().boundsInRoot
            assertTrue("$it is cut off", b.bottom <= screen.bottom)
        }
    }
}
