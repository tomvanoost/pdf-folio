import SwiftUI
import CryptoKit

typealias JSON = [String: Any]

struct ChatMsg: Identifiable { let id = UUID(); let fromUser: Bool; let text: String; var isError = false }

/// Talks to Google's Gemini API.
enum Gemini {
    static let fast = "gemini-flash-lite-latest"
    static let smart = "gemini-3-flash-preview"
    /// Tried in order when a model is busy or unavailable.
    private static let chain = [smart, "gemini-3.5-flash", "gemini-flash-latest", fast]

    private static let system = """
You are the AI designer inside a PDF app. The user tells you what the PDF should be, or what to change,
and you return the whole PDF as JSON. Your #1 job: do EXACTLY what the user asks, and make it look great.

Answer ONLY with JSON:
{"reply": "1-2 short sentences in the user's language: what you did",
 "document": {
   "pageSize": "A4" | "A4_LANDSCAPE" | "LETTER" | "A5",
   "font": "SANS" | "SERIF" | "MONO" | "HAND" | "SCRIPT" | "CLASSIC",
   "accentColor": "#RRGGBB",        (headings, table headers, bullets, panels)
   "textColor": "#RRGGBB",          (normal text, default #222222)
   "pageColor": "#RRGGBB",          (page background, default #FFFFFF)
   "baseSize": 11,                  (normal text size in pt)
   "margins": "narrow" | "normal" | "wide",
   "header": "text at the top of every page" (optional),
   "footer": "text at the bottom of every page" (optional),
   "pageNumbers": true | false,
   "fitOnePage": true | false,      (true for flyers, posters, invitations, cards: everything is shrunk to fit on one page)
   "blocks": [ ...in reading order, top to bottom... ]
 }}

Block types:
 {"type":"banner","text":"...","subtitle":"..."}   full-width coloured band edge to edge with big text; perfect as the top of a flyer, poster, invitation or cover
 {"type":"title","text":"..."}
 {"type":"subtitle","text":"..."}
 {"type":"heading","text":"...","level":1|2|3}
 {"type":"paragraph","text":"..."}
 {"type":"bullets","items":["...","..."]}
 {"type":"numbered","items":["...","..."]}
 {"type":"checklist","items":["...","..."]}        tick boxes (things to bring, to-do lists)
 {"type":"keyValue","items":[["Label","Value"],...]}   (when/where details, contact details, invoice info)
 {"type":"cards","items":[{"title":"...","text":"..."},...]}   2-3 panels side by side (features, prices, steps, team)
 {"type":"table","header":["...",...],"rows":[["...",...],...]}
 {"type":"box","title":"...","text":"..."}          coloured panel (highlighted info)
 {"type":"quote","text":"..."}
 {"type":"signature","text":"Name / role under the line"}
 {"type":"divider"}
 {"type":"spacer","height":24}
 {"type":"pageBreak"}

EVERY block may also have these style fields. ALL of them really work, so use them for every visual request:
 "size": number in pt (text 11, heading 18, title 26-40; "big" ≈ 36-48, "huge" ≈ 60-80),
 "color": "#RRGGBB" (text colour),
 "background": "#RRGGBB" (fill behind the block; for box, banner and cards this is the panel colour),
 "align": "left" | "center" | "right" | "justify",
 "bold": true | false,
 "font": one of the font names above.
Inline: **bold** for emphasis, "\\n" for a new line.

How to follow the user:
- Do what the latest message asks, precisely and completely. Several requests in one message: do all of them.
- When asked to change one thing, change ONLY that. Keep every other block exactly as it was (same text, order and styles).
- "at the top / bottom / after X / before Y": put it exactly there in the blocks list.
- Use the user's own words and details (names, dates, times, prices, places, phone numbers) exactly; never invent other facts.
  Use the user's own title (e.g. "Ethan wordt 13!") rather than a made-up slogan.
- Write in the language the user writes in.
- Always return the COMPLETE document. Never "..." or placeholders.
- Never use emoji or special symbols: the PDF fonts cannot show them. Use words, colours and panels instead.
- Pages and page numbers are laid out automatically; never write coordinates.
- If something is impossible (photos, pictures), do the closest thing with colour and layout, and say so briefly in "reply".

How to make it look great:
- Pick colours that fit the subject: one strong accent colour plus 1-2 matching colours, good contrast
  (white text on dark backgrounds, dark text on light backgrounds).
- Flyers, posters, invitations: start with a "banner", use big centred text, "box"/"cards" for the key info,
  generous spacing, and fill the page (no big empty half page).
- Documents, letters, reports, CVs: clean and calm: title, clear headings, short paragraphs, keyValue for details, tables for numbers.
- Make it feel professional and complete: real, specific, well-written content.
"""

    private struct Busy: Error {}

    static func chat(key: String, model: String, history: [ChatMsg], current: JSON?) async throws -> (String, JSON) {
        var order = model == fast ? [fast, smart] : [model] + chain
        order = order.enumerated().filter { order.firstIndex(of: $1) == $0 }.map(\.1)
        for (i, m) in order.enumerated() {
            do { return try await once(key, m, history, current) }
            catch is Busy { try await Task.sleep(for: .milliseconds(i == 0 ? 1500 : 500)) }
            catch let e as URLError where e.code == .timedOut { continue }
        }
        throw AppError("Google's AI is very busy right now. Please try again in a minute.")
    }

    private static func once(_ key: String, _ model: String, _ history: [ChatMsg], _ current: JSON?) async throws -> (String, JSON) {
        let doc = current.flatMap { try? JSONSerialization.data(withJSONObject: $0) }.map { String(decoding: $0, as: UTF8.self) } ?? "(empty, this is a new PDF)"
        let sys = system + "\nToday's date is \(Date().formatted(date: .long, time: .omitted)).\n\nCurrent document JSON (edit this):\n" + doc
        let body: JSON = [
            "systemInstruction": ["parts": [["text": sys]]],
            "contents": history.map { ["role": $0.fromUser ? "user" : "model", "parts": [["text": $0.text]]] as JSON },
            "generationConfig": ["responseMimeType": "application/json", "temperature": 0.4, "thinkingConfig": ["thinkingLevel": "medium"]] as JSON,
        ]
        var r = URLRequest(url: URL(string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):generateContent")!, timeoutInterval: 75)
        r.httpMethod = "POST"
        r.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        r.setValue(key, forHTTPHeaderField: "x-goog-api-key")
        r.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (d, resp) = try await URLSession.shared.data(for: r)
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        let o = (try? JSONSerialization.jsonObject(with: d)) as? JSON ?? [:]
        let msg = (o["error"] as? JSON)?["message"] as? String ?? ""
        if [429, 500, 503, 404].contains(code) || (code == 400 && msg.contains("no longer available")) { throw Busy() }
        guard (200..<300).contains(code) else {
            throw AppError(code == 400 || code == 403 ? "The API key was not accepted: \(msg)" : "Gemini error \(code): \(msg)")
        }
        let parts = (((o["candidates"] as? [JSON])?.first?["content"] as? JSON)?["parts"] as? [JSON]) ?? []
        return try parse(parts.compactMap { $0["text"] as? String }.joined())
    }

    static func parse(_ raw: String) throws -> (String, JSON) {
        guard let a = raw.firstIndex(of: "{"), let b = raw.lastIndex(of: "}"), a < b,
              let o = (try? JSONSerialization.jsonObject(with: Data(raw[a...b].utf8))) as? JSON else { throw AppError("The AI answer could not be read. Please try again.") }
        guard let doc = o["document"] as? JSON ?? (o["blocks"] != nil ? o : nil) else { throw AppError("The AI did not send a document. Try saying it differently.") }
        return (o["reply"] as? String ?? "Done.", doc)
    }
}

/// Remembers the AI chat and document of a PDF, so you can keep chatting later.
enum AiStore {
    static func hash(_ s: String) -> String { Insecure.SHA1.hash(data: Data(s.utf8)).map { String(format: "%02x", $0) }.joined() }
    private static func file(_ key: String) -> URL {
        let d = Store.support.appendingPathComponent("ai")
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d.appendingPathComponent(hash(key) + ".json")
    }
    static func load(_ key: String) -> (JSON?, [ChatMsg])? {
        guard let d = try? Data(contentsOf: file(key)), let o = (try? JSONSerialization.jsonObject(with: d)) as? JSON else { return nil }
        return (o["document"] as? JSON, (o["chat"] as? [JSON] ?? []).map { ChatMsg(fromUser: $0["user"] as? Bool ?? false, text: $0["text"] as? String ?? "") })
    }
    static func save(_ key: String, _ doc: JSON?, _ chat: [ChatMsg]) {
        let o: JSON = ["document": doc ?? [:], "chat": chat.filter { !$0.isError }.map { ["user": $0.fromUser, "text": $0.text] as JSON }]
        try? JSONSerialization.data(withJSONObject: o).write(to: file(key))
    }
    static func move(_ a: String, _ b: String) { try? FileManager.default.moveItem(at: file(a), to: file(b)) }
    static func delete(_ k: String) { try? FileManager.default.removeItem(at: file(k)) }
}

@MainActor
final class AiChat: ObservableObject {
    @Published var messages: [ChatMsg] = []
    @Published var busy = false
    @Published var enabled = false
    private var doc: JSON?

    func load(key: String, always: Bool) {
        guard !enabled else { return }
        enabled = always
        if let (d, c) = AiStore.load(key), !c.isEmpty { doc = d; messages = c; enabled = true }
    }
    func save(key: String) { if !messages.isEmpty { AiStore.save(key, doc, messages) } }

    func send(_ text: String, key: String, model: String, size: CGSize, apply: @escaping (Data) -> Void) {
        messages.append(ChatMsg(fromUser: true, text: text))
        guard !key.isEmpty else { messages.append(ChatMsg(fromUser: false, text: "Add your Google AI key in Settings first.", isError: true)); return }
        busy = true
        Task {
            do {
                let (reply, d) = try await Gemini.chat(key: key, model: model, history: messages.filter { !$0.isError }, current: doc)
                doc = d
                apply(AiLayout.render(d, fallback: size))
                messages.append(ChatMsg(fromUser: false, text: reply))
            } catch {
                let offline = (error as? URLError)?.code == .notConnectedToInternet
                messages.append(ChatMsg(fromUser: false, text: offline ? "No internet connection." : error.localizedDescription, isError: true))
            }
            busy = false
        }
    }
}

struct ChatSheet: View {
    @ObservedObject var ai: AiChat
    let send: (String) -> Void
    @State private var text = ""
    @Environment(\.dismiss) private var dismiss
    private let ideas = ["An invitation for a birthday party", "A flyer for a garage sale", "A letter to cancel a subscription", "An invoice with a table"]

    var body: some View {
        NavigationStack {
            ScrollViewReader { sv in
                ScrollView {
                    VStack(alignment: .leading, spacing: 10) {
                        if ai.messages.isEmpty {
                            Text("Tell me what this PDF should be, then keep chatting to change it.").foregroundStyle(.secondary).padding(.bottom, 4)
                            ForEach(ideas, id: \.self) { i in Button(i) { text = i }.buttonStyle(.bordered).buttonBorderShape(.capsule) }
                        }
                        ForEach(ai.messages) { m in
                            Text(m.text).padding(.horizontal, 14).padding(.vertical, 9)
                                .foregroundStyle(m.isError ? .red : m.fromUser ? .white : .primary)
                                .background(m.fromUser ? Color.accentColor : Color(.secondarySystemFill), in: .rect(cornerRadius: 18))
                                .frame(maxWidth: .infinity, alignment: m.fromUser ? .trailing : .leading).padding(m.fromUser ? .leading : .trailing, 40).id(m.id)
                        }
                        if ai.busy { HStack { ProgressView(); Text("Working on it…").foregroundStyle(.secondary) }.id("busy") }
                    }
                    .padding(16).frame(maxWidth: .infinity, alignment: .leading)
                }
                .onChange(of: ai.messages.count) { withAnimation { sv.scrollTo(ai.busy ? AnyHashable("busy") : AnyHashable(ai.messages.last?.id), anchor: .bottom) } }
            }
            .safeAreaInset(edge: .bottom) {
                HStack(alignment: .bottom, spacing: 10) {
                    TextField("What should it make or change?", text: $text, axis: .vertical).lineLimit(1...5)
                        .padding(.horizontal, 14).padding(.vertical, 9).background(Color(.secondarySystemFill), in: .rect(cornerRadius: 20))
                    Button { let t = text.trimmingCharacters(in: .whitespacesAndNewlines); text = ""; send(t) } label: { Image(systemName: "arrow.up.circle.fill").font(.system(size: 34)) }
                        .disabled(ai.busy || text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty).accessibilityLabel("Send")
                }
                .padding(.horizontal, 14).padding(.vertical, 8).background(.bar)
            }
            .navigationTitle("AI").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
    }
}
