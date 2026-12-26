import PDFKit
import UIKit

/// Fonts you can pick for text; all are embedded in the saved PDF.
enum PdfFont: String, CaseIterable, Identifiable {
    case sans = "SANS", classic = "CLASSIC", serif = "SERIF", mono = "MONO", hand = "HAND", script = "SCRIPT"
    var id: String { rawValue }
    var label: String {
        switch self { case .sans: "Sans"; case .classic: "Arial-like"; case .serif: "Serif"; case .mono: "Typewriter"; case .hand: "Handwriting"; case .script: "Script" }
    }
    private var names: (String, String?) {
        switch self {
        case .sans: ("Lato-Regular", "Lato-Bold")
        case .classic: ("Helvetica", "Helvetica-Bold")
        case .serif: ("PTSerif-Regular", "PTSerif-Bold")
        case .mono: ("CourierPrime-Regular", "CourierPrime-Bold")
        case .hand: ("PatrickHand-Regular", nil)
        case .script: ("Pacifico-Regular", nil)
        }
    }
    func ui(_ size: CGFloat, bold: Bool = false) -> UIFont { UIFont(name: bold ? names.1 ?? names.0 : names.0, size: size) ?? .systemFont(ofSize: size, weight: bold ? .bold : .regular) }
    func attributes(_ size: CGFloat, bold: Bool, color: UIColor) -> [NSAttributedString.Key: Any] {
        var a: [NSAttributedString.Key: Any] = [.font: ui(size, bold: bold), .foregroundColor: color]
        if bold, names.1 == nil { a[.strokeWidth] = -3.5; a[.strokeColor] = color } // no bold file: thicken it
        return a
    }
}

enum ShapeKind: String, CaseIterable, Identifiable {
    case rect = "Box", ellipse = "Circle", line = "Line", arrow = "Arrow"
    var id: String { rawValue }
    var icon: String { switch self { case .rect: "rectangle"; case .ellipse: "circle"; case .line: "line.diagonal"; case .arrow: "arrow.up.right" } }
}

/// Something placed on a page. Coordinates are points from the page's top-left corner.
struct EditItem: Identifiable {
    enum Kind { case text, image, ink, box, shape }
    var id = UUID()
    var page: UUID
    var kind: Kind
    var rect = CGRect.zero // image and box; for text only the origin counts
    var color = 0
    // text
    var text = ""
    var size: CGFloat = 16
    var font = PdfFont.sans
    var bold = false
    var cover: CGRect? // the old words, painted over when existing text is changed
    var coverColor = 0xFFFFFF
    // image
    var image: UIImage?
    // ink and shapes
    var points: [CGPoint] = []
    var width: CGFloat = 2
    var shape = ShapeKind.rect
    var fill: Int?
    var alpha: CGFloat = 1

    var string: NSAttributedString {
        let p = NSMutableParagraphStyle(); p.lineHeightMultiple = 1
        var a = font.attributes(size, bold: bold, color: UIColor(rgb: color)); a[.paragraphStyle] = p
        return NSAttributedString(string: text, attributes: a)
    }

    var bounds: CGRect {
        switch kind {
        case .text:
            let s = string.size()
            return CGRect(origin: rect.origin, size: CGSize(width: max(s.width, size * 0.5), height: max(s.height, size)))
        case .image, .box: return rect
        case .ink, .shape:
            guard let f = points.first else { return .zero }
            var r = CGRect(origin: f, size: .zero)
            for q in points { r = r.union(CGRect(origin: q, size: .zero)) }
            let pad = width / 2 + (kind == .shape && shape == .arrow ? width * 2 : 1)
            return r.insetBy(dx: -pad, dy: -pad)
        }
    }

    func moved(_ dx: CGFloat, _ dy: CGFloat) -> EditItem {
        var i = self
        i.rect.origin.x += dx; i.rect.origin.y += dy
        i.points = points.map { CGPoint(x: $0.x + dx, y: $0.y + dy) }
        return i
    }

    /// Bigger or smaller around a fixed point.
    func scaled(_ f: CGFloat, around c: CGPoint) -> EditItem {
        var i = self
        func s(_ p: CGPoint) -> CGPoint { CGPoint(x: c.x + (p.x - c.x) * f, y: c.y + (p.y - c.y) * f) }
        i.rect = CGRect(origin: s(rect.origin), size: CGSize(width: rect.width * f, height: rect.height * f))
        i.points = points.map(s)
        if kind == .text { i.size = min(300, max(4, size * f)) }
        if kind == .ink { i.width = max(0.3, width * f) }
        return i
    }

    /// The same drawing is used on screen and in the saved PDF. `patches` first paints over changed text.
    func draw(_ c: CGContext) {
        let col = UIColor(rgb: color)
        c.saveGState()
        defer { c.restoreGState() }
        switch kind {
        case .text: string.draw(at: rect.origin)
        case .image: image?.draw(in: rect)
        case .box:
            if alpha < 1 { c.setBlendMode(.multiply) }
            c.setFillColor(col.withAlphaComponent(alpha).cgColor); c.fill(rect)
        case .ink:
            guard points.count > 1 else { return }
            c.setStrokeColor(col.cgColor); c.setLineWidth(width); c.setLineCap(.round); c.setLineJoin(.round)
            c.move(to: points[0])
            for i in 1..<points.count {
                let a = points[i - 1], b = points[i]
                c.addQuadCurve(to: CGPoint(x: (a.x + b.x) / 2, y: (a.y + b.y) / 2), control: a)
            }
            c.addLine(to: points[points.count - 1]); c.strokePath()
        case .shape:
            guard points.count == 2 else { return }
            let a = points[0], b = points[1]
            let r = CGRect(x: min(a.x, b.x), y: min(a.y, b.y), width: abs(a.x - b.x), height: abs(a.y - b.y))
            c.setStrokeColor(col.cgColor); c.setLineWidth(width); c.setLineCap(.round); c.setLineJoin(.round)
            switch shape {
            case .rect:
                if let fill { c.setFillColor(UIColor(rgb: fill).cgColor); c.fill(r) }
                c.stroke(r)
            case .ellipse:
                if let fill { c.setFillColor(UIColor(rgb: fill).cgColor); c.fillEllipse(in: r) }
                c.strokeEllipse(in: r)
            case .line, .arrow:
                c.move(to: a); c.addLine(to: b)
                if shape == .arrow {
                    let ang = atan2(b.y - a.y, b.x - a.x), l = max(8, width * 4)
                    for d in [CGFloat.pi * 0.83, -CGFloat.pi * 0.83] { c.move(to: b); c.addLine(to: CGPoint(x: b.x + cos(ang + d) * l, y: b.y + sin(ang + d) * l)) }
                }
                c.strokePath()
            }
        }
    }
    func drawCover(_ c: CGContext) {
        guard let cover else { return }
        c.setFillColor(UIColor(rgb: coverColor).cgColor); c.fill(cover)
    }
}

/// A page in the editor. `origin` is its place in the file on disk while its content is unchanged.
struct PageRef: Identifiable {
    var id = UUID()
    var page: PDFPage
    var owner: PDFDocument // keeps the page alive
    var origin: Int?
}

enum Tool: String, CaseIterable, Identifiable {
    case select = "Move", editText = "Edit text", text = "Add text", image = "Image", pen = "Draw", highlight = "Highlight"
    case underline = "Underline", strike = "Strike out", shape = "Shapes", sign = "Signature", erase = "Erase"
    var id: String { rawValue }
    var icon: String {
        switch self {
        case .select: "hand.point.up.left"
        case .editText: "character.cursor.ibeam"
        case .text: "textformat"
        case .image: "photo"
        case .pen: "pencil.tip"
        case .highlight: "highlighter"
        case .underline: "underline"
        case .strike: "strikethrough"
        case .shape: "square.on.circle"
        case .sign: "signature"
        case .erase: "eraser"
        }
    }
    var hint: String {
        switch self {
        case .select: "Tap something you added to move it. Pinch to change its size."
        case .editText: "Tap a line of text to change it."
        case .text: "Tap where the text should go."
        case .image: "Pick a photo to place on the page."
        case .pen: "Draw with your finger."
        case .highlight, .underline, .strike: "Drag over the text."
        case .shape: "Drag to draw a shape."
        case .sign: "Draw your signature, then place it."
        case .erase: "Drag over what should be covered up."
        }
    }
}

@MainActor
final class EditorModel: ObservableObject {
    @Published var pages: [PageRef] = []
    @Published var items: [EditItem] = []
    @Published var index = 0 { didSet { if index != oldValue { selected = nil; guides = [] } } }
    @Published var selected: UUID?
    @Published var tool = Tool.select { didSet { if tool != .select { selected = nil } } }
    @Published var color = 0
    @Published var width: CGFloat = 2.5
    @Published var shape = ShapeKind.rect
    @Published var filled = false
    @Published var dirty = false
    @Published private(set) var canUndo = false
    @Published private(set) var canRedo = false
    @Published var failed: String?
    var guides: [(vertical: Bool, at: CGFloat)] = []
    private var undos: [([PageRef], [EditItem])] = [], redos: [([PageRef], [EditItem])] = []
    private var lineCache: [ObjectIdentifier: [TextLine]] = [:]

    var current: PageRef? { pages.indices.contains(index) ? pages[index] : nil }
    var selectedItem: EditItem? { items.first { $0.id == selected } }

    func open(_ url: URL, page: Int) {
        guard pages.isEmpty else { return }
        guard let d = PDFDocument(url: url), !d.isLocked, d.pageCount > 0 else { failed = "This PDF can't be edited. It may be protected or damaged."; return }
        set(d, unchanged: true)
        index = min(page, pages.count - 1)
    }

    private func set(_ d: PDFDocument, unchanged: Bool) {
        pages = (0..<d.pageCount).compactMap { i in d.page(at: i).map { PageRef(page: $0, owner: d, origin: unchanged ? i : nil) } }
    }

    /// The AI made a new version of the whole document.
    func replaceAll(_ data: Data) {
        guard let d = PDFDocument(data: data), d.pageCount > 0 else { return }
        snapshot(); items = []; set(d, unchanged: false); index = min(index, pages.count - 1); selected = nil
    }

    func lines(_ p: PDFPage) -> [TextLine] {
        let k = ObjectIdentifier(p)
        if let l = lineCache[k] { return l }
        let l = p.textLines(); lineCache[k] = l
        return l
    }

    // MARK: undo

    func snapshot() {
        undos.append((pages, items)); if undos.count > 60 { undos.removeFirst() }
        redos = []; dirty = true; canUndo = true; canRedo = false
    }
    func undo() { if let s = undos.popLast() { redos.append((pages, items)); restore(s) } }
    func redo() { if let s = redos.popLast() { undos.append((pages, items)); restore(s) } }
    private func restore(_ s: ([PageRef], [EditItem])) {
        (pages, items) = s
        index = min(index, pages.count - 1); selected = nil; dirty = true
        canUndo = !undos.isEmpty; canRedo = !redos.isEmpty
    }

    // MARK: items

    func add(_ new: [EditItem], select: Bool = false) {
        guard !new.isEmpty else { return }
        snapshot(); items += new
        if select { tool = .select; selected = new.last?.id }
    }
    func update(_ i: EditItem) { if let n = items.firstIndex(where: { $0.id == i.id }) { items[n] = i } }
    func removeSelected() { guard selected != nil else { return }; snapshot(); items.removeAll { $0.id == selected }; selected = nil }
    func duplicateSelected() { guard var i = selectedItem?.moved(14, 14) else { return }; i.id = UUID(); i.cover = nil; add([i], select: true) }
    func arrange(front: Bool) {
        guard let n = items.firstIndex(where: { $0.id == selected }) else { return }
        snapshot(); let i = items.remove(at: n); items.insert(i, at: front ? items.count : 0)
    }
    func hit(_ p: CGPoint, slop: CGFloat) -> EditItem? {
        guard let id = current?.id else { return nil }
        return items.last { $0.page == id && $0.bounds.insetBy(dx: -slop, dy: -slop).contains(p) }
    }
    func place(_ img: UIImage, maxShare: CGFloat = 0.6) {
        guard let p = current else { return }
        let s = p.page.visibleSize, f = min(s.width * maxShare / img.size.width, s.height * maxShare / img.size.height)
        let w = img.size.width * f, h = img.size.height * f
        add([EditItem(page: p.id, kind: .image, rect: CGRect(x: (s.width - w) / 2, y: (s.height - h) / 2, width: w, height: h), image: img)], select: true)
    }

    /// Snaps to the middle, the edges and the other things on the page, and remembers the guide lines.
    func snap(_ i: EditItem, distance: CGFloat) -> EditItem {
        guard let p = current else { return i }
        let s = p.page.visibleSize, b = i.bounds
        var xs = [s.width / 2, 0, s.width], ys = [s.height / 2, 0, s.height]
        for o in items where o.page == p.id && o.id != i.id { let r = o.bounds; xs += [r.minX, r.midX, r.maxX]; ys += [r.minY, r.midY, r.maxY] }
        xs += lines(p.page).map(\.rect.minX)
        func best(_ c: [CGFloat], _ g: [CGFloat]) -> (CGFloat, CGFloat)? {
            var d = distance, r: (CGFloat, CGFloat)?
            for a in c { for x in g where abs(x - a) < d { d = abs(x - a); r = (x - a, x) } }
            return r
        }
        let x = best([b.midX, b.minX, b.maxX], xs), y = best([b.midY, b.minY, b.maxY], ys)
        guides = [x.map { (true, $0.1) }, y.map { (false, $0.1) }].compactMap { $0 }
        return i.moved(x?.0 ?? 0, y?.0 ?? 0)
    }

    /// Highlight, underline or strike out the lines a drag went over.
    func marks(from a: CGPoint, to b: CGPoint) -> [EditItem] {
        guard let p = current else { return [] }
        let r = CGRect(x: min(a.x, b.x), y: min(a.y, b.y), width: abs(a.x - b.x), height: abs(a.y - b.y))
        let hit = lines(p.page).filter { l in
            let over = min(l.rect.maxY, r.maxY) - max(l.rect.minY, r.minY)
            return (over > l.rect.height * 0.3 || (l.rect.minY...l.rect.maxY).contains(r.midY)) && l.rect.maxX > r.minX && l.rect.minX < r.maxX
        }.sorted { $0.rect.minY < $1.rect.minY }
        let hl = color == 0 ? 0xFFEB3B : color
        func box(_ q: CGRect, _ c: Int, _ al: CGFloat) -> EditItem { EditItem(page: p.id, kind: .box, rect: q, color: c, alpha: al) }
        if hit.isEmpty { return tool == .highlight && r.width > 3 && r.height > 3 ? [box(r, hl, 0.45)] : [] }
        let (from, to) = a.y <= b.y ? (a, b) : (b, a)
        return hit.enumerated().compactMap { n, l in
            let x0 = hit.count == 1 ? r.minX : n == 0 ? from.x : l.rect.minX
            let x1 = hit.count == 1 ? r.maxX : n == hit.count - 1 ? to.x : l.rect.maxX
            let left = min(max(x0, l.rect.minX), l.rect.maxX), w = min(max(x1, l.rect.minX), l.rect.maxX) - left
            guard w > 2 else { return nil }
            let th = max(0.7, l.size * 0.065)
            switch tool {
            case .underline: return box(CGRect(x: left, y: l.baseline + l.size * 0.09, width: w, height: th), color, 1)
            case .strike: return box(CGRect(x: left, y: l.baseline - l.size * 0.3, width: w, height: th), color == 0 ? 0xD32F2F : color, 1)
            default: return box(CGRect(x: left, y: l.rect.minY, width: w, height: l.rect.height), hl, 0.45)
            }
        }
    }

    // MARK: pages

    private func single(_ data: Data) -> PageRef? {
        guard let d = PDFDocument(data: data), let p = d.page(at: 0) else { return nil }
        return PageRef(page: p, owner: d, origin: nil)
    }
    func addBlank() {
        guard let p = current, let n = single(PdfMaker.blank(p.page.visibleSize)) else { return }
        snapshot(); pages.insert(n, at: index + 1); index += 1
    }
    func duplicatePage() {
        guard let p = current else { return }
        snapshot()
        var n = p; n.id = UUID()
        items += items.filter { $0.page == p.id }.map { var i = $0; i.id = UUID(); i.page = n.id; return i }
        pages.insert(n, at: index + 1); index += 1
    }
    func deletePage() {
        guard let p = current, pages.count > 1 else { return }
        snapshot(); items.removeAll { $0.page == p.id }; pages.remove(at: index); index = min(index, pages.count - 1)
    }
    func movePage(_ d: Int) {
        guard pages.indices.contains(index + d) else { return }
        snapshot(); pages.swapAt(index, index + d); index += d
    }
    func rotatePage() {
        guard let p = current else { return }
        let s = p.page.visibleSize
        let mine = items.filter { $0.page == p.id }
        guard let n = single(PdfMaker.render(CGSize(width: s.height, height: s.width)) { c in
            c.beginPage()
            c.cgContext.translateBy(x: s.height, y: 0); c.cgContext.rotate(by: .pi / 2)
            EditorModel.paint(p.page, mine, c.cgContext)
        }) else { return }
        snapshot(); items.removeAll { $0.page == p.id }; pages[index] = n
    }
    func insert(_ url: URL) -> Int {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard let data = try? Data(contentsOf: url), let d = PDFDocument(data: data), !d.isLocked, d.pageCount > 0 else { return 0 }
        snapshot()
        pages.insert(contentsOf: (0..<d.pageCount).compactMap { i in d.page(at: i).map { PageRef(page: $0, owner: d, origin: nil) } }, at: min(index + 1, pages.count))
        return d.pageCount
    }

    // MARK: saving

    static func paint(_ page: PDFPage, _ items: [EditItem], _ c: CGContext) {
        PdfMaker.draw(page, in: c)
        items.forEach { $0.drawCover(c) }
        items.forEach { $0.draw(c) }
    }

    /// The page with everything you added, still as real text. Links and form fields are kept.
    private func flattened(_ p: PageRef) -> PDFPage? {
        let mine = items.filter { $0.page == p.id }
        guard !mine.isEmpty else { return p.page.copy() as? PDFPage }
        let data = PdfMaker.render(p.page.visibleSize) { c in c.beginPage(); EditorModel.paint(p.page, mine, c.cgContext) }
        guard let d = PDFDocument(data: data), let out = d.page(at: 0)?.copy() as? PDFPage else { return nil }
        if p.page.rotation % 360 == 0 {
            let b = p.page.bounds(for: .cropBox)
            for a in p.page.annotations {
                guard let n = a.copy() as? PDFAnnotation else { continue }
                n.bounds = a.bounds.offsetBy(dx: -b.minX, dy: -b.minY)
                out.addAnnotation(n)
            }
        }
        return out
    }

    /// Writes the document. Pages you didn't touch are taken from the file as they are, so contents lists keep working.
    func save(source: URL, to target: URL) throws {
        let doc: PDFDocument
        if pages.contains(where: { $0.origin != nil }), let d = PDFDocument(url: source) { doc = d } else { doc = PDFDocument() }
        let originals = (0..<doc.pageCount).compactMap { doc.page(at: $0) }
        var used = Set<Int>(), out: [PDFPage] = []
        for p in pages {
            if let o = p.origin, originals.indices.contains(o), !used.contains(o), !items.contains(where: { $0.page == p.id }) { used.insert(o); out.append(originals[o]) }
            else if let f = flattened(p) { out.append(f) }
            else { throw AppError("Page \(out.count + 1) could not be saved.") }
        }
        let same = out.count == originals.count && zip(out, originals).allSatisfy { $0 === $1 }
        if !same {
            if out.count == originals.count, zip(out, originals).enumerated().allSatisfy({ i, z in z.0 === z.1 || !used.contains(i) }) {
                for i in out.indices where out[i] !== originals[i] { doc.removePage(at: i); doc.insert(out[i], at: i) }
            } else {
                while doc.pageCount > 0 { doc.removePage(at: doc.pageCount - 1) }
                for (i, p) in out.enumerated() { doc.insert(p, at: i) }
            }
        }
        let tmp = Store.temp.appendingPathComponent(UUID().uuidString + ".pdf")
        guard doc.write(to: tmp) else { throw AppError("The PDF could not be saved.") }
        try FileOps.replace(target, with: tmp)
        dirty = false
    }
}
