import SwiftUI
import PhotosUI
import UniformTypeIdentifiers

struct HomeView: View {
    @Binding var path: [Route]
    @EnvironmentObject var store: Store
    @ObservedObject private var maker = AudiobookMaker.shared

    @State private var tab = "" // "" is Unsorted, otherwise the folder's name
    @State private var pdfs: [URL] = []
    @State private var folders: [(url: URL, count: Int)] = []
    @State private var unsorted = 0
    @State private var parts: [URL: Int] = [:]
    @State private var books: [Audiobook] = []

    @State private var sheet: HomeSheet?
    @State private var editing: EditTarget?
    @State private var importing = false
    @State private var naming: Naming?
    @State private var name = ""
    @State private var deleting: URL?
    @State private var dropOn: String?

    enum HomeSheet: Identifiable {
        case new, settings, search, share(URL), audiobook(URL)
        var id: String {
            switch self {
            case .new: "new"
            case .settings: "settings"
            case .search: "search"
            case let .share(u): "share" + u.path
            case let .audiobook(u): "ab" + u.path
            }
        }
    }
    enum Naming { case folder, rename(URL) }

    private var dir: URL { tab.isEmpty ? store.root : store.root.appendingPathComponent(tab) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                let recent = store.recent()
                if !recent.isEmpty { continueReading(recent) }
                if !books.isEmpty { audiobooks }
                library
            }
            .padding(.vertical, 8)
        }
        .background(Color(.systemGroupedBackground))
        .navigationTitle("Library")
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                Button { sheet = .search } label: { Label("Find in all PDFs", systemImage: "magnifyingglass") }
                Menu {
                    Picker("Sort by", selection: $store.sort) { ForEach(SortMode.allCases) { Text($0.label).tag($0) } }
                } label: { Label("Sort", systemImage: "arrow.up.arrow.down") }
                Button { sheet = .settings } label: { Label("Settings", systemImage: "gearshape") }
            }
        }
        .task(id: "\(store.version)|\(tab)|\(store.root.path)|\(maker.version)") { await reload() }
        .refreshable { store.refresh() }
        .sheet(item: $sheet) { s in
            switch s {
            case .new: NewPdfSheet(dir: dir) { url, ai in
                store.refresh()
                if ai { editing = EditTarget(source: url, target: url, ai: true) } else { path.append(.reader(url, page: nil)) }
            }
            case .settings: SettingsView()
            case .search: SearchView { url, page in path.append(.reader(url, page: page)) }
            case let .share(u): ShareSheet(items: [u]).presentationDetents([.medium, .large])
            case let .audiobook(u): AudiobookSheet(url: u)
            }
        }
        .fullScreenCover(item: $editing, onDismiss: { store.refresh() }) { EditorView(target: $0) }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.pdf], allowsMultipleSelection: true) { r in
            guard case let .success(urls) = r else { return }
            store.attempt {
                for u in urls {
                    let scoped = u.startAccessingSecurityScopedResource()
                    defer { if scoped { u.stopAccessingSecurityScopedResource() } }
                    try FileManager.default.copyItem(at: u, to: FileOps.unique(in: dir, base: u.deletingPathExtension().lastPathComponent))
                }
            }
        }
        .alert(namingTitle, isPresented: Binding(get: { naming != nil }, set: { if !$0 { naming = nil } })) {
            TextField("Name", text: $name)
            Button("Cancel", role: .cancel) {}
            Button("Save") { finishNaming() }
        }
        .confirmationDialog(deleting.map { "Delete “\($0.deletingPathExtension().lastPathComponent)”?" } ?? "",
                            isPresented: Binding(get: { deleting != nil }, set: { if !$0 { deleting = nil } }), titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                guard let u = deleting else { return }
                store.attempt { try FileManager.default.removeItem(at: u); store.moved(u, to: nil) }
                if u.lastPathComponent == tab { tab = "" }
            }
        } message: { Text(deleting.map(FileOps.isPdf) == false ? "The folder and every PDF in it will be deleted." : "This can't be undone.") }
    }

    private var namingTitle: String { if case .rename? = naming { return "Rename" }; return "New Folder" }

    private func finishNaming() {
        let n = name
        switch naming {
        case .folder?: store.attempt { tab = try FileOps.createFolder(in: store.root, name: n).lastPathComponent }
        case let .rename(u)?:
            store.attempt {
                let to = try FileOps.rename(u, to: n)
                store.moved(u, to: to)
                if u.lastPathComponent == tab { tab = to.lastPathComponent }
            }
        case nil: break
        }
        naming = nil
    }

    private func reload() async {
        let root = store.root, dir = dir, sort = store.sort
        func list() async -> (pdfs: [URL], folders: [(url: URL, count: Int)], unsorted: Int, parts: [URL: Int], books: [Audiobook]) {
            await Task.detached {
                let p = FileOps.pdfs(dir, sort: sort)
                return (p, FileOps.folders(root).map { ($0, FileOps.pdfs($0).count) }, FileOps.pdfs(root).count, BookParts.labels(p), Audiobook.all())
            }.value
        }
        func show(_ r: (pdfs: [URL], folders: [(url: URL, count: Int)], unsorted: Int, parts: [URL: Int], books: [Audiobook])) {
            (pdfs, folders, unsorted, parts, books) = r
            if !tab.isEmpty, !r.folders.contains(where: { $0.url.lastPathComponent == tab }) { tab = "" }
        }
        let first = await list()
        if Task.isCancelled { return }
        show(first)
        // Look for "Part 2" inside PDFs without a number in their name
        let files = first.pdfs
        let found = await Task.detached { files.reduce(false) { BookParts.scan($1) || $0 } }.value
        if found, !Task.isCancelled { show(await list()) }
    }

    private func move(_ u: URL, to dir: URL) {
        store.attempt { let to = try FileOps.move(u, into: dir); if to != u { store.moved(u, to: to) } }
    }

    // MARK: rows

    private func header(_ t: String) -> some View { Text(t).font(.title3.bold()).padding(.horizontal, 20) }

    private func continueReading(_ files: [URL]) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            header("Continue Reading")
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 12) {
                    ForEach(files, id: \.self) { f in
                        Button { path.append(.reader(f, page: nil)) } label: {
                            HStack(spacing: 12) {
                                Thumb(url: f, width: 200).frame(width: 48, height: 66).clipShape(.rect(cornerRadius: 6))
                                    .overlay(RoundedRectangle(cornerRadius: 6).stroke(.quaternary, lineWidth: 0.5))
                                VStack(alignment: .leading, spacing: 6) {
                                    Text(f.deletingPathExtension().lastPathComponent).font(.subheadline.weight(.semibold)).lineLimit(2).multilineTextAlignment(.leading)
                                    if let p = store.progress(f) {
                                        ProgressView(value: Double(p.page + 1), total: Double(max(p.total, p.page + 1)))
                                        Text("Page \(p.page + 1) of \(p.total)").font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                Spacer(minLength: 0)
                            }
                            .padding(12).frame(width: 260, height: 90)
                            .background(Color(.secondarySystemGroupedBackground), in: .rect(cornerRadius: 16))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 16)
            }
        }
    }

    private var audiobooks: some View {
        VStack(alignment: .leading, spacing: 10) {
            header("Audiobooks")
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 12) {
                    ForEach(books) { b in
                        Button { path.append(.audiobook(b.folder)) } label: {
                            HStack(spacing: 10) {
                                Image(systemName: "headphones").font(.title3).foregroundStyle(.tint)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(b.title).font(.subheadline.weight(.semibold)).lineLimit(1)
                                    Text(b.done ? "\(b.chapters.count) chapters" : "\(b.chapters.count) chapters so far").font(.caption).foregroundStyle(.secondary)
                                }
                            }
                            .padding(14).background(Color(.secondarySystemGroupedBackground), in: .rect(cornerRadius: 16))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 16)
            }
        }
    }

    private var library: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("PDFs").font(.title3.bold())
                Spacer()
                Menu {
                    Button { sheet = .new } label: { Label("New PDF", systemImage: "doc.badge.plus") }
                    Button { importing = true } label: { Label("Import PDFs", systemImage: "square.and.arrow.down") }
                    Button { name = ""; naming = .folder } label: { Label("New Folder", systemImage: "folder.badge.plus") }
                } label: { Label("Add", systemImage: "plus").font(.subheadline.weight(.semibold)) } primaryAction: { sheet = .new }
                    .buttonStyle(.bordered).buttonBorderShape(.capsule)
                    .accessibilityIdentifier("add")
            }
            .padding(.horizontal, 20)

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    chip("Unsorted", id: "", dir: store.root, count: unsorted)
                    ForEach(folders, id: \.url) { f in
                        let n = f.url.lastPathComponent
                        chip(n, id: n, dir: f.url, count: f.count)
                            .contextMenu {
                                Button { name = n; naming = .rename(f.url) } label: { Label("Rename", systemImage: "pencil") }
                                Button(role: .destructive) { deleting = f.url } label: { Label("Delete", systemImage: "trash") }
                            }
                    }
                    Button { name = ""; naming = .folder } label: {
                        Image(systemName: "folder.badge.plus").font(.subheadline).padding(.horizontal, 14).frame(height: 34)
                    }
                    .accessibilityLabel("New Folder")
                }
                .padding(.horizontal, 16)
            }

            if pdfs.isEmpty {
                ContentUnavailableView {
                    Label(tab.isEmpty ? "No Unsorted PDFs" : "“\(tab)” Is Empty", systemImage: "doc.text")
                } description: {
                    Text("Make a new PDF or import one from Files. You can also press and hold a PDF and drag it onto a folder.")
                } actions: {
                    Button("New PDF") { sheet = .new }.buttonStyle(.borderedProminent)
                    Button("Import PDFs") { importing = true }
                }
                .padding(.top, 24)
            } else {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 150, maximum: 220), spacing: 16)], alignment: .leading, spacing: 20) {
                    ForEach(pdfs, id: \.self) { card($0) }
                }
                .padding(.horizontal, 16)
            }
        }
    }

    private func chip(_ label: String, id: String, dir: URL, count: Int) -> some View {
        let on = tab == id, hover = dropOn == label
        return Button { tab = id } label: {
            HStack(spacing: 6) {
                Text(label).font(.subheadline.weight(.medium)).lineLimit(1)
                Text("\(count)").font(.caption).opacity(0.7)
            }
            .padding(.horizontal, 14).frame(height: 34)
            .foregroundStyle(on || hover ? Color(.systemBackground) : .primary)
            .background(hover ? Color.coral : on ? .accentColor : Color(.secondarySystemGroupedBackground), in: .capsule)
        }
        .buttonStyle(.plain)
        .dropDestination(for: String.self) { items, _ in
            for key in items where FileOps.isPdf(URL(fileURLWithPath: key)) { move(store.root.appendingPathComponent(key), to: dir) }
            return true
        } isTargeted: { if $0 { dropOn = label } else if dropOn == label { dropOn = nil } }
    }

    private func card(_ f: URL) -> some View {
        let p = store.progress(f)
        let title = f.deletingPathExtension().lastPathComponent
        return Button { path.append(.reader(f, page: nil)) } label: {
            VStack(alignment: .leading, spacing: 8) {
                Thumb(url: f).aspectRatio(0.76, contentMode: .fit)
                    .overlay(alignment: .bottomLeading) {
                        if let p, p.total > 1 {
                            GeometryReader { g in Rectangle().fill(.tint).frame(width: g.size.width * CGFloat(p.page + 1) / CGFloat(p.total)) }.frame(height: 3)
                        }
                    }
                    .overlay(alignment: .bottomTrailing) {
                        if let n = parts[f] {
                            Text("Part \(n)").font(.caption2.bold()).padding(.horizontal, 7).padding(.vertical, 3)
                                .background(Color.accentColor, in: .capsule).padding(8).foregroundStyle(Color(.systemBackground))
                        }
                    }
                    .clipShape(.rect(cornerRadius: 10))
                    .overlay(RoundedRectangle(cornerRadius: 10).stroke(.quaternary, lineWidth: 0.5))
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.subheadline.weight(.medium)).lineLimit(2).multilineTextAlignment(.leading)
                    Group {
                        if let v = maker.progress[f.path] { Text("Audiobook \(Int(v * 100))%") }
                        else if let p, p.total > 1 { Text(p.page + 1 >= p.total ? "Finished" : "Page \(p.page + 1) of \(p.total)") }
                        else { Text(FileOps.modified(f), format: .dateTime.day().month().year()) }
                    }
                    .font(.caption).foregroundStyle(.secondary)
                }
            }
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button { editing = store.editTarget(f) } label: { Label("Edit", systemImage: "square.and.pencil") }
            Button { name = title; naming = .rename(f) } label: { Label("Rename", systemImage: "pencil") }
            Menu {
                if !tab.isEmpty { Button("Unsorted") { move(f, to: store.root) } }
                ForEach(folders.filter { $0.url.lastPathComponent != tab }, id: \.url) { d in Button(d.url.lastPathComponent) { move(f, to: d.url) } }
            } label: { Label("Move to", systemImage: "folder") }
            Button { sheet = .audiobook(f) } label: { Label("Make Audiobook", systemImage: "headphones") }
            Button { sheet = .share(f) } label: { Label("Share", systemImage: "square.and.arrow.up") }
            Button(role: .destructive) { deleting = f } label: { Label("Delete", systemImage: "trash") }
        }
        .draggable(store.key(f)) { Thumb(url: f).frame(width: 90, height: 118).clipShape(.rect(cornerRadius: 8)) }
    }
}

struct NewPdfSheet: View {
    let dir: URL
    let done: (URL, _ ai: Bool) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var mode = Mode.blank
    @State private var name = ""
    @State private var size = PageSize.a4
    @State private var picking = false
    @State private var photos: [PhotosPickerItem] = []
    @State private var pickingPhotos = false
    @State private var busy: String?
    @State private var error: String?

    enum Mode: String, CaseIterable, Identifiable {
        case blank = "Blank", ai = "Generate with AI", photos = "From photos", office = "From Word, Excel or PowerPoint"
        var id: String { rawValue }
        var icon: String { switch self { case .blank: "doc"; case .ai: "sparkles"; case .photos: "photo.on.rectangle"; case .office: "doc.richtext" } }
        var hint: String {
            switch self {
            case .blank: "An empty page to write and draw on."
            case .ai: "Opens a new PDF with an AI chat. Just tell it what to make."
            case .photos: "Each photo becomes a page. Works offline."
            case .office: "Converted on your iPhone. Works offline."
            }
        }
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Picker("Kind", selection: $mode) {
                        ForEach(Mode.allCases) { Label($0.rawValue, systemImage: $0.icon).tag($0) }
                    }
                    .pickerStyle(.inline).labelsHidden()
                } footer: { Text(mode.hint) }
                Section {
                    TextField("Name", text: $name, prompt: Text("New document"))
                    if mode == .blank || mode == .ai {
                        Picker("Page size", selection: $size) { ForEach(PageSize.allCases) { Text($0.label).tag($0) } }
                    }
                }
                if let error { Text(error).foregroundStyle(.red) }
            }
            .navigationTitle("New PDF").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    if busy != nil { ProgressView() } else {
                        Button(mode == .photos ? "Choose Photos" : mode == .office ? "Choose File" : "Create", action: go)
                    }
                }
            }
            .photosPicker(isPresented: $pickingPhotos, selection: $photos, maxSelectionCount: 50, matching: .images)
            .onChange(of: photos) { _, p in if !p.isEmpty { fromPhotos(p) } }
            .fileImporter(isPresented: $picking, allowedContentTypes: OfficeConverter.types) { r in
                if case let .success(u) = r { fromOffice(u) }
            }
        }
        .interactiveDismissDisabled(busy != nil)
    }

    private func target(_ fallback: String) -> URL { FileOps.unique(in: dir, base: name.isEmpty ? fallback : name) }

    private func go() {
        error = nil
        switch mode {
        case .photos: pickingPhotos = true
        case .office: picking = true
        case .blank, .ai:
            do {
                let out = target("New document")
                try PdfMaker.blank(size.size).write(to: out)
                finish(out, ai: mode == .ai)
            } catch { self.error = error.localizedDescription }
        }
    }

    private func finish(_ u: URL, ai: Bool = false) {
        dismiss()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { done(u, ai) } // after the sheet is gone
    }

    private func fromPhotos(_ items: [PhotosPickerItem]) {
        busy = "photos"
        Task {
            var imgs: [UIImage] = []
            for i in items { if let d = try? await i.loadTransferable(type: Data.self), let im = PdfMaker.downsample(d) { imgs.append(im) } }
            busy = nil; photos = []
            guard !imgs.isEmpty else { error = "Those photos could not be opened."; return }
            do { let out = target("Photos"); try PdfMaker.photos(imgs).write(to: out); finish(out) } catch { self.error = error.localizedDescription }
        }
    }

    private func fromOffice(_ u: URL) {
        busy = "office"
        Task {
            defer { busy = nil }
            let scoped = u.startAccessingSecurityScopedResource()
            defer { if scoped { u.stopAccessingSecurityScopedResource() } }
            do {
                let data = try await OfficeConverter().convert(u)
                let out = target(u.deletingPathExtension().lastPathComponent)
                try data.write(to: out); finish(out)
            } catch { self.error = error.localizedDescription }
        }
    }
}
