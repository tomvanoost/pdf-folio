package app.pdffolio

import androidx.compose.ui.geometry.Rect
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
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
class ReadingTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var dir: File

    @Before fun setup() {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx); BookParts.init(ctx)
        dir = Files.createTempDirectory("read").toFile()
    }

    private fun line(t: String, top: Float, size: Float = 11f, left: Float = 72f, right: Float = 520f, bold: Boolean = false) =
        TextLine(t, left, top, right, top + size * 1.2f, top + size, size, bold = bold)

    @Test fun sentencesKeepAbbreviationsAndNumbers() {
        val s = ReadAloud.sentences("Mr. Smith paid 3.5 euro. Then he left! Did he? Yes \"really.\" The end")
        assertEquals(listOf("Mr. Smith paid 3.5 euro.", "Then he left!", "Did he?", "Yes \"really.\"", "The end"), s)
    }

    @Test fun findsChaptersSkipsPageNumbersAndSplitsInlineChapter() {
        val pages = mapOf(
            0 to listOf(
                line("Chapter 1", 80f, 24f, right = 200f),
                line("The Computer", 115f, 20f, right = 260f),
                line("I was on a computer when it happened. It was late.", 160f),
                line("The screen went dark.", 175f, right = 240f),
                line("Nobody noticed at first.", 200f, left = 90f),
                line("1", 800f, right = 80f),
            ),
            1 to listOf(
                line("Chapter 2 I was on a computer again, typing a very long story about everything that happened that night.", 80f),
                line("It went on and on.", 95f),
                line("2", 800f, right = 80f),
            ),
        )
        val r = DocStructure.analyze(pages)
        val p0 = r.pages[0]!!
        assertEquals(Block(true, "Chapter 1. The Computer"), p0[0])
        assertFalse(p0.any { it.text == "1" })
        assertTrue(p0.count { !it.heading } >= 2) // paragraph break before the indented line
        val p1 = r.pages[1]!!
        assertEquals(Block(true, "Chapter 2"), p1[0])
        assertTrue(p1[1].text.startsWith("I was on a computer again"))
        assertEquals(listOf(0, 1), r.chapters.map { it.page })
        assertEquals("nl", DocStructure.language("Het was een koude dag en de kat zat op het dak van het huis, maar ik zag niet wat er met de hond was."))
        assertEquals("en", DocStructure.language("It was a cold day and the cat was on the roof of the house, but I did not see what was with the dog."))
    }

    @Test fun bookPartsFromNames() {
        fun part(n: String) = BookParts.fromTitle(n).second
        assertEquals(2, part("Harry Potter Part 2"))
        assertEquals(3, part("De Reis - Deel 3"))
        assertEquals(2, part("Saga Book II"))
        assertEquals(4, part("Saga vol.4"))
        assertEquals(2, part("Saga 2"))
        assertEquals(3, part("Saga (3)"))
        assertEquals(2, part("Saga part two"))
        assertEquals(2, part("Second Book of Saga"))
        assertNull(part("Contract 2026"))
        assertNull(part("Saga"))
        assertEquals(BookParts.fromTitle("Saga").first, BookParts.fromTitle("Saga - Part 2").first)
        assertEquals(2, BookParts.fromText(listOf("SAGA", "Part Two", "Some text that is long enough to not count")))
        assertEquals(3, BookParts.fromText(listOf("Deel 3")))
    }

    @Test fun sortsSeriesByPartAndFindsPartInsidePdf() {
        val names = listOf("Saga Part 3", "Saga", "Saga Part 2", "Other book")
        names.forEach { FileOps.createBlankPdf(dir, it, PageSize.A4) }
        // a PDF with no number in its name but "Part Four" on its first page
        val inside = File(dir, "Saga the end.pdf")
        PDDocument().use { d ->
            val p = PDPage(PDRectangle.A5); d.addPage(p)
            PDPageContentStream(d, p).use { cs ->
                cs.beginText(); cs.setFont(PDType1Font.HELVETICA_BOLD, 20f); cs.newLineAtOffset(60f, 500f); cs.showText("Part Four"); cs.endText()
            }
            d.save(inside)
        }
        assertTrue(BookParts.needsScan(inside))
        assertTrue(BookParts.scan(inside))
        assertFalse(BookParts.needsScan(inside))
        assertEquals(4, BookParts.quick(inside).part)

        val first = FileOps.list(dir, SortMode.PART_FIRST).pdfs.map { it.nameWithoutExtension }
        assertEquals(listOf("Saga", "Saga Part 2", "Saga Part 3"), first.filter { it.startsWith("Saga") && it != "Saga the end" })
        val latest = FileOps.list(dir, SortMode.PART_LATEST).pdfs.map { it.nameWithoutExtension }
        assertEquals(listOf("Saga Part 3", "Saga Part 2", "Saga"), latest.filter { it.startsWith("Saga") && it != "Saga the end" })
        val all = FileOps.list(dir, SortMode.NAME).pdfs
        val saga = all.first { it.nameWithoutExtension == "Saga" }
        assertTrue("no number but in a series -> part 1", BookParts.inSeries(saga, all))
        assertEquals(1, BookParts.quick(saga).part)
        assertFalse(BookParts.inSeries(all.first { it.nameWithoutExtension == "Other book" }, all))
    }

    @Test fun searchFindsWordsWithPosition() {
        val lines = mapOf(0 to listOf(line("Hello world hello", 100f, right = 172f)), 2 to listOf(line("say HELLO", 50f)))
        val hits = searchLines(lines, "hello")
        assertEquals(3, hits.size)
        assertEquals(listOf(0, 0, 2), hits.map { it.page })
        assertEquals(72f - 1, hits[0].rect.left, 0.01f)
        assertTrue(hits[1].rect.left > 130f)
    }

    @Test fun outlineMovePageAndInsertPdf() {
        val f = File(dir, "book.pdf")
        PDDocument().use { d ->
            repeat(3) { i ->
                val p = PDPage(PDRectangle.A5); d.addPage(p)
                PDPageContentStream(d, p).use { cs -> cs.beginText(); cs.setFont(PDType1Font.HELVETICA, 12f); cs.newLineAtOffset(40f, 500f); cs.showText("Page ${i + 1}"); cs.endText() }
            }
            val outline = PDDocumentOutline(); d.documentCatalog.documentOutline = outline
            listOf("Start" to 0, "Middle" to 2).forEach { (t, pg) -> outline.addLast(PDOutlineItem().apply { title = t; setDestination(d.getPage(pg)) }) }
            d.save(f)
        }
        assertEquals(listOf(Chapter("Start", 0, 0), Chapter("Middle", 2, 0)), PdfText.outline(f))

        PdfWriter.modify(f) { movePage(it, 2, 0) }
        fun pages() = PDDocument.load(f).use { d -> (1..d.numberOfPages).map { i -> PDFTextStripper().apply { startPage = i; endPage = i }.getText(d).trim() } }
        assertEquals(listOf("Page 3", "Page 1", "Page 2"), pages())

        val other = FileOps.createBlankPdf(dir, "two", PageSize.A4)
        PdfWriter.modify(other) { it.addPage(PDPage(PDRectangle.A4)) }
        PDDocument.load(other).use { src -> PdfWriter.modify(f) { assertEquals(2, insertPages(it, src, 0)) } }
        assertEquals(listOf("Page 3", "", "", "Page 1", "Page 2"), pages())
    }

    @Test fun seriesWithSubtitlesAndUnnumberedFirstBook() {
        assertEquals("wings of fire" to 2, BookParts.fromTitle("Wings of Fire 2 - The Lost Heir"))
        listOf("Wings of Fire - The Dragonet Prophecy", "Wings of Fire 2 - The Lost Heir", "Wings of Fire 3 - The Hidden Kingdom", "Cookbook")
            .forEach { FileOps.createBlankPdf(dir, it, PageSize.A5) }
        val all = FileOps.list(dir, SortMode.NAME).pdfs
        val first = all.first { it.name.startsWith("Wings of Fire - ") }
        assertTrue(BookParts.inSeries(first, all))
        assertEquals(1, BookParts.quick(first).part)
        val sorted = FileOps.list(dir, SortMode.PART_FIRST).pdfs.map { it.nameWithoutExtension }.filter { it.startsWith("Wings") }
        assertEquals(listOf("Wings of Fire - The Dragonet Prophecy", "Wings of Fire 2 - The Lost Heir", "Wings of Fire 3 - The Hidden Kingdom"), sorted)
        val latest = FileOps.list(dir, SortMode.PART_LATEST).pdfs.map { it.nameWithoutExtension }.filter { it.startsWith("Wings") }
        assertEquals(sorted.reversed(), latest)
    }

    @Test fun changedTextOnPhotoGetsNoWhiteBoxAndShapesAreDrawn() {
        val f = FileOps.createBlankPdf(dir, "photo", PageSize.A4)
        val bmp = android.graphics.Bitmap.createBitmap(30, 40, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF336699.toInt()) }
        PdfWriter.applyToFile(ctx, f, listOf(ImageItem(newId(), 0, 0f, 0f, 595f, 842f, bmp),
            TextItem(newId(), 0, 60f, 500f, "Ethan van Oost", 72f, 0xFFFFFFFF.toInt(), font = PdfFont.CLASSIC)))
        val l = PdfText.extract(f)[0]!!.single()
        val cover = Rect(l.left - 1, l.top - 1, l.right + 1.5f, l.bottom + 1)
        val out = File(dir, "prev.pdf")
        assertTrue("old words can be removed cleanly", PdfWriter.previewWithout(f, out, mapOf(0 to listOf(cover))).isEmpty())
        PdfWriter.applyToFile(ctx, f, listOf(
            TextItem(newId(), 0, l.left, 500f, "Ethan van Oost!", 72f, 0xFFFFFFFF.toInt(), cover = cover, sourceKey = "0:0", font = PdfFont.CLASSIC, pdfFontRef = l.fontRef),
            ShapeItem(newId(), 0, ShapeKind.ARROW, 50f, 700f, 200f, 760f, 0xFFD32F2F.toInt(), 3f),
            ShapeItem(newId(), 0, ShapeKind.ELLIPSE, 300f, 650f, 400f, 720f, 0xFF1565C0.toInt(), 2f, fill = 0xFFBBDEFB.toInt()),
        ))
        val after = PdfText.extract(f)[0]!!
        assertEquals(listOf("Ethan van Oost!"), after.map { it.text })
        val ops = PDDocument.load(f).use { d ->
            val p = com.tom_roush.pdfbox.pdfparser.PDFStreamParser(d.getPage(0)); p.parse()
            p.tokens.filterIsInstance<com.tom_roush.pdfbox.contentstream.operator.Operator>().map { it.name }
        }
        assertFalse("no white patch painted", ops.contains("re"))
        assertTrue("ellipse curves", ops.count { it == "c" } >= 4)
        assertTrue("arrow head filled", ops.contains("f"))
    }

    @Test fun speechBubbleNamesAreSpeakersNotChapters() {
        val pages = mapOf(0 to listOf(
            line("Le chien, zei ze tegen de kat van de buren. Tu es un chien.", 100f, 14f),
            line("CHARLIE", 130f, 9f, right = 120f, bold = true),
            line("Het is een kat, Mila.", 145f, 13f, right = 250f),
            line("MILA", 190f, 9f, left = 400f, right = 440f, bold = true),
            line("Dat weet hij niet.", 205f, 13f, left = 380f, right = 520f),
            line("De herkansing was een week later. Charlie sloot zijn ogen bij elke vraag.", 260f, 14f),
            line("Hij liep over de ophaalbrug, langs de blaffende hond, de hal in.", 278f, 14f),
        ))
        val r = DocStructure.analyze(pages)
        assertTrue(r.chapters.isEmpty())
        val text = r.pages[0]!!.joinToString(" | ") { it.text }
        assertFalse(r.pages[0]!!.any { it.heading })
        assertTrue(text, text.contains("Het is een kat, Mila, zegt Charlie."))
        assertTrue(text, text.contains("Dat weet hij niet, zegt Mila."))
        // natural voice pieces: a few sentences each (first one short for a quick start)
        val parts = buildSpeechParts(r.pages[0]!!, true).filterIsInstance<Say>()
        assertTrue(parts.size <= 6); assertTrue(parts.all { it.text.length < 400 })
    }

    @Test fun multiWordSpeakerIsSaidAfterTheMessage() {
        val pages = mapOf(0 to listOf(
            line("Het was een drukke markt en iedereen liep door elkaar heen.", 60f, 14f),
            line("DE VERKOPER", 100f, 9f, left = 300f, right = 380f, bold = true),
            line("Dames en heren! Dit is de WoodWorks 3000!", 118f, 13f, left = 40f, right = 380f),
            line("Hij maakt een zwaluwstaartverbinding in", 134f, 13f, left = 40f, right = 360f),
            line("vier minuten! Perfect! Elke keer! Geen", 150f, 13f, left = 40f, right = 350f),
            line("mens ter wereld kan dat!", 166f, 13f, left = 40f, right = 250f),
            line("Iedereen keek met open mond naar de machine.", 220f, 14f),
        ))
        val r = DocStructure.analyze(pages)
        val blocks = r.pages[0]!!
        assertTrue(r.chapters.isEmpty()); assertFalse(blocks.any { it.heading })
        val bubble = blocks.first { it.text.startsWith("Dames") }.text
        assertEquals("Dames en heren! Dit is de WoodWorks 3000! Hij maakt een zwaluwstaartverbinding in vier minuten! Perfect! Elke keer! Geen mens ter wereld kan dat! zegt De verkoper.", bubble)
        assertTrue(blocks.last().text.startsWith("Iedereen keek"))
    }
}
