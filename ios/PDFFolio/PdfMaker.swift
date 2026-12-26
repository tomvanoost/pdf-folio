import PDFKit
import UniformTypeIdentifiers
import Vision
import WebKit

enum PdfMaker {
    static func render(_ size: CGSize, _ draw: (UIGraphicsPDFRendererContext) -> Void) -> Data {
        UIGraphicsPDFRenderer(bounds: CGRect(origin: .zero, size: size)).pdfData(actions: draw)
    }

    static func blank(_ size: CGSize) -> Data { render(size) { $0.beginPage() } }

    static func photos(_ imgs: [UIImage]) -> Data {
        let a4 = PageSize.a4.size
        return render(a4) { c in
            for im in imgs {
                let page = im.size.width > im.size.height ? CGSize(width: a4.height, height: a4.width) : a4
                c.beginPage(withBounds: CGRect(origin: .zero, size: page), pageInfo: [:])
                let area = CGRect(origin: .zero, size: page).insetBy(dx: 18, dy: 18)
                let s = min(area.width / im.size.width, area.height / im.size.height)
                let w = im.size.width * s, h = im.size.height * s
                im.draw(in: CGRect(x: area.midX - w / 2, y: area.midY - h / 2, width: w, height: h))
            }
        }
    }

    /// Opens a photo at a sensible size, upright, as a JPEG so PDFs stay small.
    static func downsample(_ d: Data, max: CGFloat = 2400) -> UIImage? {
        guard let src = CGImageSourceCreateWithData(d as CFData, nil),
              let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: max,
              ] as CFDictionary) else { return nil }
        let im = UIImage(cgImage: cg)
        let opaque = [.none, .noneSkipLast, .noneSkipFirst].contains(cg.alphaInfo)
        return opaque ? im.jpegData(compressionQuality: 0.88).flatMap(UIImage.init) ?? im : im
    }

    /// Draws a page's own content (still as text and lines, not a picture) at the top left of a UIKit context.
    static func draw(_ page: PDFPage, in ctx: CGContext) {
        let size = page.visibleSize
        ctx.saveGState()
        ctx.translateBy(x: 0, y: size.height); ctx.scaleBy(x: 1, y: -1)
        if let ref = page.pageRef {
            ctx.concatenate(ref.getDrawingTransform(.cropBox, rect: CGRect(origin: .zero, size: size), rotate: 0, preserveAspectRatio: true))
            ctx.clip(to: ref.getBoxRect(.cropBox))
            ctx.drawPDFPage(ref)
        } else { page.draw(with: .cropBox, to: ctx) }
        ctx.restoreGState()
    }

    // MARK: text recognition

    /// Makes a copy of a scanned PDF with an invisible text layer, using the iPhone's own text recognition.
    static func ocr(_ url: URL, to out: URL, progress: @escaping @Sendable (Double) -> Void) throws {
        guard let doc = PDFDocument(url: url), !doc.isLocked, doc.pageCount > 0 else { throw AppError("This PDF can't be opened.") }
        var found = 0
        let data = render(PageSize.a4.size) { c in
            for i in 0..<doc.pageCount {
                autoreleasepool {
                    guard let page = doc.page(at: i) else { return }
                    let size = page.visibleSize
                    c.beginPage(withBounds: CGRect(origin: .zero, size: size), pageInfo: [:])
                    draw(page, in: c.cgContext)
                    if let cg = page.thumbnail(of: CGSize(width: size.width * 2.5, height: size.height * 2.5), for: .cropBox).cgImage {
                        let req = VNRecognizeTextRequest()
                        req.recognitionLevel = .accurate
                        let known = (try? req.supportedRecognitionLanguages()) ?? []
                        let want = known.filter { l in ["nl", "en", "de", "fr", "es"].contains { l.hasPrefix($0) } }
                        req.recognitionLanguages = want.sorted { a, _ in a.hasPrefix("nl") }
                        req.automaticallyDetectsLanguage = true
                        try? VNImageRequestHandler(cgImage: cg).perform([req])
                        c.cgContext.setTextDrawingMode(.invisible)
                        for o in req.results ?? [] {
                            guard let t = o.topCandidates(1).first?.string else { continue }
                            let b = o.boundingBox
                            let r = CGRect(x: b.minX * size.width, y: (1 - b.maxY) * size.height, width: b.width * size.width, height: b.height * size.height)
                            hidden(t, in: r, c.cgContext)
                            found += 1
                        }
                        c.cgContext.setTextDrawingMode(.fill)
                    }
                    progress(Double(i + 1) / Double(doc.pageCount))
                }
            }
        }
        if found == 0 { throw AppError("No text was found in this PDF.") }
        try data.write(to: out)
    }

    private static func hidden(_ t: String, in r: CGRect, _ ctx: CGContext) {
        let f = CTFontCreateWithName("Helvetica" as CFString, max(2, r.height * 0.8), nil)
        let line = CTLineCreateWithAttributedString(NSAttributedString(string: t, attributes: [.font: f]))
        let w = CTLineGetTypographicBounds(line, nil, nil, nil)
        guard w > 0 else { return }
        ctx.saveGState()
        ctx.translateBy(x: r.minX, y: r.maxY - r.height * 0.2)
        ctx.scaleBy(x: r.width / w, y: -1)
        ctx.textMatrix = .identity; ctx.textPosition = .zero
        ctx.setTextDrawingMode(.invisible)
        CTLineDraw(line, ctx)
        ctx.restoreGState()
    }
}

/// Word, Excel, PowerPoint and similar files to PDF, with the viewer built into iOS.
@MainActor
final class OfficeConverter: NSObject, WKNavigationDelegate {
    static let types: [UTType] = ["docx", "doc", "xlsx", "xls", "pptx", "ppt", "rtf", "txt", "html", "csv", "pages", "numbers", "key"].compactMap { UTType(filenameExtension: $0) }

    private var loaded: CheckedContinuation<Void, Error>?

    func convert(_ url: URL) async throws -> Data {
        let dir = Store.temp.appendingPathComponent("office-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let copy = dir.appendingPathComponent(url.lastPathComponent)
        try FileManager.default.copyItem(at: url, to: copy)

        let web = WKWebView(frame: CGRect(x: 0, y: 0, width: 794, height: 1123))
        web.navigationDelegate = self
        try await withCheckedThrowingContinuation { c in loaded = c; web.loadFileURL(copy, allowingReadAccessTo: dir) }
        try await Task.sleep(for: .milliseconds(600)) // pictures and fonts settle

        let r = UIPrintPageRenderer()
        r.addPrintFormatter(web.viewPrintFormatter(), startingAtPageAt: 0)
        let paper = CGRect(origin: .zero, size: PageSize.a4.size)
        r.setValue(paper, forKey: "paperRect")
        r.setValue(paper.insetBy(dx: 28, dy: 28), forKey: "printableRect")
        let n = r.numberOfPages
        guard n > 0 else { throw AppError("This file could not be converted.") }
        return PdfMaker.render(paper.size) { c in
            r.prepare(forDrawingPages: NSRange(location: 0, length: n))
            for i in 0..<n { c.beginPage(); r.drawPage(at: i, in: paper) }
        }
    }

    func webView(_ w: WKWebView, didFinish n: WKNavigation!) { loaded?.resume(); loaded = nil }
    func webView(_ w: WKWebView, didFail n: WKNavigation!, withError e: Error) { loaded?.resume(throwing: e); loaded = nil }
    func webView(_ w: WKWebView, didFailProvisionalNavigation n: WKNavigation!, withError e: Error) { loaded?.resume(throwing: e); loaded = nil }
}
