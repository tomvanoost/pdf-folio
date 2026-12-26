import SwiftUI
import PDFKit

enum ViewMode: String, CaseIterable, Identifiable {
    case single, double, auto, scroll
    var id: String { rawValue }
    var label: String {
        switch self {
        case .single: "Single page (swipe)"
        case .double: "Two pages side by side"
        case .auto: "Auto: two pages in landscape"
        case .scroll: "Continuous scroll"
        }
    }
    var icon: String {
        switch self {
        case .single: "rectangle.portrait"
        case .double: "rectangle.split.2x1"
        case .auto: "rotate.right"
        case .scroll: "scroll"
        }
    }
}

enum SortMode: String, CaseIterable, Identifiable {
    case name, date, partFirst, partLatest
    var id: String { rawValue }
    var label: String {
        switch self {
        case .name: "Name"
        case .date: "Last modified"
        case .partFirst: "Book part: first to latest"
        case .partLatest: "Book part: latest first"
        }
    }
}

enum ReadingTheme: String, CaseIterable, Identifiable {
    case normal, sepia, night
    var id: String { rawValue }
    var label: String { rawValue.capitalized }
}

enum PageSize: String, CaseIterable, Identifiable {
    case a4 = "A4", a4Landscape = "A4_LANDSCAPE", letter = "LETTER", a5 = "A5"
    var id: String { rawValue }
    var label: String {
        switch self {
        case .a4: "A4 portrait"
        case .a4Landscape: "A4 landscape"
        case .letter: "US Letter"
        case .a5: "A5"
        }
    }
    var size: CGSize {
        switch self {
        case .a4: CGSize(width: 595.28, height: 841.89)
        case .a4Landscape: CGSize(width: 841.89, height: 595.28)
        case .letter: CGSize(width: 612, height: 792)
        case .a5: CGSize(width: 419.53, height: 595.28)
        }
    }
}

struct AppError: LocalizedError {
    let errorDescription: String?
    init(_ m: String) { errorDescription = m }
}

struct Progress: Codable, Equatable { var page: Int; var total: Int }

/// Settings, reading progress and the PDF folder.
@MainActor
final class Store: ObservableObject {
    private let d = UserDefaults.standard

    @Published private(set) var root: URL
    @Published private(set) var version = 0
    @Published var message: String?

    @Published var viewMode: ViewMode { didSet { d.set(viewMode.rawValue, forKey: "viewMode") } }
    @Published var sort: SortMode { didSet { d.set(sort.rawValue, forKey: "sort"); refresh() } }
    @Published var theme: ReadingTheme { didSet { d.set(theme.rawValue, forKey: "theme") } }
    @Published var aiModel: String { didSet { d.set(aiModel, forKey: "aiModel") } }
    @Published var userKey: String { didSet { d.set(userKey, forKey: "aiKey") } }
    @Published var rate: Double { didSet { d.set(rate, forKey: "ttsRate") } }

    @Published private var progress: [String: Progress] { didSet { save(progress, "progress") } }
    @Published private var recentAt: [String: Date] { didSet { save(recentAt, "recent") } }
    @Published private var marks: [String: [Int]] { didSet { save(marks, "bookmarks") } }

    nonisolated static var documents: URL { FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0] }
    nonisolated static var support: URL {
        let u = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        try? FileManager.default.createDirectory(at: u, withIntermediateDirectories: true)
        return u
    }
    nonisolated static var temp: URL { FileManager.default.temporaryDirectory }

    init() {
        let d = UserDefaults.standard
        func load<T: Decodable>(_ k: String, _ def: T) -> T {
            d.data(forKey: k).flatMap { try? JSONDecoder().decode(T.self, from: $0) } ?? def
        }
        viewMode = ViewMode(rawValue: d.string(forKey: "viewMode") ?? "") ?? .auto
        sort = SortMode(rawValue: d.string(forKey: "sort") ?? "") ?? .name
        theme = ReadingTheme(rawValue: d.string(forKey: "theme") ?? "") ?? .normal
        aiModel = d.string(forKey: "aiModel") ?? Gemini.smart
        userKey = d.string(forKey: "aiKey") ?? ""
        rate = d.object(forKey: "ttsRate") as? Double ?? 0.9
        progress = load("progress", [:])
        recentAt = load("recent", [:])
        marks = load("bookmarks", [:])
        root = Store.documents
        if let data = d.data(forKey: "rootBookmark") {
            var stale = false
            if let u = try? URL(resolvingBookmarkData: data, bookmarkDataIsStale: &stale), u.startAccessingSecurityScopedResource() {
                root = u
                if stale, let fresh = try? u.bookmarkData() { d.set(fresh, forKey: "rootBookmark") }
            }
        }
    }

    private func save<T: Encodable>(_ v: T, _ key: String) { d.set(try? JSONEncoder().encode(v), forKey: key) }
    func refresh() { version += 1 }

    // MARK: folder

    var usesOwnFolder: Bool { same(root, Store.documents) }
    var rootLabel: String { usesOwnFolder ? "On My iPhone › PDF Folio" : root.lastPathComponent }

    func setRoot(_ url: URL) {
        guard url.startAccessingSecurityScopedResource() else { message = "PDF Folio can't open that folder."; return }
        do {
            d.set(try url.bookmarkData(), forKey: "rootBookmark")
            if !usesOwnFolder { root.stopAccessingSecurityScopedResource() }
            root = url
            refresh()
        } catch { url.stopAccessingSecurityScopedResource(); message = error.localizedDescription }
    }

    func useOwnFolder() {
        if !usesOwnFolder { root.stopAccessingSecurityScopedResource() }
        d.removeObject(forKey: "rootBookmark")
        root = Store.documents
        refresh()
    }

    func same(_ a: URL, _ b: URL) -> Bool { FileOps.path(a) == FileOps.path(b) }
    func inLibrary(_ u: URL) -> Bool { FileOps.path(u).hasPrefix(FileOps.path(root) + "/") }

    /// Paths are stored relative to the folder, because iOS moves an app's files when it is updated.
    func key(_ u: URL) -> String {
        let p = FileOps.path(u), r = FileOps.path(root) + "/"
        return p.hasPrefix(r) ? String(p.dropFirst(r.count)) : p
    }

    /// A PDF opened from another app: read in place when it is in the library, otherwise a temporary copy.
    func receive(_ url: URL) -> URL? {
        if inLibrary(url) { return url }
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        do {
            let dir = Store.temp.appendingPathComponent("opened/" + UUID().uuidString)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let out = dir.appendingPathComponent(url.lastPathComponent)
            try FileManager.default.copyItem(at: url, to: out)
            return out
        } catch { message = error.localizedDescription; return nil }
    }

    func editTarget(_ url: URL) -> EditTarget {
        EditTarget(source: url, target: inLibrary(url) ? url : FileOps.unique(in: root, base: url.deletingPathExtension().lastPathComponent))
    }

    /// Runs a file change, shows what went wrong if it fails, and refreshes the library.
    func attempt(_ block: () throws -> Void) {
        do { try block() } catch { message = error.localizedDescription }
        refresh()
    }

    // MARK: progress and bookmarks

    func progress(_ u: URL) -> Progress? { progress[key(u)] }
    func setProgress(_ u: URL, page: Int, total: Int) {
        guard inLibrary(u), total > 0 else { return }
        let k = key(u), p = Progress(page: page, total: total)
        if progress[k] != p { progress[k] = p }
        recentAt[k] = Date()
    }
    /// The PDFs you are reading, the one you read last first.
    func recent(limit: Int = 10) -> [URL] {
        recentAt.sorted { $0.value > $1.value }.lazy
            .filter { [progress] e in progress[e.key].map { $0.page + 1 < $0.total } ?? true }
            .map { [root] in root.appendingPathComponent($0.key) }
            .filter { FileManager.default.fileExists(atPath: $0.path) }
            .prefix(limit).map { $0 }
    }
    func bookmarks(_ u: URL) -> [Int] { marks[key(u)] ?? [] }
    func toggleBookmark(_ u: URL, _ page: Int) {
        var s = Set(bookmarks(u))
        if s.remove(page) == nil { s.insert(page) }
        marks[key(u)] = s.sorted()
    }

    /// Keeps progress when a PDF or a folder of PDFs moves; `to` nil forgets it.
    func moved(_ from: URL, to: URL?) {
        let old = key(from), new = to.map(key)
        func fix<V>(_ m: [String: V]) -> [String: V] {
            var out: [String: V] = [:]
            for (k, v) in m {
                if k == old || k.hasPrefix(old + "/") {
                    if let new { out[new + k.dropFirst(old.count)] = v }
                } else { out[k] = v }
            }
            return out
        }
        progress = fix(progress); recentAt = fix(recentAt); marks = fix(marks)
        if let new { AiStore.move(old, new) } else { AiStore.delete(old) }
    }

    func voice(for lang: String) -> String? { d.string(forKey: "voice." + lang) }
    func setVoice(_ id: String, for lang: String) { d.set(id, forKey: "voice." + lang); objectWillChange.send() }

    // MARK: AI key

    var aiKey: String { userKey.isEmpty ? Store.builtInKey : userKey }
    /// The key added to the app when the IPA is packaged (see tools/package-ipa.py); never in the repository.
    nonisolated static let builtInKey: String = {
        guard let u = Bundle.main.url(forResource: "folio", withExtension: "dat"), let d = try? Data(contentsOf: u) else { return "" }
        return String(decoding: d.enumerated().map { UInt8((Int($1) ^ (0x5A + $0 * 7)) & 0xFF) }, as: UTF8.self)
    }()
}

enum FileOps {
    static let fm = FileManager.default

    static func path(_ u: URL) -> String {
        let p = u.resolvingSymlinksInPath().standardizedFileURL.path
        return p.hasPrefix("/private/var") ? String(p.dropFirst("/private".count)) : p
    }

    static func isPdf(_ u: URL) -> Bool { u.pathExtension.lowercased() == "pdf" }
    static func modified(_ u: URL) -> Date { (try? fm.attributesOfItem(atPath: u.path)[.modificationDate] as? Date) ?? .distantPast }
    static func size(_ u: URL) -> Int64 { (try? fm.attributesOfItem(atPath: u.path)[.size] as? NSNumber)?.int64Value ?? 0 }

    private static func contents(_ dir: URL) -> [URL] {
        let names = (try? fm.contentsOfDirectory(atPath: dir.path)) ?? []
        return names.filter { !$0.hasPrefix(".") }.map { dir.appendingPathComponent($0) }
    }
    private static func isDir(_ u: URL) -> Bool { var d: ObjCBool = false; return fm.fileExists(atPath: u.path, isDirectory: &d) && d.boolValue }

    static func folders(_ dir: URL) -> [URL] {
        contents(dir).filter { isDir($0) }.sorted { $0.lastPathComponent.localizedStandardCompare($1.lastPathComponent) == .orderedAscending }
    }
    static func pdfs(_ dir: URL, sort: SortMode = .name) -> [URL] {
        let all = contents(dir).filter { isPdf($0) }.sorted { $0.lastPathComponent.localizedStandardCompare($1.lastPathComponent) == .orderedAscending }
        switch sort {
        case .name: return all
        case .date: return all.sorted { modified($0) > modified($1) }
        case .partFirst: return BookParts.sort(all, latestFirst: false)
        case .partLatest: return BookParts.sort(all, latestFirst: true)
        }
    }

    static func sanitize(_ s: String) -> String {
        s.components(separatedBy: CharacterSet(charactersIn: "\\/:*?\"<>|\n\r\t")).joined(separator: "_")
            .trimmingCharacters(in: CharacterSet(charactersIn: ". "))
    }

    static func unique(in dir: URL, base: String, ext: String = "pdf") -> URL {
        var b = sanitize(base); if b.isEmpty { b = "Untitled" }
        var u = dir.appendingPathComponent(b + "." + ext), i = 2
        while fm.fileExists(atPath: u.path) { u = dir.appendingPathComponent("\(b) (\(i)).\(ext)"); i += 1 }
        return u
    }

    static func createFolder(in root: URL, name: String) throws -> URL {
        let n = sanitize(name)
        if n.isEmpty { throw AppError("Please enter a folder name") }
        let u = root.appendingPathComponent(n)
        if fm.fileExists(atPath: u.path) { throw AppError("“\(n)” already exists") }
        try fm.createDirectory(at: u, withIntermediateDirectories: false)
        return u
    }

    static func rename(_ u: URL, to name: String) throws -> URL {
        var n = sanitize(name)
        if n.isEmpty { throw AppError("Please enter a name") }
        if isPdf(u), !n.lowercased().hasSuffix(".pdf") { n += ".pdf" }
        let dest = u.deletingLastPathComponent().appendingPathComponent(n)
        if dest.lastPathComponent == u.lastPathComponent { return u }
        if fm.fileExists(atPath: dest.path), n.lowercased() != u.lastPathComponent.lowercased() { throw AppError("“\(n)” already exists") }
        try fm.moveItem(at: u, to: dest)
        return dest
    }

    static func move(_ u: URL, into dir: URL) throws -> URL {
        if path(u.deletingLastPathComponent()) == path(dir) { return u }
        let dest = unique(in: dir, base: u.deletingPathExtension().lastPathComponent, ext: u.pathExtension)
        try fm.moveItem(at: u, to: dest)
        return dest
    }

    /// Writes next to the target first, so a failed save never damages the original.
    static func replace(_ target: URL, with tmp: URL) throws {
        if fm.fileExists(atPath: target.path) { _ = try fm.replaceItemAt(target, withItemAt: tmp) }
        else { try fm.moveItem(at: tmp, to: target) }
    }
}

/// First-page previews, cached in memory.
actor Thumbs {
    static let shared = Thumbs()
    private let cache = NSCache<NSString, UIImage>()

    func image(_ u: URL, width: CGFloat) -> UIImage? {
        let k = "\(u.path)|\(FileOps.modified(u).timeIntervalSince1970)|\(Int(width))" as NSString
        if let c = cache.object(forKey: k) { return c }
        guard let p = PDFDocument(url: u)?.page(at: 0) else { return nil }
        let img = p.thumbnail(of: CGSize(width: width, height: width * 1.6), for: .cropBox)
        cache.setObject(img, forKey: k)
        return img
    }
}

struct Thumb: View {
    let url: URL
    var width: CGFloat = 360
    @State private var img: UIImage?
    var body: some View {
        Color.white
            .overlay(alignment: .top) {
                if let img { Image(uiImage: img).resizable().scaledToFill() }
                else { Image(systemName: "doc.text").font(.title).foregroundStyle(Color.coral.opacity(0.6)).frame(maxHeight: .infinity) }
            }
            .clipped()
            .task(id: "\(url.path)\(FileOps.modified(url))") { img = await Thumbs.shared.image(url, width: width) }
    }
}
