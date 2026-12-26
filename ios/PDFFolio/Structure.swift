import PDFKit

/// A line of text on a page. Coordinates are points from the page's top-left corner.
struct TextLine {
    var text: String
    var rect: CGRect
    var size: CGFloat
    var bold = false
    var fontName = ""
    var color = 0
    var baseline: CGFloat { rect.maxY - size * 0.22 }

    /// The bundled font that looks most like the PDF's own font.
    var closestFont: PdfFont {
        let n = fontName.lowercased()
        func has(_ l: [String]) -> Bool { l.contains { n.contains($0) } }
        if has(["courier", "mono", "consol", "typewriter"]) { return .mono }
        if has(["times", "serif", "georgia", "garamond", "cambria", "minion", "roman", "book", "palatino", "baskerville"]) && !n.contains("sans") { return .serif }
        if has(["lato", "calibri", "segoe", "roboto", "open", "source", "noto", "verdana", "tahoma"]) { return .sans }
        if has(["patrick"]) { return .hand }
        if has(["pacifico"]) { return .script }
        return .classic
    }
}

extension PDFPage {
    /// The page's size as you see it (crop box, with rotation).
    var visibleSize: CGSize {
        let b = bounds(for: .cropBox)
        return rotation % 180 == 0 ? b.size : CGSize(width: b.height, height: b.width)
    }

    /// From PDF page space to points from the top-left corner of the visible page.
    var toTopLeft: CGAffineTransform {
        let b = bounds(for: .cropBox)
        let t = CGAffineTransform(translationX: -b.minX, y: -b.minY)
        switch ((rotation % 360) + 360) % 360 {
        case 90: return t.concatenating(CGAffineTransform(a: 0, b: 1, c: 1, d: 0, tx: 0, ty: 0))
        case 180: return t.concatenating(CGAffineTransform(a: -1, b: 0, c: 0, d: 1, tx: b.width, ty: 0))
        case 270: return t.concatenating(CGAffineTransform(a: 0, b: -1, c: -1, d: 0, tx: b.height, ty: b.width))
        default: return t.concatenating(CGAffineTransform(a: 1, b: 0, c: 0, d: -1, tx: 0, ty: b.height))
        }
    }

    func textLines() -> [TextLine] {
        guard let all = selection(for: NSRange(location: 0, length: numberOfCharacters)) else { return [] }
        let m = toTopLeft
        return all.selectionsByLine().compactMap { s in
            guard let t = s.string?.trimmingCharacters(in: .whitespacesAndNewlines), !t.isEmpty else { return nil }
            let r = s.bounds(for: self).applying(m)
            guard r.width > 0.5, r.height > 0.5 else { return nil }
            var line = TextLine(text: t, rect: r, size: r.height / 1.2)
            if let a = s.attributedString, a.length > 0 {
                let at = a.attributes(at: min(a.length - 1, a.length / 2), effectiveRange: nil)
                if let f = at[.font] as? UIFont {
                    line.fontName = f.fontName
                    // Some PDFs scale 1-pt text with a matrix; then the height is the only honest size.
                    if f.pointSize > r.height * 0.4, f.pointSize < r.height * 1.6 { line.size = f.pointSize }
                    line.bold = f.fontDescriptor.symbolicTraits.contains(.traitBold) || f.fontName.lowercased().contains("bold")
                }
                if let c = at[.foregroundColor] as? UIColor { line.color = c.rgb }
            }
            return line
        }
    }
}

struct Block: Equatable { var heading: Bool; var text: String }
struct Chapter: Identifiable, Equatable { var title: String; var page: Int; var level = 0; var id: String { "\(page)-\(title)" } }

/// Works out headings, paragraphs and running headers from a document's lines, for reading aloud and the contents list.
enum DocStructure {
    private static func rx(_ p: String) -> NSRegularExpression { try! NSRegularExpression(pattern: p, options: [.caseInsensitive]) }
    private static let num = "(\\d{1,3}|[ivxlc]{1,7}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|een|twee|drie|vier|vijf|zes|zeven|acht|negen|tien|elf|twaalf|dertien|veertien|vijftien|zestien|zeventien|achttien|negentien|twintig|first|second|third|eerste|tweede|derde)"
    static let chapterStart = rx("^(chapter|hoofdstuk|chapitre|kapitel|cap[ií]tulo|capitolo|part|deel|book|boek|section|sectie|act|episode|aflevering)\\s+\(num)\\b[.:\\-–—]?")
    private static let named = rx("^(prologue|proloog|prolog|epilogue|epiloog|epilog|introduction|inleiding|preface|voorwoord|foreword|afterword|nawoord|contents|inhoud|inhoudsopgave|table of contents|appendix|bijlage|acknowledge?ments|dankwoord|conclusion|conclusie|summary|samenvatting)\\b.{0,50}$")
    private static let pageNumber = rx("^(page|pagina|p\\.)?\\s*\\d{1,4}(\\s*(of|/|van)\\s*\\d{1,4})?$|^[-–—]\\s*\\d{1,4}\\s*[-–—]$|^[ivxlc]{1,6}$")

    struct Result { var pages: [[Block]] = []; var chapters: [Chapter] = [] }

    static func analyze(_ pages: [[TextLine]]) -> Result {
        let all = pages.flatMap { $0 }
        guard !all.isEmpty else { return Result(pages: pages.map { _ in [] }) }
        let body = bodySize(all)
        let boldBody = all.filter(\.bold).reduce(0) { $0 + $1.text.count } > all.reduce(0) { $0 + $1.text.count } / 2
        let furniture = runningHeaders(pages)
        let says = ["nl": "zegt", "de": "sagt", "fr": "dit", "es": "dice"][language(all.prefix(600).map(\.text).joined(separator: " "))] ?? "says"
        var out = Result()
        for (p, raw) in pages.enumerated() {
            let ls = raw.sorted { abs($0.rect.minY - $1.rect.minY) > 2 ? $0.rect.minY < $1.rect.minY : $0.rect.minX < $1.rect.minX }
            let maxRight = ls.map(\.rect.maxX).max() ?? 0
            var blocks: [Block] = [], para = "", heading = "", speakerName: String?
            var prev: TextLine?
            func flushPara() {
                var t = para.trimmingCharacters(in: .whitespaces)
                if let last = t.last {
                    if let n = speakerName {
                        if last == "." { t = t.dropLast() + ", \(says) \(n)." }
                        else if "!?…".contains(last) { t += " \(says) \(n)." }
                        else { t += ", \(says) \(n)." }
                    }
                    blocks.append(Block(heading: false, text: t))
                }
                para = ""; speakerName = nil
            }
            func flushHeading() {
                let h = heading.trimmingCharacters(in: .whitespaces)
                if !h.isEmpty {
                    blocks.append(Block(heading: true, text: h))
                    out.chapters.append(Chapter(title: String(h.prefix(90)), page: p, level: chapterStart.matches(h) || named.matches(h) ? 0 : 1))
                }
                heading = ""
            }
            for (i, l) in ls.enumerated() {
                let t = l.text
                let big = l.size >= body * 1.25
                let edge = i < 2 || i >= ls.count - 2
                if edge, !big, pageNumber.matches(t) || furniture.contains(norm(t)) { continue }
                let starts = chapterStart.first(t)
                let ends = t.last.map { ".!?,".contains($0) } ?? false
                let letters = t.filter { $0.isLetter || $0.isNumber }.count
                let gap = prev.map { l.rect.minY - $0.rect.maxY } ?? .greatestFiniteMagnitude
                let isHeading = t.count <= 90 && (
                    (big && (letters >= 2 || Int(t) != nil) && !(ends && starts == nil) && !(speaker(t) && (l.size < body * 1.6 || !t.contains(" "))))
                    || (starts != nil && t.count <= 60 && !t.hasSuffix(","))
                    || (named.matches(t) && t.count <= 40)
                    || (l.bold && !boldBody && !speaker(t) && t.count <= 70 && !t.hasSuffix(".") && !t.hasSuffix(",") && (2...10).contains(t.split(separator: " ").count)
                        && l.size >= body * 0.95 && gap > l.size * 0.4))
                if isHeading {
                    flushPara()
                    if let c = heading.last { heading += c.isLetter || c.isNumber ? ". " : " " }
                    heading += t
                } else if t.count > 60, let m = starts, let r = Range(m.range, in: t) {
                    // "Chapter 1 I was on a computer…" on one line: split off the label
                    flushPara(); flushHeading()
                    heading = String(t[r]).trimmingCharacters(in: CharacterSet(charactersIn: " .:-–—")); flushHeading()
                    para = String(t[r.upperBound...]).trimmingCharacters(in: .whitespaces)
                } else {
                    flushHeading()
                    if let pv = prev, !para.isEmpty {
                        let stop = pv.text.last.map { ".!?\"”:".contains($0) } ?? false
                        if gap > l.size * 0.9 || (speakerName == nil && stop && (pv.rect.maxX < maxRight - body * 4 || l.rect.minX - pv.rect.minX > body * 1.2)) { flushPara() }
                    }
                    if speaker(t) { flushPara(); speakerName = t.lowercased().capitalizedFirst }
                    else if para.hasSuffix("-"), t.first?.isLowercase == true { para = para.dropLast() + t }
                    else { para += (para.isEmpty ? "" : " ") + t }
                }
                prev = l
            }
            flushHeading(); flushPara()
            out.pages.append(blocks)
        }
        // A heading on almost every page is a running title, not a chapter
        let counts = Dictionary(grouping: out.chapters) { norm($0.title) }.mapValues(\.count)
        out.chapters = out.chapters.filter { counts[norm($0.title)]! <= max(2, pages.count / 4) }
        return out
    }

    /// A name in capitals above a speech bubble.
    private static func speaker(_ t: String) -> Bool {
        (2...30).contains(t.count) && t.split(separator: " ").count <= 3 && t.contains(where: \.isLetter)
            && t.allSatisfy { $0.isUppercase || "- .'".contains($0) } && !chapterStart.matches(t) && !named.matches(t)
    }

    static func bodySize(_ l: [TextLine]) -> CGFloat {
        let m = Dictionary(grouping: l) { ($0.size * 2).rounded(.down) / 2 }.mapValues { $0.reduce(0) { $0 + $1.text.count } }
        return max(4, m.max { $0.value < $1.value }?.key ?? 11)
    }

    private static func runningHeaders(_ pages: [[TextLine]]) -> Set<String> {
        guard pages.count >= 4 else { return [] }
        var seen: [String: Int] = [:]
        for p in pages {
            let s = p.sorted { $0.rect.minY < $1.rect.minY }
            for n in Set((s.prefix(2) + s.suffix(2)).map { norm($0.text) }) where !n.isEmpty { seen[n, default: 0] += 1 }
        }
        return Set(seen.filter { $0.value >= 3 && Double($0.value) >= Double(pages.count) * 0.3 }.keys)
    }

    private static func norm(_ s: String) -> String {
        s.lowercased().replacing(regex: "[0-9ivxlc]+$|^[0-9]+", with: "").replacing(regex: "[^\\p{L}]+", with: " ").trimmingCharacters(in: .whitespaces)
    }

    static func language(_ text: String) -> String {
        let sets: [(String, Set<String>)] = [
            ("en", ["the", "and", "of", "to", "a", "is", "i", "that", "it", "was", "you", "he", "she", "with", "for", "but", "what", "this"]),
            ("nl", ["de", "het", "een", "en", "van", "ik", "niet", "dat", "is", "op", "je", "zijn", "met", "voor", "maar", "wat", "naar", "ook"]),
            ("de", ["der", "die", "das", "und", "ist", "nicht", "ich", "ein", "eine", "zu", "mit", "auf", "sie", "es"]),
            ("fr", ["le", "la", "les", "et", "est", "un", "une", "je", "pas", "que", "des", "du", "dans", "il", "elle"]),
            ("es", ["el", "la", "los", "las", "y", "es", "un", "una", "que", "no", "de", "en", "por", "con"]),
        ]
        let w = text.lowercased().components(separatedBy: CharacterSet.letters.inverted).filter { !$0.isEmpty }.prefix(4000)
        let score = sets.map { s in (s.0, w.filter(s.1.contains).count) }
        guard let best = score.max(by: { $0.1 < $1.1 }), best.1 > 3 else { return "en" }
        return best.0
    }

    static func sentences(_ t: String) -> [String] {
        var out: [String] = []
        t.enumerateSubstrings(in: t.startIndex..., options: .bySentences) { s, _, _, _ in
            if let s = s?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty { out.append(s) }
        }
        return out
    }
}

extension String {
    var capitalizedFirst: String { prefix(1).uppercased() + dropFirst() }
}

/// A PDF's text and structure, read off the main thread.
struct DocText {
    var lines: [[TextLine]] = []
    var result = DocStructure.Result()
    var language = "en"
    var isEmpty: Bool { lines.allSatisfy(\.isEmpty) }

    static func load(_ url: URL, password: String? = nil) -> DocText {
        guard let doc = PDFDocument(url: url) else { return DocText() }
        if let password { doc.unlock(withPassword: password) }
        let l = (0..<doc.pageCount).map { i in autoreleasepool { doc.page(at: i)?.textLines() ?? [] } }
        return DocText(lines: l, result: DocStructure.analyze(l), language: DocStructure.language(l.joined().prefix(400).map(\.text).joined(separator: " ")))
    }
}
