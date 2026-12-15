package app.pdffolio

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Assert.*
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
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
class ScreensTest {
    @get:Rule val compose = createComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun setupLibrary(): Prefs {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val root = Files.createTempDirectory("Download").toFile()
        FileOps.createFolder(root, "Invoices"); FileOps.createFolder(root, "School")
        FileOps.createBlankPdf(File(root, "Invoices"), "March", PageSize.A4)
        FileOps.createBlankPdf(File(root, "School"), "Maths", PageSize.A4)
        listOf("Train tickets", "Manual washing machine", "Contract 2026").forEach { FileOps.createBlankPdf(root, it, PageSize.A4) }
        return Prefs(ctx).apply {
            rootFolder = root
            saveProgress(File(root, "Contract 2026.pdf"), 4, 12)
            saveProgress(File(root, "Train tickets.pdf"), 1, 2)
        }
    }

    @Test fun home() {
        val prefs = setupLibrary()
        compose.mainClock.autoAdvance = false
        var n = 0
        compose.setContent { n++; AppTheme { HomeScreen(prefs, {}, {}, {}) } }
        repeat(20) { compose.mainClock.advanceTimeByFrame() }
        Thread.sleep(1500)
        repeat(20) { compose.mainClock.advanceTimeByFrame() }
        println("ROOT COMPOSITIONS: " + n)
        compose.onRoot().captureRoboImage("build/screenshots/home.png")
    }

    @Test fun dragPdfOntoFolderTab() {
        val prefs = setupLibrary()
        val root = prefs.rootFolder
        compose.mainClock.autoAdvance = false
        compose.setContent { AppTheme { HomeScreen(prefs, {}, {}, {}) } }
        repeat(30) { compose.mainClock.advanceTimeByFrame() }
        val tab = compose.onNodeWithText("Invoices").fetchSemanticsNode().boundsInRoot
        val card = compose.onNodeWithText("Train tickets").fetchSemanticsNode().boundsInRoot
        compose.onRoot().performTouchInput {
            down(card.center)
            advanceEventTime(900)
            moveTo(card.center + androidx.compose.ui.geometry.Offset(5f, -40f))
            val steps = 20
            for (i in 1..steps) {
                val p = card.center + (tab.center - card.center) * (i / steps.toFloat())
                moveTo(p)
            }
        }
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.onRoot().captureRoboImage("build/screenshots/dragging.png")
        compose.onRoot().performTouchInput { up() }
        repeat(10) { compose.mainClock.advanceTimeByFrame() }
        Thread.sleep(1500)
        repeat(10) { compose.mainClock.advanceTimeByFrame() }
        assertTrue("moved into folder", File(root, "Invoices/Train tickets.pdf").exists())
        assertFalse("gone from unsorted", File(root, "Train tickets.pdf").exists())
    }

    @Test fun dragPdfOntoDropPanel() {
        val prefs = setupLibrary()
        val root = prefs.rootFolder
        compose.mainClock.autoAdvance = false
        compose.setContent { AppTheme { HomeScreen(prefs, {}, {}, {}) } }
        repeat(30) { compose.mainClock.advanceTimeByFrame() }
        val card = compose.onAllNodesWithText("Contract 2026").fetchSemanticsNodes().last().boundsInRoot // the grid card (the first is in Continue reading)
        compose.onRoot().performTouchInput { down(card.center); advanceEventTime(900); moveTo(card.center + androidx.compose.ui.geometry.Offset(0f, 30f)) }
        repeat(40) { compose.mainClock.advanceTimeByFrame() }
        val school = compose.onAllNodesWithText("School").fetchSemanticsNodes().maxBy { it.boundsInRoot.top }.boundsInRoot
        compose.onRoot().performTouchInput {
            for (i in 1..20) moveTo(card.center + (school.center - card.center) * (i / 20f))
        }
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.onRoot().captureRoboImage("build/screenshots/droppanel.png")
        compose.onRoot().performTouchInput { up() }
        repeat(10) { compose.mainClock.advanceTimeByFrame() }
        Thread.sleep(1500)
        repeat(10) { compose.mainClock.advanceTimeByFrame() }
        assertTrue(File(root, "School/Contract 2026.pdf").exists())
        assertEquals(4 to 12, prefs.progress(File(root, "School/Contract 2026.pdf")))
    }

    @Test fun settings() {
        val prefs = setupLibrary()
        compose.mainClock.autoAdvance = false
        compose.setContent { AppTheme { SettingsScreen(prefs) {} } }
        repeat(20) { compose.mainClock.advanceTimeByFrame() }
        compose.onRoot().captureRoboImage("build/screenshots/settings.png")
    }

    @Test fun permission() {
        compose.mainClock.autoAdvance = false
        compose.setContent { AppTheme { PermissionScreen {} } }
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        compose.onRoot().captureRoboImage("build/screenshots/permission.png")
    }

    @Test fun homeBookSeriesSortedByPart() {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val root = Files.createTempDirectory("Books").toFile()
        listOf("The Long Road - Part 3", "The Long Road", "The Long Road - Part 2", "Cookbook").forEach { FileOps.createBlankPdf(root, it, PageSize.A5) }
        val prefs = Prefs(ctx).apply { rootFolder = root; sortMode = SortMode.PART_FIRST }
        compose.mainClock.autoAdvance = false
        compose.setContent { AppTheme { HomeScreen(prefs, {}, {}, {}) } }
        repeat(20) { compose.mainClock.advanceTimeByFrame() }
        Thread.sleep(1500)
        repeat(20) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithText("Part 2").assertExists()
        compose.onNodeWithText("Part 1").assertExists()
        compose.onRoot().captureRoboImage("build/screenshots/home-series.png")
    }

    @Test fun viewerWithMenus() {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val root = Files.createTempDirectory("V").toFile()
        val f = File(root, "Story.pdf")
        com.tom_roush.pdfbox.pdmodel.PDDocument().use { d ->
            val p = com.tom_roush.pdfbox.pdmodel.PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle.A5); d.addPage(p)
            com.tom_roush.pdfbox.pdmodel.PDPageContentStream(d, p).use { cs ->
                cs.beginText(); cs.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA_BOLD, 22f); cs.newLineAtOffset(40f, 520f); cs.showText("Chapter 1"); cs.endText()
                cs.beginText(); cs.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 11f); cs.newLineAtOffset(40f, 480f); cs.showText("I was on a computer when it happened."); cs.endText()
            }
            d.save(f)
        }
        val prefs = Prefs(ctx).apply { rootFolder = root }
        compose.mainClock.autoAdvance = false
        compose.setContent { AppTheme { ViewerScreen(f, prefs, {}, {}) } }
        repeat(20) { compose.mainClock.advanceTimeByFrame() }
        Thread.sleep(1000)
        repeat(20) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithContentDescription("More").performClick()
        repeat(10) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithText("Contents").assertExists()
        compose.onNodeWithText("Night").assertExists()
        com.github.takahirom.roborazzi.captureScreenRoboImage("build/screenshots/viewer-menu.png")
    }
}
