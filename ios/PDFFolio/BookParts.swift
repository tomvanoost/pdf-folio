import Foundation
import PDFKit

private func rx(_ p: String) -> NSRegularExpression { try! NSRegularExpression(pattern: p, options: [.caseInsensitive]) }

extension NSRegularExpression {
    func first(_ s: String) -> NSTextCheckingResult? { firstMatch(in: s, range: NSRange(s.startIndex..., in: s)) }
    func matches(_ s: String) -> Bool { first(s) != nil }
}
extension String {
    func sub(_ r: NSRange) -> String { Range(r, in: self).map { String(self[$0]) } ?? "" }
    func replacing(regex: String, with t: String) -> String { replacingOccurrences(of: regex, with: t, options: [.regularExpression, .caseInsensitive]) }
}

/// Finds which part of a book series a PDF is: "Part 2", "Deel 3", "Book II", "… 2.pdf".
/// The file name first, then the PDF's title and first pages. No number means part 1.
enum BookParts {
    struct Info { let series: String; let part: Int; let found: Bool }

    private static let words: [String: Int] = [
        "one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7, "eight": 8, "nine": 9, "ten": 10, "eleven": 11, "twelve": 12,
        "first": 1, "second": 2, "third": 3, "fourth": 4, "fifth": 5, "sixth": 6,
        "een": 1, "twee": 2, "drie": 3, "vier": 4, "vijf": 5, "zes": 6, "zeven": 7, "acht": 8, "negen": 9, "tien": 10, "elf": 11, "twaalf": 12,
        "eerste": 1, "tweede": 2, "derde": 3, "vierde": 4, "vijfde": 5,
    ]
    private static let num = "(\\d{1,3}|[ivxlc]{1,7}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|een|twee|drie|vier|vijf|zes|zeven|acht|negen|tien|elf|twaalf)"
    private static let labelled = rx("(?:^|[\\s_\\-.(\\[#,])(?:part|pt|deel|dl|volume|vol|book|boek|tome|tomo|band|bd|episode|ep|nr|no|number|nummer|#)\\.?\\s*\(num)(?=$|[\\s_\\-.)\\]:,])")
    private static let ordinal = rx("(?:^|[\\s_\\-(])(first|second|third|fourth|fifth|eerste|tweede|derde|vierde|vijfde)\\s+(?:part|book|volume|deel|boek)\\b")
    private static let trailing = rx("[\\s_\\-(#]+(\\d{1,2}|[ivx]{1,4})\\)?$")
    private static let middle = rx("\\s(\\d{1,2})\\s*[-–—:]\\s")
    private static let leading = rx("^(\\d{1,2})\\s*[-._)]\\s+")
    private static let ownLine = rx("^(?:part|deel|book|boek|volume|tome|band)\\s+\(num)$")

    static func toNumber(_ s: String) -> Int? {
        let l = s.lowercased()
        if let n = Int(l) { return (1...999).contains(n) ? n : nil }
        if let n = words[l] { return n }
        return roman(l)
    }

    private static func roman(_ s: String) -> Int? {
        let v: [Character: Int] = ["i": 1, "v": 5, "x": 10, "l": 50, "c": 100]
        let n = s.compactMap { v[$0] }
        guard n.count == s.count, !n.isEmpty else { return nil }
        var t = 0
        for i in n.indices { t += i + 1 < n.count && n[i] < n[i + 1] ? -n[i] : n[i] }
        return (1...399).contains(t) ? t : nil
    }

    static func seriesKey(_ s: String) -> String {
        s.folding(options: .diacriticInsensitive, locale: nil).lowercased()
            .replacing(regex: "\\b(the|de|het|een|a|an)\\b", with: " ").replacing(regex: "[^a-z0-9]+", with: " ").trimmingCharacters(in: .whitespaces)
    }

    static func fromTitle(_ title: String) -> (series: String, part: Int?) {
        let t = title.replacingOccurrences(of: "_", with: " ").trimmingCharacters(in: .whitespaces)
        for (i, re) in [labelled, ordinal, trailing, middle, leading].enumerated() {
            guard let m = re.first(t), let n = toNumber(t.sub(m.range(at: 1))), let r = Range(m.range, in: t) else { continue }
            // The series is what comes before the number ("Wings of Fire 2 - The Lost Heir" is "wings of fire")
            let before = i == 4 ? "" : seriesKey(String(t[..<r.lowerBound]))
            return (before.isEmpty ? seriesKey(t.replacingCharacters(in: r, with: "")) : before, n)
        }
        return (seriesKey(t), nil)
    }

    static func fromText(_ lines: [String]) -> Int? {
        for l in lines {
            let t = l.trimmingCharacters(in: CharacterSet(charactersIn: " .:"))
            if t.count > 30 { continue }
            if let m = ownLine.first(t), let n = toNumber(t.sub(m.range(at: 1))) { return n }
            if let m = ordinal.first(t) { return words[t.sub(m.range(at: 1)).lowercased()] }
        }
        return nil
    }

    // What was found inside PDFs, remembered per file and date.
    private static let lock = NSLock()
    private static var cache: [String: Int] = (UserDefaults.standard.dictionary(forKey: "parts") as? [String: Int]) ?? [:]
    private static func cacheKey(_ u: URL) -> String { "\(u.lastPathComponent)|\(Int(FileOps.modified(u).timeIntervalSince1970))" }
    private static func cached(_ u: URL) -> Int? { lock.withLock { cache[cacheKey(u)] } }

    static func quick(_ u: URL) -> Info {
        let (s, n) = fromTitle(u.deletingPathExtension().lastPathComponent)
        if let n { return Info(series: s, part: n, found: true) }
        if let c = cached(u), c > 0 { return Info(series: s, part: c, found: true) }
        return Info(series: s, part: 1, found: false)
    }

    /// Looks inside the PDF (slow). Returns true when it found a part number.
    static func scan(_ u: URL) -> Bool {
        guard fromTitle(u.deletingPathExtension().lastPathComponent).part == nil, cached(u) == nil else { return false }
        var n: Int?
        if let doc = PDFDocument(url: u) {
            if let t = doc.documentAttributes?[PDFDocumentAttribute.titleAttribute] as? String, !t.isEmpty { n = fromTitle(t).part }
            if n == nil {
                let lines = (0..<min(3, doc.pageCount)).flatMap { (doc.page(at: $0)?.string ?? "").components(separatedBy: .newlines).prefix(40) }
                n = fromText(lines)
            }
        }
        lock.withLock { cache[cacheKey(u)] = n ?? 0; UserDefaults.standard.set(cache, forKey: "parts") }
        return n != nil
    }

    static func groups(_ files: [URL]) -> [URL: String] {
        let info = Dictionary(uniqueKeysWithValues: files.map { ($0, quick($0)) })
        let names = Set(info.values.filter { $0.found && !$0.series.isEmpty }.map(\.series))
        return info.mapValues { i in names.filter { i.series == $0 || i.series.hasPrefix($0 + " ") }.min { $0.count < $1.count } ?? i.series }
    }

    static func sort(_ files: [URL], latestFirst: Bool) -> [URL] {
        let g = groups(files), part = Dictionary(uniqueKeysWithValues: files.map { ($0, quick($0).part) })
        return files.sorted { a, b in
            if g[a]! != g[b]! { return g[a]! < g[b]! }
            if part[a]! != part[b]! { return latestFirst ? part[a]! > part[b]! : part[a]! < part[b]! }
            return a.lastPathComponent.lowercased() < b.lastPathComponent.lowercased()
        }
    }

    /// Part labels to show: PDFs with a number, and an unnumbered first part when its series has others.
    static func labels(_ files: [URL]) -> [URL: Int] {
        let g = groups(files)
        let series = Set(files.filter { quick($0).found }.compactMap { g[$0] })
        var out: [URL: Int] = [:]
        for f in files where g[f].map(series.contains) == true { out[f] = quick(f).part }
        return out
    }
}
