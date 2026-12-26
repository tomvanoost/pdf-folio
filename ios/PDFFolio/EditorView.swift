import PDFKit
import PhotosUI
import SwiftUI

struct EditorView: View {
    let target: EditTarget
    var startPage = 0
    var onSaved: (URL) -> Void = { _ in }
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss
    @StateObject private var m = EditorModel()
    @StateObject private var ai = AiChat()

    @State private var prompt: TextPrompt?
    @State private var pickingPhoto = false
    @State private var photo: PhotosPickerItem?
    @State private var signing = false
    @State private var chatting = false
    @State private var inserting = false
    @State private var leaving = false
    @State private var copying = false
    @State private var copyName = ""
    @State private var error: String?

    struct TextPrompt: Identifiable { let id = UUID(); var item: EditItem; let isNew: Bool }

    static let palette = [0x000000, 0xD32F2F, 0x1565C0, 0x2E7D32, 0xF9A825, 0x6A1B9A, 0xFFFFFF]

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if let f = m.failed { ContentUnavailableView("Can't Edit This PDF", systemImage: "lock", description: Text(f)) }
                else {
                    EditorCanvas(model: m) { prompt = TextPrompt(item: $0, isNew: $1) }
                        .overlay(alignment: .top) {
                            Text(m.tool.hint).font(.caption).foregroundStyle(.secondary)
                                .padding(.horizontal, 12).padding(.vertical, 6).background(.regularMaterial, in: .capsule).padding(.top, 6).allowsHitTesting(false)
                        }
                        .overlay(alignment: .bottomLeading) {
                            if ai.enabled {
                                Button { chatting = true } label: {
                                    Group { if ai.busy { ProgressView().tint(.white) } else { Image(systemName: "sparkles") } }
                                        .font(.title3).foregroundStyle(.white).frame(width: 52, height: 52).background(Color.brand, in: .circle)
                                }
                                .accessibilityLabel("AI Chat").padding(16)
                            }
                        }
                    pager
                    options
                    tools
                }
            }
            .background(Color(.systemGroupedBackground))
            .navigationTitle(target.target.deletingPathExtension().lastPathComponent)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { toolbar }
        }
        .task {
            m.open(target.source, page: startPage)
            ai.load(key: store.key(target.target), always: target.ai)
            if target.ai, ai.messages.isEmpty { chatting = true }
        }
        .sheet(item: $prompt) { p in
            TextSheet(item: p.item) { i in
                if p.isNew { if !i.text.isEmpty || i.cover != nil { m.add([i], select: i.cover == nil) } }
                else { m.snapshot(); m.update(i) }
            }
        }
        .sheet(isPresented: $signing) { SignatureSheet { m.place($0, maxShare: 0.4) } }
        .sheet(isPresented: $chatting) {
            ChatSheet(ai: ai) { text in
                ai.send(text, key: store.aiKey, model: store.aiModel, size: m.pages.first?.page.visibleSize ?? PageSize.a4.size) { m.replaceAll($0) }
            }
            .presentationDetents([.medium, .large]).presentationBackgroundInteraction(.enabled(upThrough: .medium))
        }
        .photosPicker(isPresented: $pickingPhoto, selection: $photo, matching: .images)
        .onChange(of: photo) { _, p in
            guard let p else { return }
            Task {
                if let d = try? await p.loadTransferable(type: Data.self), let i = PdfMaker.downsample(d) { m.place(i) } else { error = "That photo could not be opened." }
                photo = nil
            }
        }
        .fileImporter(isPresented: $inserting, allowedContentTypes: [.pdf]) { r in
            if case let .success(u) = r, m.insert(u) == 0 { error = "That PDF could not be opened." }
        }
        .confirmationDialog("Save your changes?", isPresented: $leaving, titleVisibility: .visible) {
            Button("Save") { if save(to: target.target) { dismiss() } }
            Button("Discard Changes", role: .destructive) { dismiss() }
        }
        .alert("Save a Copy", isPresented: $copying) {
            TextField("Name", text: $copyName)
            Button("Cancel", role: .cancel) {}
            Button("Save") {
                let u = FileOps.unique(in: target.target.deletingLastPathComponent(), base: copyName)
                if save(to: u) { store.message = nil; dismiss() }
            }
        }
        .alert("PDF Folio", isPresented: Binding(get: { error != nil }, set: { if !$0 { error = nil } })) { Button("OK", role: .cancel) {} } message: { Text(error ?? "") }
        .interactiveDismissDisabled()
    }

    private func save(to u: URL) -> Bool {
        do {
            try m.save(source: target.source, to: u)
            ai.save(key: store.key(u))
            onSaved(u); store.refresh()
            return true
        } catch { self.error = error.localizedDescription; return false }
    }

    @ToolbarContentBuilder private var toolbar: some ToolbarContent {
        ToolbarItem(placement: .cancellationAction) { Button("Close") { if m.dirty { leaving = true } else { dismiss() } } }
        ToolbarItemGroup(placement: .topBarTrailing) {
            Button { m.undo() } label: { Label("Undo", systemImage: "arrow.uturn.backward") }.disabled(!m.canUndo)
            Button { m.redo() } label: { Label("Redo", systemImage: "arrow.uturn.forward") }.disabled(!m.canRedo)
            Menu {
                Section("This page") {
                    Button { m.addBlank() } label: { Label("Add Blank Page", systemImage: "doc.badge.plus") }
                    Button { m.duplicatePage() } label: { Label("Duplicate", systemImage: "plus.square.on.square") }
                    Button { m.rotatePage() } label: { Label("Rotate", systemImage: "rotate.right") }
                    Button { m.movePage(-1) } label: { Label("Move Earlier", systemImage: "arrow.left") }.disabled(m.index == 0)
                    Button { m.movePage(1) } label: { Label("Move Later", systemImage: "arrow.right") }.disabled(m.index + 1 >= m.pages.count)
                    Button(role: .destructive) { m.deletePage() } label: { Label("Delete", systemImage: "trash") }.disabled(m.pages.count < 2)
                }
                Section {
                    Button { inserting = true } label: { Label("Insert Another PDF…", systemImage: "doc.on.doc") }
                    Button { copyName = target.target.deletingPathExtension().lastPathComponent; copying = true } label: { Label("Save a Copy…", systemImage: "square.and.arrow.down.on.square") }
                }
            } label: { Label("Page", systemImage: "ellipsis.circle") }
            Button("Save") { if save(to: target.target) { dismiss() } }.bold().disabled(!m.dirty)
        }
    }

    @ViewBuilder private var pager: some View {
        if m.pages.count > 1 {
            HStack(spacing: 20) {
                Button { m.index -= 1 } label: { Image(systemName: "chevron.left").frame(width: 44, height: 32) }.disabled(m.index == 0).accessibilityLabel("Previous page")
                Text("Page \(m.index + 1) of \(m.pages.count)").font(.footnote.monospacedDigit()).foregroundStyle(.secondary)
                Button { m.index += 1 } label: { Image(systemName: "chevron.right").frame(width: 44, height: 32) }.disabled(m.index + 1 >= m.pages.count).accessibilityLabel("Next page")
            }
            .padding(.vertical, 4)
        }
    }

    @ViewBuilder private var options: some View {
        if let s = m.selectedItem {
            HStack {
                if s.kind == .text { action("Edit", "pencil") { prompt = TextPrompt(item: s, isNew: false) } }
                action("To Front", "square.3.layers.3d.top.filled") { m.arrange(front: true) }
                action("To Back", "square.3.layers.3d.bottom.filled") { m.arrange(front: false) }
                action("Duplicate", "plus.square.on.square") { m.duplicateSelected() }
                action("Delete", "trash") { m.removeSelected() }.tint(.red)
            }
            .padding(.vertical, 8).background(.bar)
        } else if [.text, .pen, .highlight, .underline, .strike, .shape].contains(m.tool) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 12) {
                    Swatches(color: $m.color)
                    if m.tool == .pen || m.tool == .shape {
                        Divider().frame(height: 26)
                        Slider(value: $m.width, in: 0.5...14).frame(width: 110).accessibilityLabel("Thickness")
                    }
                    if m.tool == .shape {
                        Picker("Shape", selection: $m.shape) { ForEach(ShapeKind.allCases) { Image(systemName: $0.icon).tag($0).accessibilityLabel($0.rawValue) } }.pickerStyle(.segmented).frame(width: 190)
                        Toggle("Fill", isOn: $m.filled).toggleStyle(.button)
                    }
                }
                .padding(.horizontal, 16)
            }
            .padding(.vertical, 8).background(.bar)
        }
    }

    private func action(_ t: String, _ icon: String, _ go: @escaping () -> Void) -> some View {
        Button(action: go) { VStack(spacing: 3) { Image(systemName: icon).frame(height: 20); Text(t).font(.caption2) }.frame(maxWidth: .infinity) }
    }

    private var tools: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 4) {
                ForEach(Tool.allCases) { t in
                    Button {
                        m.tool = t
                        if t == .image { pickingPhoto = true; m.tool = .select }
                        if t == .sign { signing = true; m.tool = .select }
                    } label: {
                        VStack(spacing: 4) { Image(systemName: t.icon).font(.system(size: 19)).frame(height: 24); Text(t.rawValue).font(.caption2) }
                            .frame(width: 68, height: 52)
                            .foregroundStyle(m.tool == t ? AnyShapeStyle(.tint) : AnyShapeStyle(.secondary))
                            .background(m.tool == t ? Color.brand.opacity(0.12) : .clear, in: .rect(cornerRadius: 12))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 10).padding(.vertical, 6)
        }
        .background(.bar)
    }
}

struct Swatches: View {
    @Binding var color: Int
    var body: some View {
        HStack(spacing: 10) {
            ForEach(EditorView.palette, id: \.self) { c in
                Button { color = c } label: {
                    Circle().fill(Color(UIColor(rgb: c))).frame(width: 26, height: 26)
                        .overlay(Circle().stroke(.quaternary))
                        .overlay { if c == color { Circle().stroke(.tint, lineWidth: 2.5).padding(-4) } }
                }
                .buttonStyle(.plain).padding(4)
            }
            ColorPicker("Other colour", selection: Binding(get: { Color(UIColor(rgb: color)) }, set: { color = UIColor($0).rgb }), supportsOpacity: false).labelsHidden()
        }
    }
}

struct TextSheet: View {
    @State var item: EditItem
    let done: (EditItem) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                TypingField(text: $item.text, font: item.font.ui(18, bold: item.bold)).frame(height: 96)
                    .overlay(alignment: .topLeading) { if item.text.isEmpty { Text("Type here…").foregroundStyle(.tertiary).allowsHitTesting(false) } }
                Section {
                    Picker("Font", selection: $item.font) { ForEach(PdfFont.allCases) { Text($0.label).tag($0) } }
                    Toggle("Bold", isOn: $item.bold)
                    VStack(alignment: .leading) {
                        Text("Size: \(Double(item.size).formatted(.number.precision(.fractionLength(0...1)))) pt")
                        Slider(value: $item.size, in: 5...120)
                    }
                    ScrollView(.horizontal, showsIndicators: false) { Swatches(color: $item.color).padding(.vertical, 4) }
                }
            }
            .navigationTitle("Text").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("Done") { done(item); dismiss() } }
            }
        }
    }
}

/// A text box that opens the keyboard by itself.
struct TypingField: UIViewRepresentable {
    @Binding var text: String
    let font: UIFont

    final class Field: UITextView {
        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window != nil { focus(tries: 12) }
        }
        /// While the sheet is still sliding up iOS can refuse the focus or take it back, so keep asking for a moment.
        private func focus(tries: Int) {
            guard tries > 0 else { return }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) { [weak self] in
                guard let self, self.window != nil, !self.touched else { return }
                if !self.isFirstResponder { self.becomeFirstResponder() }
                self.focus(tries: tries - 1)
            }
        }
        /// Set once the user types, so the keyboard doesn't come back after they close it.
        var touched = false
    }
    final class Coordinator: NSObject, UITextViewDelegate {
        var text: Binding<String>
        init(_ t: Binding<String>) { text = t }
        func textViewDidChange(_ v: UITextView) { (v as? Field)?.touched = true; text.wrappedValue = v.text }
    }
    func makeCoordinator() -> Coordinator { Coordinator($text) }
    func makeUIView(context: Context) -> Field {
        let v = Field()
        v.backgroundColor = .clear; v.textContainerInset = .zero; v.textContainer.lineFragmentPadding = 0
        v.delegate = context.coordinator; v.accessibilityLabel = "Text"; v.accessibilityIdentifier = "typing"
        return v
    }
    func updateUIView(_ v: Field, context: Context) {
        context.coordinator.text = $text
        if v.text != text { v.text = text }
        v.font = font; v.textColor = .label
    }
}

struct SignatureSheet: View {
    let place: (UIImage) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var strokes: [[CGPoint]] = []
    @State private var live: [CGPoint] = []
    @State private var saved = UIImage(contentsOfFile: SignatureSheet.file.path)
    static let file = Store.support.appendingPathComponent("signature.png")

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                if let saved {
                    Image(uiImage: saved).resizable().scaledToFit().frame(maxWidth: .infinity, maxHeight: 220).padding().background(.white, in: .rect(cornerRadius: 16))
                    Button("Draw a New One") { self.saved = nil }
                } else {
                    Canvas { c, _ in for s in strokes + [live] { c.stroke(path(s), with: .color(.black), style: StrokeStyle(lineWidth: 3.5, lineCap: .round, lineJoin: .round)) } }
                        .frame(height: 220).background(.white, in: .rect(cornerRadius: 16))
                        .overlay { if strokes.isEmpty, live.isEmpty { Text("Sign here with your finger").foregroundStyle(.gray) } }
                        .gesture(DragGesture(minimumDistance: 0).onChanged { live.append($0.location) }.onEnded { _ in strokes.append(live); live = [] })
                    Button("Clear") { strokes = [] }.disabled(strokes.isEmpty)
                }
                Spacer()
            }
            .padding().background(Color(.systemGroupedBackground))
            .navigationTitle("Signature").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("Place") { finish() }.disabled(saved == nil && strokes.isEmpty) }
            }
        }
        .presentationDetents([.medium]).interactiveDismissDisabled(!strokes.isEmpty)
    }
    private func path(_ s: [CGPoint]) -> Path { Path { p in p.addLines(s) } }
    private func finish() {
        if let saved { place(saved); dismiss(); return }
        let all = Path { p in strokes.forEach { p.addPath(path($0)) } }
        let b = all.boundingRect.insetBy(dx: -4, dy: -4)
        let f = UIGraphicsImageRendererFormat(); f.scale = 4; f.opaque = false
        let img = UIGraphicsImageRenderer(size: b.size, format: f).image { c in
            c.cgContext.translateBy(x: -b.minX, y: -b.minY)
            c.cgContext.setLineWidth(3.5); c.cgContext.setLineCap(.round); c.cgContext.setLineJoin(.round)
            c.cgContext.addPath(all.cgPath); c.cgContext.strokePath()
        }
        try? img.pngData()?.write(to: SignatureSheet.file)
        place(img); dismiss()
    }
}
