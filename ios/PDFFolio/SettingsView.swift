import SwiftUI
import PDFKit

struct SettingsView: View {
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss
    @State private var picking = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    LabeledContent("PDF folder", value: store.rootLabel)
                    Button("Choose Folder…") { picking = true }
                    if !store.usesOwnFolder { Button("Use PDF Folio's own folder") { store.useOwnFolder() } }
                } header: { Text("Library") } footer: {
                    Text("The library shows every PDF and folder inside this folder. Pick a folder in iCloud Drive to see the same PDFs on all your Apple devices.")
                }
                Section("Reading") {
                    Picker("Pages", selection: $store.viewMode) { ForEach(ViewMode.allCases) { Text($0.label).tag($0) } }
                    Picker("Theme", selection: $store.theme) { ForEach(ReadingTheme.allCases) { Text($0.label).tag($0) } }
                    Picker("Sort PDFs by", selection: $store.sort) { ForEach(SortMode.allCases) { Text($0.label).tag($0) } }
                }
                Section {
                    Picker("Model", selection: $store.aiModel) {
                        Text("Best").tag(Gemini.smart)
                        Text("Fastest").tag(Gemini.fast)
                    }
                    if Store.builtInKey.isEmpty { SecureField("Google AI API key", text: $store.userKey).textInputAutocapitalization(.never).autocorrectionDisabled() }
                } header: { Text("AI") } footer: {
                    Text(Store.builtInKey.isEmpty ? "Paste your key from Google AI Studio to use Generate with AI." : "AI is ready to use. No setup needed.")
                }
                Section { LabeledContent("Version", value: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "") }
            }
            .navigationTitle("Settings").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .fileImporter(isPresented: $picking, allowedContentTypes: [.folder]) { r in if case let .success(u) = r { store.setRoot(u) } }
        }
    }
}

/// Every page's text, read once per PDF and kept on disk so later searches are quick.
actor SearchIndex {
    static let shared = SearchIndex()
    struct Hit: Identifiable { let id = UUID(); let url: URL; let page: Int; let snippet: String }
    private struct Entry: Codable { var date: Date; var pages: [String] }
    private var mem: [String: Entry] = [:]
    private let dir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("search")

    private func pages(_ u: URL) -> [String] {
        let date = FileOps.modified(u), k = FileOps.path(u)
        if let e = mem[k], e.date == date { return e.pages }
        let file = dir.appendingPathComponent(AiStore.hash(k) + ".json")
        if let d = try? Data(contentsOf: file), let e = try? JSONDecoder().decode(Entry.self, from: d), e.date == date { mem[k] = e; return e.pages }
        guard let doc = PDFDocument(url: u) else { return [] }
        let p = (0..<doc.pageCount).map { i in autoreleasepool { (doc.page(at: i)?.string ?? "").replacing(regex: "\\s+", with: " ") } }
        let e = Entry(date: date, pages: p)
        mem[k] = e
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? JSONEncoder().encode(e).write(to: file)
        return p
    }

    func search(_ q: String, in u: URL, limit: Int = 20) -> [Hit] {
        var out: [Hit] = []
        for (i, t) in pages(u).enumerated() {
            guard let r = t.range(of: q, options: [.caseInsensitive, .diacriticInsensitive]) else { continue }
            let a = t.index(r.lowerBound, offsetBy: -40, limitedBy: t.startIndex) ?? t.startIndex
            let b = t.index(r.upperBound, offsetBy: 80, limitedBy: t.endIndex) ?? t.endIndex
            out.append(Hit(url: u, page: i, snippet: (a > t.startIndex ? "…" : "") + t[a..<b]))
            if out.count == limit { break }
        }
        return out
    }
}

struct SearchView: View {
    let open: (URL, Int) -> Void
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var hits: [(url: URL, hits: [SearchIndex.Hit])] = []
    @State private var searching = false
    @State private var shown = true

    var body: some View {
        NavigationStack {
            List {
                ForEach(hits, id: \.url) { g in
                    Section(g.url.deletingPathExtension().lastPathComponent) {
                        ForEach(g.hits) { h in
                            Button {
                                dismiss()
                                DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { open(h.url, h.page) }
                            } label: {
                                HStack(alignment: .firstTextBaseline) {
                                    Text(h.snippet).lineLimit(3).foregroundStyle(.primary)
                                    Spacer()
                                    Text("p. \(h.page + 1)").font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
            .overlay {
                if hits.isEmpty {
                    if searching { ProgressView("Searching…") }
                    else if query.count > 1 { ContentUnavailableView.search(text: query) }
                    else { ContentUnavailableView("Find in All PDFs", systemImage: "text.magnifyingglass", description: Text("Search for a word in your whole library.")) }
                }
            }
            .navigationTitle("Search").navigationBarTitleDisplayMode(.inline)
            .searchable(text: $query, isPresented: $shown, placement: .navigationBarDrawer(displayMode: .always))
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .onChange(of: shown) { _, on in if !on, query.isEmpty { dismiss() } }
            .task(id: query) {
                hits = []
                let q = query.trimmingCharacters(in: .whitespaces)
                guard q.count > 1 else { searching = false; return }
                searching = true
                try? await Task.sleep(for: .milliseconds(350))
                let root = store.root
                for f in ([root] + FileOps.folders(root)).flatMap({ FileOps.pdfs($0) }) {
                    if Task.isCancelled { return }
                    let h = await SearchIndex.shared.search(q, in: f)
                    if Task.isCancelled { return }
                    if !h.isEmpty { hits.append((f, h)) }
                }
                searching = false
            }
        }
    }
}
