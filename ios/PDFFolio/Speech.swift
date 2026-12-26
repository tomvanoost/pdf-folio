import AVFoundation
import MediaPlayer
import SwiftUI

struct Spoken: Equatable { let page: Int; let text: String; var heading = false; var pauseAfter = 0.15; var pauseBefore = 0.0 }

enum Voices {
    static func all(_ lang: String) -> [AVSpeechSynthesisVoice] {
        AVSpeechSynthesisVoice.speechVoices().filter { $0.language.hasPrefix(lang) && !$0.voiceTraits.contains(.isNoveltyVoice) }
            .sorted { ($0.quality.rawValue, $1.name) > ($1.quality.rawValue, $0.name) }
    }
    static func pick(_ id: String?, _ lang: String) -> AVSpeechSynthesisVoice? {
        if let id, let v = AVSpeechSynthesisVoice(identifier: id) { return v }
        let v = all(lang), here = Locale.current.identifier(.bcp47)
        let best = v.first?.quality
        return v.first { $0.quality == best && $0.language == here } ?? v.first ?? AVSpeechSynthesisVoice(language: lang)
    }
    static func quality(_ v: AVSpeechSynthesisVoice) -> String {
        switch v.quality { case .premium: "Premium"; case .enhanced: "Enhanced"; default: "Standard" }
    }
    static func utterance(_ s: Spoken, _ voice: AVSpeechSynthesisVoice?, rate: Double) -> AVSpeechUtterance {
        let u = AVSpeechUtterance(string: s.text)
        u.voice = voice
        u.rate = min(AVSpeechUtteranceMaximumSpeechRate, max(AVSpeechUtteranceMinimumSpeechRate, AVSpeechUtteranceDefaultSpeechRate * Float(rate)))
        u.preUtteranceDelay = s.pauseBefore; u.postUtteranceDelay = s.pauseAfter
        return u
    }
    /// Sentences with a pause around titles and between paragraphs.
    static func script(_ pages: [[Block]], from: Int = 0) -> [Spoken] {
        var out: [Spoken] = []
        for p in pages.indices where p >= from {
            for b in pages[p] {
                if b.heading { out.append(Spoken(page: p, text: b.text, heading: true, pauseAfter: 0.9, pauseBefore: out.isEmpty ? 0 : 0.6)); continue }
                let s = DocStructure.sentences(b.text)
                for (i, t) in s.enumerated() { out.append(Spoken(page: p, text: t, pauseAfter: i == s.count - 1 ? 0.4 : 0.12)) }
            }
        }
        return out
    }
}

/// Reads a document aloud, sentence by sentence.
@MainActor
final class Speaker: NSObject, ObservableObject, AVSpeechSynthesizerDelegate {
    @Published private(set) var active = false
    @Published private(set) var playing = false
    @Published private(set) var current: Spoken?
    var title = ""
    private var synth = AVSpeechSynthesizer()
    private var script: [Spoken] = []
    private var i = 0
    private var voice: AVSpeechSynthesisVoice?
    private var rate = 0.9
    private var live: AVSpeechUtterance?

    func start(_ pages: [[Block]], from: Int, lang: String, voice id: String?, rate: Double) {
        script = Voices.script(pages, from: from)
        guard !script.isEmpty else { return }
        voice = Voices.pick(id, lang); self.rate = rate; i = 0
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio)
        try? AVAudioSession.sharedInstance().setActive(true)
        active = true
        Remote.shared.take(play: { [weak self] in self?.toggle() }, next: { [weak self] in self?.skip(1) }, previous: { [weak self] in self?.skip(-1) })
        say()
    }

    private func say() {
        guard script.indices.contains(i) else { stop(); return }
        live = nil
        synth.delegate = nil; synth.stopSpeaking(at: .immediate)
        synth = AVSpeechSynthesizer(); synth.delegate = self
        let u = Voices.utterance(script[i], voice, rate: rate)
        live = u; current = script[i]; playing = true
        synth.speak(u)
        Remote.shared.show(title: title, artist: "Read aloud", playing: true)
    }

    func toggle() { playing ? pause() : resume() }
    func pause() {
        guard active, playing else { return }
        synth.pauseSpeaking(at: .immediate); playing = false
        Remote.shared.show(title: title, artist: "Read aloud", playing: false)
    }
    private func resume() {
        guard active else { return }
        if synth.isPaused { synth.continueSpeaking(); playing = true; Remote.shared.show(title: title, artist: "Read aloud", playing: true) } else { say() }
    }
    func skip(_ d: Int) { guard active else { return }; i = min(max(0, i + d), script.count - 1); say() }
    func stop() {
        guard active else { return }
        live = nil; synth.stopSpeaking(at: .immediate)
        active = false; playing = false; current = nil
        Remote.shared.release()
    }
    /// A new voice or speed starts with the current sentence.
    func change(voice id: String?, lang: String, rate: Double) {
        voice = Voices.pick(id, lang); self.rate = rate
        if active, playing { say() }
    }

    nonisolated func speechSynthesizer(_ s: AVSpeechSynthesizer, didFinish u: AVSpeechUtterance) {
        Task { @MainActor in
            guard u === self.live, self.active else { return }
            self.i += 1; self.say()
        }
    }
}

/// Lock screen and headphone buttons.
@MainActor
final class Remote {
    static let shared = Remote()
    private var play: (() -> Void)?, next: (() -> Void)?, previous: (() -> Void)?
    private var wired = false

    func take(play: @escaping () -> Void, next: @escaping () -> Void, previous: @escaping () -> Void) {
        self.play = play; self.next = next; self.previous = previous
        guard !wired else { return }
        wired = true
        let c = MPRemoteCommandCenter.shared()
        for cmd in [c.playCommand, c.pauseCommand, c.togglePlayPauseCommand] { cmd.addTarget { _ in Task { @MainActor in Remote.shared.play?() }; return .success } }
        c.nextTrackCommand.addTarget { _ in Task { @MainActor in Remote.shared.next?() }; return .success }
        c.previousTrackCommand.addTarget { _ in Task { @MainActor in Remote.shared.previous?() }; return .success }
    }
    func show(title: String, artist: String, playing: Bool, time: Double? = nil, duration: Double? = nil, rate: Double = 1) {
        var i: [String: Any] = [MPMediaItemPropertyTitle: title, MPMediaItemPropertyArtist: artist, MPNowPlayingInfoPropertyPlaybackRate: playing ? rate : 0]
        if let time { i[MPNowPlayingInfoPropertyElapsedPlaybackTime] = time }
        if let duration { i[MPMediaItemPropertyPlaybackDuration] = duration }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = i
    }
    func release() { play = nil; next = nil; previous = nil; MPNowPlayingInfoCenter.default().nowPlayingInfo = nil }
}

struct VoiceSheet: View {
    let lang: String
    var speaker: Speaker?
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                Section("Speed") {
                    HStack {
                        Image(systemName: "tortoise").foregroundStyle(.secondary)
                        Slider(value: $store.rate, in: 0.5...1.6, step: 0.05) { editing in if !editing { apply() } }
                        Image(systemName: "hare").foregroundStyle(.secondary)
                    }
                    LabeledContent("Reading speed", value: String(format: "%.2f×", store.rate))
                }
                Section {
                    let now = Voices.pick(store.voice(for: lang), lang)?.identifier
                    ForEach(Voices.all(lang), id: \.identifier) { v in
                        Button { store.setVoice(v.identifier, for: lang); apply() } label: {
                            HStack {
                                VStack(alignment: .leading) {
                                    Text(v.name).foregroundStyle(Color.primary)
                                    Text("\(Locale.current.localizedString(forIdentifier: v.language) ?? v.language) · \(Voices.quality(v))").font(.caption).foregroundStyle(Color.secondary)
                                }
                                Spacer()
                                if v.identifier == now { Image(systemName: "checkmark").foregroundStyle(.tint) }
                            }
                        }
                    }
                } header: { Text("Voice (\(Locale.current.localizedString(forLanguageCode: lang) ?? lang))") } footer: {
                    Text("For much nicer voices, download an Enhanced or Premium voice for free: iPhone Settings › Accessibility › Read & Speak (or Spoken Content) › Voices.")
                }
            }
            .navigationTitle("Voice & Speed").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
    }
    private func apply() { speaker?.change(voice: store.voice(for: lang), lang: lang, rate: store.rate) }
}
