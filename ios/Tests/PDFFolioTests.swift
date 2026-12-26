import AVFoundation
import PDFKit
import XCTest
@testable import PDFFolio

@MainActor
final class PDFFolioTests: XCTestCase {
    private func tmp(_ n: String = "t.pdf") -> URL {
        let d = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try! FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d.appendingPathComponent(n)
    }
    private func book() -> URL {
        let blocks: [JSON] = [
            ["type": "heading", "text": "Chapter 1", "level": 1], ["type": "paragraph", "text": "It was a dark night. The wind was cold and the rain fell on the roof of the old house."],
            ["type": "pageBreak"], ["type": "heading", "text": "Chapter 2", "level": 1], ["type": "paragraph", "text": "The next morning the sun was back and all of the birds sang."],
        ]
        let u = tmp("Story.pdf")
        try! AiLayout.render(["blocks": blocks]).write(to: u)
        return u
    }

    func testFontsAreBundled() {
        for f in PdfFont.allCases { XCTAssertFalse(f.ui(12, bold: true).fontName.hasPrefix(".SF"), f.label) }
    }

    func testBookParts() {
        XCTAssertEqual(BookParts.fromTitle("Wings of Fire 2 - The Lost Heir").part, 2)
        XCTAssertEqual(BookParts.fromTitle("Wings of Fire 2 - The Lost Heir").series, "wings of fire")
        XCTAssertEqual(BookParts.fromTitle("Mijn boek deel drie").part, 3)
        XCTAssertEqual(BookParts.fromTitle("Saga Book IV").part, 4)
        XCTAssertNil(BookParts.fromTitle("Contract").part)
        let f = ["Saga part 3", "Saga", "Saga part 2"].map { URL(fileURLWithPath: "/x/\($0).pdf") }
        XCTAssertEqual(BookParts.sort(f, latestFirst: false).map { $0.lastPathComponent }, ["Saga.pdf", "Saga part 2.pdf", "Saga part 3.pdf"])
        XCTAssertEqual(BookParts.sort(f, latestFirst: true).first?.lastPathComponent, "Saga part 3.pdf")
    }

    func testStructure() {
        let t = DocText.load(book())
        XCTAssertEqual(t.result.chapters.map(\.title), ["Chapter 1", "Chapter 2"])
        XCTAssertEqual(t.language, "en")
        XCTAssertEqual(Audiobook.sections(t.result).map(\.title), ["Chapter 1", "Chapter 2"])
        XCTAssertTrue(Voices.script(t.result.pages).contains { $0.text == "It was a dark night." }, "\(t.result.pages)")
    }

    func testAiFitsOnePage() {
        let b: [JSON] = [["type": "banner", "text": "Party", "subtitle": "Saturday"]] + (0..<40).map { ["type": "paragraph", "text": "Line \($0)"] }
        XCTAssertEqual(PDFDocument(data: AiLayout.render(["fitOnePage": true, "blocks": b]))?.pageCount, 1)
        XCTAssertGreaterThan(PDFDocument(data: AiLayout.render(["blocks": b]))!.pageCount, 1)
    }

    func testGeminiAnswer() throws {
        let (r, d) = try Gemini.parse("```json\n{\"reply\":\"Klaar\",\"document\":{\"blocks\":[]}}\n```")
        XCTAssertEqual(r, "Klaar"); XCTAssertNotNil(d["blocks"])
        XCTAssertThrowsError(try Gemini.parse("sorry"))
    }

    func testEditAndSave() throws {
        let u = book(), m = EditorModel()
        m.open(u, page: 0)
        XCTAssertEqual(m.pages.count, 2)
        m.add([EditItem(page: m.current!.id, kind: .text, rect: CGRect(x: 100, y: 400, width: 0, height: 0), text: "Hello there")])
        m.undo(); XCTAssertTrue(m.items.isEmpty)
        m.redo(); XCTAssertEqual(m.items.count, 1)
        m.index = 1; m.addBlank(); m.index = 0; m.movePage(1)
        try m.save(source: u, to: u)
        let d = PDFDocument(url: u)!
        XCTAssertEqual(d.pageCount, 3)
        XCTAssertTrue(d.page(at: 0)!.string!.contains("Chapter 2"))
        XCTAssertTrue(d.page(at: 1)!.string!.contains("Hello there"))
        XCTAssertTrue(d.page(at: 1)!.string!.contains("Chapter 1"))
        // The text is where it was put
        let l = d.page(at: 1)!.textLines().first { $0.text.contains("Hello") }!
        XCTAssertEqual(l.rect.minX, 100, accuracy: 3); XCTAssertEqual(l.rect.midY, 410, accuracy: 8)
    }

    func testOnlyOnePageChanged() throws {
        let u = book(), m = EditorModel()
        m.open(u, page: 1)
        m.add([EditItem(page: m.current!.id, kind: .text, rect: CGRect(x: 60, y: 500, width: 0, height: 0), text: "Added")])
        try m.save(source: u, to: u)
        let d = PDFDocument(url: u)!
        XCTAssertEqual(d.pageCount, 2)
        XCTAssertTrue(d.page(at: 0)!.string!.contains("Chapter 1"))
        XCTAssertTrue(d.page(at: 1)!.string!.contains("Added"))
    }

    func testRotatedPagesKeepTheirPlace() throws {
        let u = book()
        let src = PDFDocument(url: u)!
        src.page(at: 0)!.rotation = 90
        let r = tmp(); src.write(to: r)
        let m = EditorModel(); m.open(r, page: 0)
        let size = m.current!.page.visibleSize
        XCTAssertGreaterThan(size.width, size.height)
        let before = m.current!.page.textLines().first { $0.text.contains("Chapter 1") }!.rect
        m.add([EditItem(page: m.current!.id, kind: .box, rect: CGRect(x: 10, y: 10, width: 5, height: 5), color: 0xFF0000)])
        try m.save(source: r, to: r)
        let after = PDFDocument(url: r)!.page(at: 0)!.textLines().first { $0.text.contains("Chapter 1") }!.rect
        XCTAssertEqual(before.midX, after.midX, accuracy: 3); XCTAssertEqual(before.midY, after.midY, accuracy: 3)
        // and turning a page swaps its sides
        let n = EditorModel(); n.open(u, page: 0); n.rotatePage()
        XCTAssertGreaterThan(n.current!.page.visibleSize.width, n.current!.page.visibleSize.height)
        XCTAssertTrue(n.current!.page.string!.contains("Chapter 1"))
    }

    func testScannedPageGetsText() throws {
        let page = PDFDocument(url: book())!.page(at: 0)!
        let scan = tmp("Scan.pdf"), out = tmp("Out.pdf")
        try PdfMaker.photos([page.thumbnail(of: CGSize(width: 1600, height: 2200), for: .cropBox)]).write(to: scan)
        XCTAssertFalse(PDFDocument(url: scan)!.string?.contains("dark night") ?? false)
        try PdfMaker.ocr(scan, to: out) { _ in }
        XCTAssertTrue(PDFDocument(url: out)!.string!.contains("dark night"), PDFDocument(url: out)!.string!)
    }

    func testOfficeFile() async throws {
        let rtf = tmp("Letter.rtf")
        try "{\\rtf1\\ansi Dear reader, this is a letter.\\par}".write(to: rtf, atomically: true, encoding: .utf8)
        let d = PDFDocument(data: try await OfficeConverter().convert(rtf))
        XCTAssertTrue(d?.string?.contains("Dear reader") ?? false)
    }

    func testMovingKeepsProgress() throws {
        let s = Store()
        let a = s.root.appendingPathComponent("p-test.pdf"), b = s.root.appendingPathComponent("F/p-test.pdf")
        s.setProgress(a, page: 4, total: 9); s.toggleBookmark(a, 2)
        s.moved(a, to: b)
        XCTAssertNil(s.progress(a)); XCTAssertEqual(s.progress(b)?.page, 4); XCTAssertEqual(s.bookmarks(b), [2])
        s.moved(b, to: nil); XCTAssertNil(s.progress(b))
    }

    func testSpeechFile() async throws {
        guard let v = Voices.pick(nil, "en") else { throw XCTSkip("no voices on this simulator") }
        let u = tmp("a.caf"), w = SpeechWriter(url: u)
        try await w.add(Spoken(page: 0, text: "Hello world.", pauseAfter: 0.5), voice: v, rate: 1)
        try await w.add(Spoken(page: 0, text: "Second sentence."), voice: v, rate: 1)
        w.close()
        try XCTSkipIf(w.seconds == 0, "the simulator made no sound")
        XCTAssertEqual(try AVAudioPlayer(contentsOf: u).duration, w.seconds, accuracy: 0.3)
    }
}
