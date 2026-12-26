import AVFoundation
import PDFKit
import SwiftUI

/// A folder with one audio file per chapter, made from a PDF.
struct Audiobook: Identifiable {
    let folder: URL
    let chapters: [URL]
    let done: Bool
    var id: String { folder.path }
    var title: String { folder.lastPathComponent }

    struct Cue: Codable { var t: Double; var page: Int; var text: String }

    static var home: URL { Store.support.appendingPathComponent("Audiobooks") }
    static func folder(for pdf: URL) -> URL { home.appendingPathComponent(String(FileOps.sanitize(pdf.deletingPathExtension().lastPathComponent).prefix(80))) }

    static func load(_ f: URL) -> Audiobook {
        let c = ((try? FileManager.default.contentsOfDirectory(at: f, includingPropertiesForKeys: nil)) ?? []).filter { $0.pathExtension == "m4a" }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
        return Audiobook(folder: f, chapters: c, done: FileManager.default.fileExists(atPath: f.appendingPathComponent("done").path))
    }
    static func all() -> [Audiobook] {
        ((try? FileManager.default.contentsOfDirectory(at: home, includingPropertiesForKeys: nil)) ?? []).map(load).filter { !$0.chapters.isEmpty }
            .sorted { FileOps.modified($0.folder) > FileOps.modified($1.folder) }
    }

    /// "03 - The Storm.m4a" is "The Storm".
    static func name(_ u: URL) -> String { u.deletingPathExtension().lastPathComponent.replacing(regex: "^\\d+ - ", with: "") }
    static func cues(_ u: URL) -> [Cue] {
        (try? Data(contentsOf: u.deletingPathExtension().appendingPathExtension("json"))).flatMap { try? JSONDecoder().decode([Cue].self, from: $0) } ?? []
    }

    struct Section { var title: String; var pages: Range<Int> }
    /// Chapters found in the text, or else parts of ten pages.
    static func sections(_ r: DocStructure.Result) -> [Section] {
        let n = r.pages.count
        let top = r.chapters.filter { $0.level == 0 }
        var starts: [Chapter] = []
        for c in top.isEmpty ? r.chapters : top where starts.last?.page != c.page { starts.append(c) }
        guard starts.count >= 2 else {
            return stride(from: 0, to: n, by: 10).enumerated().map { Section(title: "Part \($0 + 1)", pages: $1..<min(n, $1 + 10)) }
        }
        var out: [Section] = starts[0].page > 0 ? [Section(title: "Intro", pages: 0..<starts[0].page)] : []
        for (i, c) in starts.enumerated() { out.append(Section(title: c.title, pages: c.page..<(i + 1 < starts.count ? starts[i + 1].page : n))) }
        return out
    }
}

/// Makes audiobooks with the iPhone's own voices. Finished chapters are kept, so it can carry on later.
@MainActor
final class AudiobookMaker: ObservableObject {
    static let shared = AudiobookMaker()
    @Published private(set) var progress: [String: Double] = [:]
    @Published private(set) var status: [String: String] = [:]
    @Published private(set) var version = 0
    private var tasks: [String: Task<Void, Never>] = [:]

    func start(_ pdf: URL, voice id: String?, rate: Double) {
        let k = pdf.path
        guard tasks[k] == nil else { return }
        progress[k] = 0; status[k] = "Reading the PDF…"
        UIApplication.shared.isIdleTimerDisabled = true
        let bg = UIApplication.shared.beginBackgroundTask(expirationHandler: nil)
        tasks[k] = Task {
            do { try await make(pdf, k, id, rate); status[k] = nil }
            catch is CancellationError { status[k] = nil }
            catch { status[k] = error.localizedDescription }
            progress[k] = nil; tasks[k] = nil; version += 1
            if tasks.isEmpty { UIApplication.shared.isIdleTimerDisabled = false }
            UIApplication.shared.endBackgroundTask(bg)
        }
    }
    func cancel(_ pdf: URL) { tasks[pdf.path]?.cancel() }

    private func make(_ pdf: URL, _ k: String, _ id: String?, _ rate: Double) async throws {
        let text = await Task.detached { DocText.load(pdf) }.value
        if text.isEmpty { throw AppError("This PDF has no text to read. If it is a scan, choose Recognize Text first.") }
        let voice = Voices.pick(id, text.language)
        let folder = Audiobook.folder(for: pdf)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try pdf.lastPathComponent.write(to: folder.appendingPathComponent("source"), atomically: true, encoding: .utf8)
        let sections = Audiobook.sections(text.result)
        let scripts = sections.map { s in Voices.script(text.result.pages.enumerated().map { s.pages.contains($0) ? $1 : [] }) }
        let total = max(1, scripts.joined().reduce(0) { $0 + $1.text.count })
        var said = 0
        for (i, s) in sections.enumerated() where !scripts[i].isEmpty {
            let base = String(format: "%02d - ", i + 1) + String(FileOps.sanitize(s.title).prefix(60))
            let out = folder.appendingPathComponent(base + ".m4a")
            let chars = scripts[i].reduce(0) { $0 + $1.text.count }
            if FileManager.default.fileExists(atPath: out.path) { said += chars; continue }
            status[k] = "Chapter \(i + 1) of \(sections.count): \(s.title)"
            let tmp = folder.appendingPathComponent("making.caf")
            try? FileManager.default.removeItem(at: tmp)
            let w = SpeechWriter(url: tmp)
            var cues: [Audiobook.Cue] = []
            for line in scripts[i] {
                try Task.checkCancellation()
                cues.append(.init(t: w.seconds, page: line.page, text: line.text))
                try await w.add(line, voice: voice, rate: rate)
                said += line.text.count
                progress[k] = Double(said) / Double(total)
            }
            w.close()
            guard w.seconds > 0 else { throw AppError("This voice can't make audio files. Pick another voice and try again.") }
            try JSONEncoder().encode(cues).write(to: folder.appendingPathComponent(base + ".json"))
            try FileManager.default.moveItem(at: tmp, to: out)
            version += 1
        }
        try Data().write(to: folder.appendingPathComponent("done"))
    }
}

/// Writes spoken sentences after each other into one AAC file.
@MainActor
final class SpeechWriter {
    private let url: URL
    private var file: AVAudioFile?
    private let synth = AVSpeechSynthesizer()
    private(set) var seconds = 0.0
    init(url: URL) { self.url = url }

    func add(_ s: Spoken, voice: AVSpeechSynthesisVoice?, rate: Double) async throws {
        try silence(s.pauseBefore)
        let u = Voices.utterance(Spoken(page: 0, text: s.text, pauseAfter: 0), voice, rate: rate)
        for try await b in speak(u) { try write(b) }
        try silence(s.pauseAfter)
    }

    private func speak(_ u: AVSpeechUtterance) -> AsyncThrowingStream<AVAudioPCMBuffer, Error> {
        AsyncThrowingStream { c in
            synth.write(u) { b in
                guard let b = b as? AVAudioPCMBuffer, b.frameLength > 0 else { c.finish(); return }
                c.yield(b)
            }
        }
    }

    private func write(_ b: AVAudioPCMBuffer) throws {
        if file == nil {
            let rate = b.format.sampleRate
            file = try AVAudioFile(forWriting: url, settings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: rate, AVNumberOfChannelsKey: b.format.channelCount],
                                   commonFormat: b.format.commonFormat, interleaved: b.format.isInterleaved)
        }
        try file!.write(from: b)
        seconds += Double(b.frameLength) / b.format.sampleRate
    }

    private func silence(_ s: Double) throws {
        guard let file, s > 0, let b = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: AVAudioFrameCount(s * file.processingFormat.sampleRate)) else { return }
        b.frameLength = b.frameCapacity
        for a in UnsafeMutableAudioBufferListPointer(b.mutableAudioBufferList) { if let d = a.mData { memset(d, 0, Int(a.mDataByteSize)) } }
        try write(b)
    }
    func close() { file = nil }
}

struct AudiobookSheet: View {
    let url: URL
    @EnvironmentObject var store: Store
    @ObservedObject private var maker = AudiobookMaker.shared
    @Environment(\.dismiss) private var dismiss
    @State private var lang: String?
    @State private var voices = false

    var body: some View {
        let running = maker.progress[url.path]
        let book = Audiobook.load(Audiobook.folder(for: url))
        NavigationStack {
            VStack(spacing: 20) {
                Image(systemName: "headphones").font(.system(size: 52)).foregroundStyle(.tint).padding(.top, 24)
                Text(url.deletingPathExtension().lastPathComponent).font(.title3.bold()).multilineTextAlignment(.center)
                Text(book.done ? "This audiobook is ready. You'll find it in your library under Audiobooks."
                    : "Makes one audio file for each chapter with a voice on your iPhone. It works offline. Keep PDF Folio open while it's working; if you leave, it continues where it stopped.")
                    .font(.subheadline).foregroundStyle(.secondary).multilineTextAlignment(.center)
                if let running { ProgressView(value: running) }
                if let s = maker.status[url.path] { Text(s).font(.footnote).foregroundStyle(running == nil ? .red : .secondary).lineLimit(3) }
                Spacer()
                if running != nil { Button("Stop", role: .destructive) { maker.cancel(url) }.buttonStyle(.bordered) }
                else if !book.done {
                    Button("Choose Voice") { voices = true }.disabled(lang == nil)
                    Button { maker.start(url, voice: lang.flatMap { store.voice(for: $0) }, rate: store.rate) } label: {
                        Text(book.chapters.isEmpty ? "Make Audiobook" : "Continue").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent).controlSize(.large).disabled(lang == nil)
                }
            }
            .padding(24)
            .navigationTitle("Audiobook").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
        .sheet(isPresented: $voices) { VoiceSheet(lang: lang ?? "en") }
        .task {
            let u = url
            lang = await Task.detached {
                let d = PDFDocument(url: u)
                return DocStructure.language((0..<min(12, d?.pageCount ?? 0)).compactMap { d?.page(at: $0)?.string }.joined(separator: " "))
            }.value
        }
    }
}

@MainActor
final class AudiobookPlayer: NSObject, ObservableObject, AVAudioPlayerDelegate {
    enum Sleep: Equatable { case off, at(Date), chapter }
    @Published var chapter = 0
    @Published var time = 0.0
    @Published var duration = 1.0
    @Published var playing = false
    @Published var rate = 1.0 { didSet { player?.rate = Float(rate); UserDefaults.standard.set(rate, forKey: "abRate") } }
    @Published var sleep = Sleep.off
    @Published var cues: [Audiobook.Cue] = []
    private(set) var book: Audiobook?
    private var player: AVAudioPlayer?
    private var timer: Timer?
    private var saveKey: String { "ab." + (book?.title ?? "") }

    var cue: Audiobook.Cue? { cues.last { $0.t <= time + 0.05 } }

    func open(_ b: Audiobook) {
        guard book == nil else { return }
        book = b
        rate = UserDefaults.standard.object(forKey: "abRate") as? Double ?? 1
        let s = UserDefaults.standard.array(forKey: saveKey) as? [Double] ?? [0, 0]
        load(min(Int(s[0]), max(0, b.chapters.count - 1)), at: s[1], play: false)
        timer = Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) { [weak self] _ in MainActor.assumeIsolated { self?.tick() } }
    }

    func load(_ c: Int, at t: Double = 0, play: Bool) {
        guard let book, book.chapters.indices.contains(c), let p = try? AVAudioPlayer(contentsOf: book.chapters[c]) else { playing = false; return }
        player?.stop()
        p.enableRate = true; p.delegate = self; p.rate = Float(rate)
        player = p; chapter = c; duration = max(p.duration, 0.1); cues = Audiobook.cues(book.chapters[c])
        p.currentTime = min(t, duration); time = p.currentTime
        play ? start() : save()
    }

    private func start() {
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio)
        try? AVAudioSession.sharedInstance().setActive(true)
        Remote.shared.take(play: { [weak self] in self?.toggle() }, next: { [weak self] in self?.jump(1) }, previous: { [weak self] in self?.jump(-1) })
        player?.play(); playing = true; nowPlaying()
    }
    func toggle() { if playing { player?.pause(); playing = false; save(); nowPlaying() } else { start() } }
    func seek(_ t: Double) { player?.currentTime = min(max(0, t), duration); time = player?.currentTime ?? 0; save(); nowPlaying() }
    func jump(_ d: Int) {
        if d < 0, time > 4 { seek(0); return }
        if book?.chapters.indices.contains(chapter + d) == true { load(chapter + d, play: playing) }
    }
    private func nowPlaying() {
        guard let book else { return }
        Remote.shared.show(title: Audiobook.name(book.chapters[chapter]), artist: book.title, playing: playing, time: time, duration: duration, rate: rate)
    }
    private func save() { UserDefaults.standard.set([Double(chapter), time], forKey: saveKey) }
    private func tick() {
        guard playing, let player else { return }
        time = player.currentTime
        save()
        if case let .at(d) = sleep, d <= Date() { sleep = .off; toggle() }
    }
    func close() { player?.stop(); playing = false; timer?.invalidate(); if book != nil { save() }; Remote.shared.release() }

    nonisolated func audioPlayerDidFinishPlaying(_ p: AVAudioPlayer, successfully: Bool) {
        Task { @MainActor in
            guard p === self.player, let book = self.book else { return }
            let stop = self.sleep == .chapter
            if stop { self.sleep = .off }
            if book.chapters.indices.contains(self.chapter + 1) { self.load(self.chapter + 1, play: !stop) }
            if stop || self.player === p { self.playing = false; self.nowPlaying() }
        }
    }
}

struct AudiobookPlayerView: View {
    let folder: URL
    @Binding var path: [Route]
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss
    @StateObject private var p = AudiobookPlayer()
    @State private var pdf: URL?
    @State private var chapters = false
    @State private var sharing = false
    @State private var deleting = false

    var body: some View {
        let book = p.book ?? Audiobook.load(folder)
        VStack(spacing: 24) {
            Spacer(minLength: 0)
            Group {
                if let pdf { Thumb(url: pdf) } else { Color.accentColor.overlay(Image(systemName: "headphones").font(.system(size: 60)).foregroundStyle(.white)) }
            }
            .aspectRatio(0.76, contentMode: .fit).frame(maxHeight: 300).clipShape(.rect(cornerRadius: 12)).shadow(color: .black.opacity(0.12), radius: 12, y: 6)
            VStack(spacing: 4) {
                Text(book.chapters.indices.contains(p.chapter) ? Audiobook.name(book.chapters[p.chapter]) : "").font(.title3.bold()).lineLimit(2).multilineTextAlignment(.center)
                Text(book.title).font(.subheadline).foregroundStyle(.secondary).lineLimit(1)
            }
            // Read along: the sentence you hear; tap it to open that page
            Button { if let pdf, let c = p.cue { path.append(.reader(pdf, page: c.page)) } } label: {
                Text(p.cue?.text ?? " ").font(.callout).lineLimit(4).multilineTextAlignment(.center).frame(maxWidth: .infinity, minHeight: 84)
            }
            .buttonStyle(.plain).foregroundStyle(.secondary)
            VStack(spacing: 2) {
                Slider(value: Binding(get: { p.time }, set: { p.seek($0) }), in: 0...p.duration)
                HStack { Text(clock(p.time)); Spacer(); Text("-" + clock(p.duration - p.time)) }.font(.caption.monospacedDigit()).foregroundStyle(.secondary)
            }
            HStack(spacing: 30) {
                Button { p.jump(-1) } label: { Image(systemName: "backward.end.fill") }.accessibilityLabel("Previous chapter")
                Button { p.seek(p.time - 15) } label: { Image(systemName: "gobackward.15") }.accessibilityLabel("Back 15 seconds")
                Button { p.toggle() } label: { Image(systemName: p.playing ? "pause.circle.fill" : "play.circle.fill").font(.system(size: 64)) }.accessibilityLabel(p.playing ? "Pause" : "Play")
                Button { p.seek(p.time + 15) } label: { Image(systemName: "goforward.15") }.accessibilityLabel("Forward 15 seconds")
                Button { p.jump(1) } label: { Image(systemName: "forward.end.fill") }.accessibilityLabel("Next chapter")
            }
            .font(.title2)
            HStack {
                Menu { Picker("Speed", selection: $p.rate) { ForEach([0.75, 1, 1.25, 1.5, 1.75, 2], id: \.self) { Text("\($0.formatted())×").tag($0) } } }
                    label: { Label("\(p.rate.formatted())×", systemImage: "gauge.with.needle") }
                Spacer()
                Menu {
                    ForEach([15, 30, 45, 60], id: \.self) { m in Button("\(m) minutes") { p.sleep = .at(Date().addingTimeInterval(Double(m) * 60)) } }
                    Button("End of chapter") { p.sleep = .chapter }
                    if p.sleep != .off { Button("Turn off", role: .destructive) { p.sleep = .off } }
                } label: { Label(sleepLabel, systemImage: p.sleep == .off ? "moon" : "moon.fill") }
                Spacer()
                Button { chapters = true } label: { Label("Chapters", systemImage: "list.bullet") }
            }
            .font(.subheadline)
        }
        .padding(24)
        .background(Color(.systemGroupedBackground))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            Menu {
                Button { sharing = true } label: { Label("Share Audio Files", systemImage: "square.and.arrow.up") }
                Button(role: .destructive) { deleting = true } label: { Label("Delete Audiobook", systemImage: "trash") }
            } label: { Label("More", systemImage: "ellipsis.circle") }
        }
        .confirmationDialog("Delete this audiobook?", isPresented: $deleting, titleVisibility: .visible) {
            Button("Delete", role: .destructive) { p.close(); store.attempt { try FileManager.default.removeItem(at: folder) }; dismiss() }
        } message: { Text("The PDF stays in your library.") }
        .sheet(isPresented: $sharing) { ShareSheet(items: book.chapters) }
        .sheet(isPresented: $chapters) {
            NavigationStack {
                List(Array(book.chapters.enumerated()), id: \.offset) { i, u in
                    Button { p.load(i, play: true); chapters = false } label: {
                        HStack { Text(Audiobook.name(u)).foregroundStyle(Color.primary); Spacer(); if i == p.chapter { Image(systemName: "speaker.wave.2.fill").foregroundStyle(.tint) } }
                    }
                }
                .navigationTitle("Chapters").navigationBarTitleDisplayMode(.inline)
            }
            .presentationDetents([.medium, .large])
        }
        .task {
            p.open(Audiobook.load(folder))
            let root = store.root
            guard let n = try? String(contentsOf: folder.appendingPathComponent("source"), encoding: .utf8) else { return }
            pdf = await Task.detached { ([root] + FileOps.folders(root)).map { $0.appendingPathComponent(n) }.first { FileManager.default.fileExists(atPath: $0.path) } }.value
        }
        .onDisappear { if !path.contains(.audiobook(folder)) { p.close() } }
    }

    private var sleepLabel: String {
        switch p.sleep {
        case .off: "Sleep"
        case .chapter: "End of chapter"
        case let .at(d): d.formatted(date: .omitted, time: .shortened)
        }
    }
    private func clock(_ s: Double) -> String { Duration.seconds(max(0, s)).formatted(s >= 3600 ? .time(pattern: .hourMinuteSecond) : .time(pattern: .minuteSecond)) }
}
