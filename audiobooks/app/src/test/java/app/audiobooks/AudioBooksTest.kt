package app.audiobooks

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class AudioBooksTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        Library.init(ApplicationProvider.getApplicationContext())
        Library.resetForTest(tmp.newFolder())
    }

    private fun importSample(title: String = "My Book") =
        javaClass.getResourceAsStream("/sample-book.zip")!!.use { Library.importZip(it, title) }

    @Test fun importOrdersChaptersNaturallyAndKeepsCover() {
        val b = importSample()
        assertEquals(listOf("0000.mp3", "0002.mp3", "0001.mp3").size, b.chapters.size)
        // Chapter 1, 2, 10 in that order (not 1, 10, 2)
        assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 10"), b.chapters.map { it.title })
        assertTrue(Library.coverFile(b)!!.exists())
        b.chapters.indices.forEach { assertTrue(Library.chapterFile(b, it).length() > 1000) }
    }

    @Test fun zipWithoutMp3IsRefused() {
        val bytes = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry("notes.txt")); z.write("hi".toByteArray()); z.closeEntry()
            }
        }.toByteArray()
        val r = runCatching { Library.importZip(bytes.inputStream(), "x") }
        assertTrue(r.exceptionOrNull() is Library.ImportException)
        assertTrue(Library.books.value.isEmpty())
    }

    @Test fun progressIsSavedAndSurvivesRestart() {
        val b = importSample()
        Library.saveProgress(b.id, 2, 1234)
        val dir = Library.bookDir(b.id).parentFile!!.parentFile!!
        Library.resetForTest(dir) // reload from disk, as after an app restart
        val again = Library.get(b.id)!!
        assertEquals(2, again.chapterIndex)
        assertEquals(1234, again.positionMs)
        assertTrue(again.started)
        assertFalse(again.finished)
    }

    @Test fun locateMapsBookTimeToChapter() {
        val b = Book("x", "t", null, listOf(Chapter("a", "a", 1000), Chapter("b", "b", 2000), Chapter("c", "c", 3000)), 0)
        assertEquals(0 to 500L, b.locate(500))
        assertEquals(1 to 0L, b.locate(1000))
        assertEquals(2 to 1500L, b.locate(4500))
        assertEquals(2 to 3000L, b.locate(99999))
        assertEquals(3000L, b.chapterStartMs(2))
    }

    @Test fun naturalSort() {
        val l = listOf("track 10.mp3", "track 2.mp3", "Track 1.mp3", "track 02b.mp3").sortedWith(Library::naturalCompare)
        assertEquals(listOf("Track 1.mp3", "track 2.mp3", "track 02b.mp3", "track 10.mp3"), l)
    }

    private fun withDurations(b: Book) = b.copy(chapters = b.chapters.mapIndexed { i, c -> c.copy(durationMs = (i + 1) * 1_200_000L) })

    @Test fun screenshots() {
        val withCover = importSample("The Long Road Home")
        Library.fixDuration(withCover.id, 0, 1_500_000); Library.fixDuration(withCover.id, 1, 2_000_000); Library.fixDuration(withCover.id, 2, 2_600_000)
        Library.saveProgress(withCover.id, 1, 600_000)
        val plain = javaClass.getResourceAsStream("/sample-book.zip")!!.use { Library.importZip(it, "Ocean Stories") }
        Library.delete(plain.id)
        val books = Library.books.value
        compose.setContent { androidx.compose.material3.MaterialTheme(colorScheme = AppColors) { HomeScreen(books + withDurations(plain.copy(cover = null)), onOpen = {}) } }
        compose.onRoot().captureRoboImage("build/screens/home.png")
    }

    @Test fun playerScreenshot() {
        val b = importSample("The Long Road Home")
        Library.fixDuration(b.id, 0, 1_500_000); Library.fixDuration(b.id, 1, 2_000_000); Library.fixDuration(b.id, 2, 2_600_000)
        Library.saveProgress(b.id, 1, 600_000)
        val book = Library.get(b.id)!!
        compose.setContent { androidx.compose.material3.MaterialTheme(colorScheme = AppColors) { PlayerScreen(book, null, onBack = {}) } }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/screens/player.png")
    }

    /** A short, wide phone with big text: the play button must still be on screen. */
    @Test @Config(qualifiers = "w400dp-h640dp-xxhdpi")
    fun playerFitsShortScreen() {
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        val b = importSample("The Long Road Home")
        val book = Library.get(b.id)!!
        compose.setContent { androidx.compose.material3.MaterialTheme(colorScheme = AppColors) { PlayerScreen(book, null, onBack = {}) } }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/screens/player-short.png")
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        listOf("Play", "Next chapter", "Previous chapter").forEach {
            val b = compose.onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot
            assertTrue("$it is cut off: $b vs $screen", b.bottom <= screen.bottom)
        }
    }

    @Test fun emptyHomeScreenshot() {
        compose.setContent { androidx.compose.material3.MaterialTheme(colorScheme = AppColors) { HomeScreen(emptyList(), onOpen = {}) } }
        compose.onRoot().captureRoboImage("build/screens/home-empty.png")
    }
}
