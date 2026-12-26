#if DEBUG
import SwiftUI

/// Example PDFs for the automatic screen tests (`-demo YES`); not part of the app people install.
enum Demo {
    static var on: Bool { UserDefaults.standard.bool(forKey: "demo") }
    static var dark: Bool { UserDefaults.standard.bool(forKey: "dark") }

    static func fill() {
        let fm = FileManager.default, root = Store.documents
        for f in (try? fm.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? [] { try? fm.removeItem(at: f) }
        for d in ["School", "Invoices"] { try? fm.createDirectory(at: root.appendingPathComponent(d), withIntermediateDirectories: true) }
        func put(_ n: String, _ s: JSON) { try? AiLayout.render(s).write(to: root.appendingPathComponent(n + ".pdf")) }
        let para = "The lamp had burned on the cliff for a hundred years. Every evening Mara climbed the stairs with a can of oil, and every morning she came down again to write the weather in the big book. That night the storm was different, and the sea sounded like it was knocking on the door."
        var b: [JSON] = []
        for (i, t) in ["The Lamp", "The Storm", "A Boat", "The Letter", "Morning"].enumerated() {
            if i > 0 { b.append(["type": "pageBreak"]) }
            b.append(["type": "heading", "text": "Chapter \(i + 1): \(t)", "size": 22])
            b += (0..<5).map { _ in ["type": "paragraph", "text": para, "size": 13] }
        }
        put("The Lighthouse", ["font": "SERIF", "accentColor": "#1B1464", "pageNumbers": true, "blocks": b])
        put("Garden Party", ["fitOnePage": true, "accentColor": "#2E7D32", "blocks": [
            ["type": "banner", "text": "Garden Party", "subtitle": "Saturday 12 June, 15:00"], ["type": "paragraph", "text": "Bring your friends, some food and good shoes.", "size": 20, "align": "center"],
            ["type": "cards", "items": [["title": "Music", "text": "Live from four"], ["title": "Food", "text": "Everyone brings a dish"], ["title": "Games", "text": "For all ages"]]],
            ["type": "checklist", "items": ["A chair", "A drink", "Something sweet"], "size": 16]] as [JSON]])
        put("Wings part 2", ["accentColor": "#E2553F", "blocks": [["type": "title", "text": "Wings", "size": 48], ["type": "subtitle", "text": "Part 2"]] as [JSON]])
        put("Invoices/Invoice 104", ["accentColor": "#4338CA", "blocks": [["type": "title", "text": "Invoice"],
            ["type": "table", "header": ["Item", "Price"], "rows": [["Paint", "24.00"], ["Work", "180.00"]]]] as [JSON]])
    }
}
#endif
