import SwiftUI
import PDFKit

/// Holds the PDFKit view, so SwiftUI buttons can steer it.
@MainActor
final class ReaderController: ObservableObject {
    @Published var doc: PDFDocument?
    @Published var page = 0
    @Published var failed = false
    @Published var locked = false
    @Published var hits: [PDFSelection] = []
    @Published var hit = 0
    @Published var text: DocText?
    weak var view: PDFView?
    var onTap: () -> Void = {}
    private(set) var password: String?
    private var finds: [NSObjectProtocol] = []

    var total: Int { doc?.pageCount ?? 0 }

    func load(_ url: URL, start: Int) async {
        guard doc == nil else { return }
        guard let d = await Task.detached(operation: { PDFDocument(url: url) }).value else { failed = true; return }
        page = min(max(0, start), max(0, d.pageCount - 1))
        locked = d.isLocked
        doc = d
    }

    func unlock(_ pw: String) -> Bool {
        guard let doc, doc.unlock(withPassword: pw) else { return false }
        password = pw; locked = false
        return true
    }

    func loadText(_ url: URL) async -> DocText {
        if let text { return text }
        let pw = password
        let t = await Task.detached { DocText.load(url, password: pw) }.value
        text = t
        return t
    }

    func go(_ p: Int) {
        let p = min(max(0, p), max(0, total - 1))
        page = p
        guard let view, let pg = doc?.page(at: p), view.currentPage != pg else { return }
        view.go(to: pg)
    }

    func step(_ d: Int) {
        guard let view else { return }
        if d > 0 { if view.canGoToNextPage { view.goToNextPage(nil) } } else if view.canGoToPreviousPage { view.goToPreviousPage(nil) }
    }

    // MARK: search

    func search(_ q: String) {
        doc?.cancelFindString()
        finds.forEach(NotificationCenter.default.removeObserver); finds = []
        hits = []; hit = 0; view?.highlightedSelections = nil
        guard let doc, q.count > 1 else { return }
        finds.append(NotificationCenter.default.addObserver(forName: .PDFDocumentDidFindMatch, object: doc, queue: .main) { [weak self] n in
            guard let s = n.userInfo?["PDFDocumentFoundSelection"] as? PDFSelection else { return }
            MainActor.assumeIsolated {
                guard let self, self.hits.count < 1000 else { return }
                s.color = UIColor.systemYellow.withAlphaComponent(0.5)
                self.hits.append(s)
                if self.hits.count == 1 { self.showHit(0) }
            }
        })
        finds.append(NotificationCenter.default.addObserver(forName: .PDFDocumentDidEndFind, object: doc, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.view?.highlightedSelections = self?.hits }
        })
        doc.beginFindString(q, withOptions: [.caseInsensitive, .diacriticInsensitive])
    }

    func showHit(_ i: Int) {
        guard !hits.isEmpty else { return }
        hit = (i + hits.count) % hits.count
        for (n, s) in hits.enumerated() { s.color = n == hit ? UIColor.systemOrange.withAlphaComponent(0.7) : UIColor.systemYellow.withAlphaComponent(0.5) }
        view?.highlightedSelections = hits
        view?.go(to: hits[hit])
    }

    // MARK: read aloud

    /// Marks the sentence being read.
    func mark(_ sentence: String?, page p: Int) {
        guard let sentence, let pg = doc?.page(at: p), let s = pg.string else { view?.highlightedSelections = nil; return }
        if page != p { go(p) }
        let words = sentence.split(whereSeparator: \.isWhitespace).map { NSRegularExpression.escapedPattern(for: String($0)) }
        guard let re = try? NSRegularExpression(pattern: words.joined(separator: "[\\s\\-\u{AD}]+")), let m = re.first(s), let sel = pg.selection(for: m.range) else {
            view?.highlightedSelections = nil; return
        }
        sel.color = UIColor.systemYellow.withAlphaComponent(0.5)
        view?.highlightedSelections = [sel]
    }
}

struct PDFPages: UIViewRepresentable {
    @ObservedObject var c: ReaderController
    let mode: ViewMode // .single, .double or .scroll

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        let c: ReaderController
        var ready = false
        init(_ c: ReaderController) { self.c = c }

        @MainActor @objc func changed(_ n: Notification) {
            guard ready, let v = n.object as? PDFView, let p = v.currentPage, let i = v.document?.index(for: p), i != NSNotFound, i != c.page else { return }
            c.page = i
        }
        @MainActor @objc func tap() { c.onTap() }
        @MainActor @objc func swipe(_ g: UISwipeGestureRecognizer) {
            guard let v = c.view, v.scaleFactor <= v.scaleFactorForSizeToFit * 1.05 else { return }
            c.step(g.direction == .left ? 1 : -1)
        }
        func gestureRecognizer(_ g: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith o: UIGestureRecognizer) -> Bool { true }
        func gestureRecognizer(_ g: UIGestureRecognizer, shouldRequireFailureOf o: UIGestureRecognizer) -> Bool {
            g is UITapGestureRecognizer && (o as? UITapGestureRecognizer)?.numberOfTapsRequired == 2
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(c) }

    func makeUIView(context: Context) -> PDFView {
        let v = PDFView()
        v.backgroundColor = .clear
        v.document = c.doc
        v.pageShadowsEnabled = mode != .scroll
        switch mode {
        case .scroll: v.displayMode = .singlePageContinuous; v.displayDirection = .vertical
        case .double: v.displayMode = .twoUp
        default:
            v.displayMode = .singlePage; v.displayDirection = .horizontal
            v.usePageViewController(true, withViewOptions: [UIPageViewController.OptionsKey.interPageSpacing: 16])
        }
        v.autoScales = true
        let co = context.coordinator
        let tap = UITapGestureRecognizer(target: co, action: #selector(Coordinator.tap))
        tap.delegate = co
        v.addGestureRecognizer(tap)
        if mode == .double {
            for d in [UISwipeGestureRecognizer.Direction.left, .right] {
                let s = UISwipeGestureRecognizer(target: co, action: #selector(Coordinator.swipe)); s.direction = d; s.delegate = co
                v.addGestureRecognizer(s)
            }
        }
        NotificationCenter.default.addObserver(co, selector: #selector(Coordinator.changed), name: .PDFViewPageChanged, object: v)
        c.view = v
        let start = c.page
        DispatchQueue.main.async {
            if let p = c.doc?.page(at: start) { v.go(to: p) }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                co.ready = true
                if let p = c.doc?.page(at: start), v.currentPage != p, mode != .double { v.go(to: p) }
            }
        }
        return v
    }

    func updateUIView(_ v: PDFView, context: Context) {}
}

struct ReaderView: View {
    let url: URL
    var startPage: Int?
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss
    @StateObject private var c = ReaderController()
    @StateObject private var speaker = Speaker()
    @State private var bars = true
    @State private var sheet: Sheet?
    @State private var editing: EditTarget?
    @State private var searching = false
    @State private var query = ""
    @State private var askPage = false
    @State private var pageText = ""
    @State private var password = ""
    @State private var askPassword = false
    @State private var ocr: Double?
    @State private var reload = 0

    enum Sheet: String, Identifiable { case contents, voice, share, audiobook; var id: String { rawValue } }

    var body: some View {
        GeometryReader { g in
            let mode: ViewMode = store.viewMode == .auto ? (g.size.width > g.size.height ? .double : .single) : store.viewMode
            ZStack {
                background.ignoresSafeArea()
                if c.failed { ContentUnavailableView("Can't Open This PDF", systemImage: "exclamationmark.triangle", description: Text("The file may be damaged.")) }
                else if c.locked {
                    ContentUnavailableView { Label("Protected PDF", systemImage: "lock") } actions: { Button("Enter Password") { askPassword = true } }
                } else if c.doc != nil {
                    themed(PDFPages(c: c, mode: mode).id("\(mode.rawValue)\(reload)"))
                } else { ProgressView() }
            }
        }
        .navigationTitle(url.deletingPathExtension().lastPathComponent)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(bars ? .visible : .hidden, for: .navigationBar)
        .statusBarHidden(!bars)
        .toolbar { toolbar }
        .safeAreaInset(edge: .bottom) { bottom }
        .task(id: reload) {
            c.onTap = { withAnimation(.easeInOut(duration: 0.2)) { bars.toggle() } }
            await c.load(url, start: startPage ?? store.progress(url)?.page ?? 0)
            if c.locked { askPassword = true }
            store.setProgress(url, page: c.page, total: c.total)
        }
        .onChange(of: c.page) { _, p in store.setProgress(url, page: p, total: c.total) }
        .onChange(of: speaker.current) { _, s in c.mark(s?.text, page: s?.page ?? c.page) }
        .onDisappear { if editing == nil, sheet == nil { speaker.stop() } }
        .sheet(item: $sheet) { s in
            switch s {
            case .contents: ContentsSheet(c: c, url: url)
            case .voice: VoiceSheet(lang: c.text?.language ?? "en", speaker: speaker).presentationDetents([.medium, .large])
            case .share: ShareSheet(items: [url]).presentationDetents([.medium, .large])
            case .audiobook: AudiobookSheet(url: url)
            }
        }
        .fullScreenCover(item: $editing) { t in
            EditorView(target: t, startPage: c.page) { saved in
                guard store.same(saved, url) else { return }
                c.doc = nil; c.text = nil; reload += 1
            }
        }
        .alert("Go to Page", isPresented: $askPage) {
            TextField("1–\(c.total)", text: $pageText).keyboardType(.numberPad)
            Button("Cancel", role: .cancel) {}
            Button("Go") { if let n = Int(pageText) { c.go(n - 1) } }
        }
        .alert("Password", isPresented: $askPassword) {
            SecureField("Password", text: $password)
            Button("Cancel", role: .cancel) { dismiss() }
            Button("Open") { if !c.unlock(password) { store.message = "That password is not right." }; password = "" }
        } message: { Text("This PDF is protected.") }
        .overlay { if let ocr { ProgressView("Recognizing text… \(Int(ocr * 100))%").padding(24).background(.regularMaterial, in: .rect(cornerRadius: 16)) } }
    }

    private var background: Color {
        switch store.theme {
        case .normal: Color(.systemGroupedBackground)
        case .sepia: Color(red: 0.93, green: 0.88, blue: 0.78)
        case .night: .black
        }
    }

    @ViewBuilder private func themed(_ v: some View) -> some View {
        switch store.theme {
        case .normal: v
        case .sepia: v.colorMultiply(Color(red: 0.98, green: 0.93, blue: 0.82))
        case .night: v.colorInvert().hueRotation(.degrees(180))
        }
    }

    @ToolbarContentBuilder private var toolbar: some ToolbarContent {
        ToolbarItemGroup(placement: .topBarTrailing) {
            Button { startReading() } label: { Label("Read Aloud", systemImage: "speaker.wave.2") }.disabled(c.doc == nil || c.locked)
            Button { speaker.pause(); editing = store.editTarget(url) } label: { Label("Edit", systemImage: "square.and.pencil") }.disabled(c.doc == nil || c.locked || c.password != nil)
            Menu {
                Section {
                    Button { searching = true } label: { Label("Find in This PDF", systemImage: "magnifyingglass") }
                    Button { store.toggleBookmark(url, c.page) } label: {
                        store.bookmarks(url).contains(c.page) ? Label("Remove Bookmark", systemImage: "bookmark.slash") : Label("Bookmark This Page", systemImage: "bookmark")
                    }
                    Button { sheet = .contents } label: { Label("Contents & Pages", systemImage: "list.bullet") }
                    Button { pageText = ""; askPage = true } label: { Label("Go to Page…", systemImage: "arrow.right.doc.on.clipboard") }
                }
                Section {
                    Picker(selection: $store.viewMode) { ForEach(ViewMode.allCases) { Label($0.label, systemImage: $0.icon).tag($0) } } label: { Label("Pages", systemImage: "rectangle.split.2x1") }.pickerStyle(.menu)
                    Picker(selection: $store.theme) { ForEach(ReadingTheme.allCases) { Text($0.label).tag($0) } } label: { Label("Theme", systemImage: "circle.lefthalf.filled") }.pickerStyle(.menu)
                }
                Section {
                    Button { sheet = .voice } label: { Label("Voice & Speed", systemImage: "waveform") }
                    Button { sheet = .audiobook } label: { Label("Make Audiobook", systemImage: "headphones") }
                    Button { recognize() } label: { Label("Recognize Text", systemImage: "text.viewfinder") }
                }
                Button { sheet = .share } label: { Label("Share", systemImage: "square.and.arrow.up") }
            } label: { Label("More", systemImage: "ellipsis.circle") }
        }
    }

    @ViewBuilder private var bottom: some View {
        if speaker.active { speechBar }
        else if searching { searchBar }
        else if bars, c.total > 1 {
            HStack(spacing: 12) {
                Slider(value: Binding(get: { Double(c.page) }, set: { c.go(Int($0.rounded())) }), in: 0...Double(c.total - 1))
                Text("\(c.page + 1) of \(c.total)").font(.footnote.monospacedDigit()).foregroundStyle(.secondary)
            }
            .padding(.horizontal, 20).padding(.vertical, 10).background(.bar)
        }
    }

    private var searchBar: some View {
        HStack(spacing: 14) {
            HStack {
                Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                TextField("Find", text: $query).autocorrectionDisabled().submitLabel(.search).onSubmit { c.showHit(c.hit + 1) }
                if query.count > 1 { Text(c.hits.isEmpty ? "0" : "\(c.hit + 1)/\(c.hits.count)").font(.caption.monospacedDigit()).foregroundStyle(.secondary) }
            }
            .padding(.horizontal, 10).frame(height: 38).background(Color(.tertiarySystemFill), in: .rect(cornerRadius: 10))
            Button { c.showHit(c.hit - 1) } label: { Image(systemName: "chevron.up") }.disabled(c.hits.isEmpty).accessibilityLabel("Previous")
            Button { c.showHit(c.hit + 1) } label: { Image(systemName: "chevron.down") }.disabled(c.hits.isEmpty).accessibilityLabel("Next")
            Button("Done") { searching = false; query = ""; c.search("") }
        }
        .padding(.horizontal, 16).padding(.vertical, 10).background(.bar)
        .task(id: query) { try? await Task.sleep(for: .milliseconds(300)); if !Task.isCancelled { c.search(query) } }
    }

    private var speechBar: some View {
        HStack(spacing: 28) {
            Button { sheet = .voice } label: { Image(systemName: "waveform") }.accessibilityLabel("Voice & Speed")
            Button { speaker.skip(-1) } label: { Image(systemName: "backward.fill") }.accessibilityLabel("Previous sentence")
            Button { speaker.toggle() } label: { Image(systemName: speaker.playing ? "pause.fill" : "play.fill").font(.title) }.accessibilityLabel(speaker.playing ? "Pause" : "Play")
            Button { speaker.skip(1) } label: { Image(systemName: "forward.fill") }.accessibilityLabel("Next sentence")
            Button { speaker.stop(); c.mark(nil, page: c.page) } label: { Image(systemName: "xmark") }.accessibilityLabel("Stop")
        }
        .font(.title3).frame(maxWidth: .infinity).frame(height: 60).background(.bar)
    }

    private func startReading() {
        if speaker.active { speaker.toggle(); return }
        Task {
            let t = await c.loadText(url)
            if t.isEmpty { store.message = "This PDF has no text to read. If it is a scan, choose Recognize Text first."; return }
            speaker.title = url.deletingPathExtension().lastPathComponent
            speaker.start(t.result.pages, from: c.page, lang: t.language, voice: store.voice(for: t.language), rate: store.rate)
        }
    }

    private func recognize() {
        let out = FileOps.unique(in: store.inLibrary(url) ? url.deletingLastPathComponent() : store.root, base: url.deletingPathExtension().lastPathComponent + " (text)")
        ocr = 0
        Task {
            do {
                try await Task.detached { try PdfMaker.ocr(url, to: out) { p in Task { @MainActor in if ocr != nil { ocr = p } } } }.value
                store.message = "Saved as “\(out.deletingPathExtension().lastPathComponent)”. You can search it, edit it and have it read aloud."
                store.refresh()
            } catch { store.message = error.localizedDescription }
            ocr = nil
        }
    }
}

struct ContentsSheet: View {
    @ObservedObject var c: ReaderController
    let url: URL
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss
    @State private var tab = 0
    @State private var chapters: [Chapter]?

    var body: some View {
        NavigationStack {
            Group {
                switch tab {
                case 0: contents
                case 1: marks
                default: pages
                }
            }
            .toolbar {
                ToolbarItem(placement: .principal) {
                    Picker("", selection: $tab) { Text("Contents").tag(0); Text("Bookmarks").tag(1); Text("Pages").tag(2) }.pickerStyle(.segmented)
                }
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
            .navigationBarTitleDisplayMode(.inline)
        }
        .task {
            if let d = c.doc, let o = outline(d), !o.isEmpty { chapters = o } else { chapters = await c.loadText(url).result.chapters }
        }
    }

    private func outline(_ d: PDFDocument) -> [Chapter]? {
        guard let r = d.outlineRoot else { return nil }
        var out: [Chapter] = []
        func walk(_ o: PDFOutline, _ level: Int) {
            for i in 0..<o.numberOfChildren {
                guard let ch = o.child(at: i) else { continue }
                if let p = ch.destination?.page ?? (ch.action as? PDFActionGoTo)?.destination.page { out.append(Chapter(title: ch.label ?? "", page: d.index(for: p), level: level)) }
                if level < 4 { walk(ch, level + 1) }
            }
        }
        walk(r, 0)
        return out
    }

    @ViewBuilder private var contents: some View {
        if let chapters {
            if chapters.isEmpty { ContentUnavailableView("No Chapters Found", systemImage: "list.bullet") }
            List(Array(chapters.enumerated()), id: \.offset) { _, ch in row(ch.title, ch.page).padding(.leading, CGFloat(ch.level) * 16) }
        } else { ProgressView("Finding chapters…").frame(maxWidth: .infinity, maxHeight: .infinity) }
    }

    @ViewBuilder private var marks: some View {
        let m = store.bookmarks(url)
        if m.isEmpty { ContentUnavailableView("No Bookmarks", systemImage: "bookmark", description: Text("Choose Bookmark This Page in the ••• menu.")) }
        else {
            List {
                ForEach(m, id: \.self) { row("Page \($0 + 1)", $0) }
                    .onDelete { $0.map { m[$0] }.forEach { store.toggleBookmark(url, $0) } }
            }
        }
    }

    private func row(_ t: String, _ p: Int) -> some View {
        Button { c.go(p); dismiss() } label: {
            HStack { Text(t).foregroundStyle(Color.primary).lineLimit(2); Spacer(); Text("\(p + 1)").foregroundStyle(Color.secondary) }
        }
    }

    private var pages: some View {
        ScrollView {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 90), spacing: 14)], spacing: 16) {
                ForEach(0..<c.total, id: \.self) { i in
                    Button { c.go(i); dismiss() } label: {
                        VStack(spacing: 4) {
                            PageThumb(doc: c.doc, index: i).frame(height: 126)
                                .overlay(Rectangle().stroke(i == c.page ? AnyShapeStyle(.tint) : AnyShapeStyle(.quaternary), lineWidth: i == c.page ? 2 : 0.5))
                            Text("\(i + 1)").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .padding()
        }
    }
}

struct PageThumb: View {
    let doc: PDFDocument?
    let index: Int
    @State private var img: UIImage?
    var body: some View {
        Color.white.aspectRatio(0.72, contentMode: .fit)
            .overlay { if let img { Image(uiImage: img).resizable().scaledToFit() } }
            .task { img = doc?.page(at: index)?.thumbnail(of: CGSize(width: 240, height: 340), for: .cropBox) }
    }
}
