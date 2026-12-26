import UIKit

/// Lays out an AI document (flowing blocks) into real PDF pages.
enum AiLayout {
    static func render(_ spec: JSON, fallback: CGSize = PageSize.a4.size) -> Data {
        var (data, pages) = once(spec, fallback)
        // Flyers and cards: shrink everything a little until it fits on one page
        let breaks = (spec["blocks"] as? [JSON] ?? []).contains { $0["type"] as? String == "pageBreak" }
        guard spec["fitOnePage"] as? Bool == true, !breaks else { return data }
        var f: CGFloat = 1
        while pages > 1, f > 0.45 { f *= 0.88; (data, pages) = once(scaled(spec, f), fallback) }
        return data
    }

    private static func once(_ spec: JSON, _ fallback: CGSize) -> (Data, Int) {
        // The first pass counts the pages, for "3 / 8" at the bottom
        let size = PageSize(rawValue: spec["pageSize"] as? String ?? "")?.size ?? fallback
        var n = 0
        _ = PdfMaker.render(size) { c in let w = Writer(c, size, spec, total: 0); w.run(); n = w.pages }
        return (PdfMaker.render(size) { c in Writer(c, size, spec, total: n).run() }, n)
    }

    private static func scaled(_ spec: JSON, _ f: CGFloat) -> JSON {
        var o = spec
        let base = num(o["baseSize"]) ?? 11
        o["baseSize"] = base * f
        o["blocks"] = (o["blocks"] as? [JSON] ?? []).map { b -> JSON in
            var b = b
            let def: CGFloat
            switch b["type"] as? String {
            case "title": def = 26
            case "subtitle": def = 14
            case "banner": def = 34
            case "quote": def = 12
            case "box": def = base + 0.5
            case "table": def = 10
            case "heading": def = [1: 18, 2: 14.5][Int(num(b["level"]) ?? 1)] ?? 12.5
            default: def = base
            }
            b["size"] = (num(b["size"]) ?? def) * f
            if let h = num(b["height"]) { b["height"] = h * f * f }
            return b
        }
        return o
    }

    static func num(_ v: Any?) -> CGFloat? { (v as? NSNumber).map { CGFloat($0.doubleValue) } ?? (v as? String).flatMap(Double.init).map { CGFloat($0) } }
    static func str(_ v: Any?) -> String { v as? String ?? (v as? NSNumber)?.stringValue ?? "" }
    static func hex(_ v: Any?) -> Int? {
        guard let s = v as? String, !s.isEmpty else { return nil }
        return Int(s.replacingOccurrences(of: "#", with: ""), radix: 16).map { $0 & 0xFFFFFF }
    }

    private struct Word { let text: String; let bold: Bool }

    private final class Writer {
        let c: UIGraphicsPDFRendererContext, size: CGSize, spec: JSON, total: Int
        let margin: CGFloat, accent: Int, textColor: Int, pageColor: Int, base: CGFloat, docFont: PdfFont
        var font: PdfFont, pages = 0, y: CGFloat = 0
        var width: CGFloat { size.width - 2 * margin }
        var g: CGContext { c.cgContext }

        init(_ c: UIGraphicsPDFRendererContext, _ size: CGSize, _ spec: JSON, total: Int) {
            self.c = c; self.size = size; self.spec = spec; self.total = total
            margin = switch spec["margins"] as? String { case "narrow": 32; case "wide": 80; default: size.width < 450 ? 40 : 56 }
            accent = hex(spec["accentColor"]) ?? 0xC62828
            textColor = hex(spec["textColor"]) ?? 0x222222
            pageColor = hex(spec["pageColor"]) ?? 0xFFFFFF
            base = min(24, max(7, num(spec["baseSize"]) ?? 11))
            docFont = PdfFont(rawValue: spec["font"] as? String ?? "") ?? .sans
            font = docFont
        }

        func run() {
            for b in spec["blocks"] as? [JSON] ?? [] {
                font = PdfFont(rawValue: b["font"] as? String ?? "") ?? docFont
                block(b)
            }
            if pages == 0 { newPage() }
        }

        func newPage() {
            c.beginPage(); pages += 1; y = margin
            if pageColor != 0xFFFFFF { fill(CGRect(origin: .zero, size: size), pageColor) }
            let a = docFont.attributes(9, bold: false, color: UIColor(rgb: dark(pageColor) ? 0xBBBBBB : 0x777777))
            func small(_ s: String, _ x: CGFloat, _ yy: CGFloat) { (s.replacingOccurrences(of: "\n", with: " ") as NSString).draw(at: CGPoint(x: x, y: yy), withAttributes: a) }
            let head = str(spec["header"]), foot = str(spec["footer"])
            if !head.isEmpty { small(head, margin, margin / 2 - 6) }
            if !foot.isEmpty { small(foot, margin, size.height - margin / 2 - 6) }
            if spec["pageNumbers"] as? Bool == true {
                let l = "\(pages) / \(max(total, pages))", w = (l as NSString).size(withAttributes: a).width
                small(l, foot.isEmpty ? (size.width - w) / 2 : size.width - margin - w, size.height - margin / 2 - 6)
            }
        }
        func ensure(_ h: CGFloat) { if pages == 0 || y + h > size.height - margin { newPage() } }

        func fill(_ r: CGRect, _ col: Int, radius: CGFloat = 0) {
            UIColor(rgb: col).setFill()
            if radius > 0 { UIBezierPath(roundedRect: r, cornerRadius: min(radius, r.height / 2)).fill() } else { g.fill(r) }
        }
        func line(_ a: CGPoint, _ b: CGPoint, _ col: Int, _ w: CGFloat) {
            g.setStrokeColor(UIColor(rgb: col).cgColor); g.setLineWidth(w); g.move(to: a); g.addLine(to: b); g.strokePath()
        }
        func dark(_ c: Int) -> Bool { Double(c >> 16 & 255) * 0.299 + Double(c >> 8 & 255) * 0.587 + Double(c & 255) * 0.114 < 150 }
        func tint(_ c: Int, _ t: Double) -> Int {
            func m(_ v: Int) -> Int { v + Int(Double(255 - v) * t) }
            return m(c >> 16 & 255) << 16 | m(c >> 8 & 255) << 8 | m(c & 255)
        }

        private var widths: [String: CGFloat] = [:]
        func w(_ s: String, _ bold: Bool, _ sz: CGFloat) -> CGFloat {
            let k = "\(font.rawValue)\(bold)\(sz)|\(s)"
            if let v = widths[k] { return v }
            let v = (s as NSString).size(withAttributes: [.font: font.ui(sz, bold: bold)]).width
            widths[k] = v
            return v
        }

        func wrap(_ t: String, _ sz: CGFloat, _ maxW: CGFloat, _ bold: Bool) -> [[Word]] {
            var out: [[Word]] = []
            for para in t.components(separatedBy: "\n") {
                var words: [Word] = []
                for (i, seg) in para.components(separatedBy: "**").enumerated() {
                    words += seg.split(whereSeparator: \.isWhitespace).map { Word(text: String($0), bold: bold || i % 2 == 1) }
                }
                var cur: [Word] = [], cw: CGFloat = 0
                let sp = w(" ", false, sz)
                for wd in words {
                    let ww = w(wd.text, wd.bold, sz)
                    if !cur.isEmpty, cw + sp + ww > maxW { out.append(cur); cur = []; cw = 0 }
                    cw += (cur.isEmpty ? 0 : sp) + ww
                    cur.append(wd)
                }
                out.append(cur)
            }
            return out
        }

        /// Draws one line; `top` is the top of a line box of `sz` high, with the baseline at its bottom.
        func draw(_ l: [Word], _ x: CGFloat, _ top: CGFloat, _ sz: CGFloat, _ col: Int, _ maxW: CGFloat, _ align: String, last: Bool = true) {
            guard !l.isEmpty else { return }
            let sp = w(" ", false, sz)
            let sum = l.reduce(0) { $0 + w($1.text, $1.bold, sz) } + sp * CGFloat(l.count - 1)
            var cx = align == "center" ? x + (maxW - sum) / 2 : align == "right" ? x + maxW - sum : x
            let color = UIColor(rgb: col)
            let base = top + sz
            if align == "justify", !last, l.count > 1 {
                let gap = sp + (maxW - sum) / CGFloat(l.count - 1)
                for wd in l {
                    (wd.text as NSString).draw(at: CGPoint(x: cx, y: base - font.ui(sz, bold: wd.bold).ascender), withAttributes: font.attributes(sz, bold: wd.bold, color: color))
                    cx += w(wd.text, wd.bold, sz) + gap
                }
                return
            }
            let s = NSMutableAttributedString()
            for (i, wd) in l.enumerated() {
                if i > 0 { s.append(NSAttributedString(string: " ", attributes: font.attributes(sz, bold: false, color: color))) }
                s.append(NSAttributedString(string: wd.text, attributes: font.attributes(sz, bold: wd.bold, color: color)))
            }
            let asc = l.map { font.ui(sz, bold: $0.bold).ascender }.max() ?? sz
            s.draw(at: CGPoint(x: cx, y: base - asc))
        }

        func text(_ t: String, _ sz: CGFloat, _ col: Int, bold: Bool = false, align: String = "left", x: CGFloat? = nil, maxW: CGFloat? = nil,
                  leading: CGFloat = 1.4, after: CGFloat? = nil, bg: Int? = nil) {
            let x = x ?? margin, maxW = maxW ?? width
            let lines = wrap(t, sz, maxW, bold)
            for (i, l) in lines.enumerated() {
                ensure(sz * leading)
                if let bg {
                    let up: CGFloat = i == 0 ? 4 : 0, down: CGFloat = i == lines.count - 1 ? 4 : 0
                    fill(CGRect(x: x - 8, y: y - up, width: maxW + 16, height: sz * leading + up + down), bg)
                }
                draw(l, x, y, sz, col, maxW, align, last: i == lines.count - 1)
                y += sz * leading
            }
            y += after ?? sz * 0.6
        }

        func block(_ b: JSON) {
            let sizeO = num(b["size"]).flatMap { $0 > 0 ? min(160, max(5, $0)) : nil }
            let colO = hex(b["color"]), bg = hex(b["background"])
            let alignO = (b["align"] as? String).flatMap { ["left", "center", "right", "justify"].contains($0) ? $0 : nil }
            let boldO = b["bold"] as? Bool
            let t = str(b["text"])
            let items = b["items"] as? [Any] ?? []
            let soft = dark(pageColor) ? 0xBBBBBB : 0x666666
            switch b["type"] as? String {
            case "title":
                let sz = sizeO ?? 26, al = alignO ?? "left"
                ensure(sz * 2.5)
                if bg != nil { y += 6 }
                text(t, sz, colO ?? accent, bold: boldO ?? true, align: al, leading: 1.2, after: 6, bg: bg)
                let bx = al == "center" ? size.width / 2 - 30 : al == "right" ? size.width - margin - 60 : margin
                if bg == nil { fill(CGRect(x: bx, y: y, width: 60, height: 3), colO ?? accent) }
                y += 18
            case "subtitle": text(t, sizeO ?? 14, colO ?? soft, bold: boldO ?? false, align: alignO ?? "left", after: 14, bg: bg)
            case "heading":
                let lvl = min(3, max(1, Int(num(b["level"]) ?? 1)))
                let sz = sizeO ?? [18, 14.5, 12.5][lvl - 1]
                if pages > 0, y > margin { y += lvl == 1 ? 10 : 6 }
                ensure(sz * 3.5)
                text(t, sz, colO ?? (lvl == 1 ? accent : textColor), bold: boldO ?? true, align: alignO ?? "left", leading: 1.25, after: 6, bg: bg)
            case "keyValue":
                let sz = sizeO ?? base
                let pairs: [(String, String)] = items.compactMap {
                    if let a = $0 as? [Any] { return (str(a.first), a.count > 1 ? str(a[1]) : "") }
                    if let o = $0 as? JSON { return (str(o["label"] ?? o["key"]), str(o["value"])) }
                    return nil
                }
                let lw = min(width * 0.4, pairs.map { w($0.0, true, sz) }.max() ?? 0) + 14
                for (k, v) in pairs {
                    ensure(sz * 1.4)
                    let y0 = y, p0 = pages
                    if let l = wrap(k, sz, lw - 10, true).first { draw(l, margin, y0, sz, colO ?? accent, lw - 10, "left") }
                    text(v, sz, colO ?? textColor, x: margin + lw, maxW: width - lw, after: 2)
                    if pages == p0 { y = max(y, y0 + sz * 1.4) }
                }
                y += 8
            case "bullets", "numbered":
                let sz = sizeO ?? base
                for (i, it) in items.enumerated() {
                    ensure(sz * 1.4)
                    let mark = b["type"] as? String == "bullets" ? "•" : "\(i + 1)."
                    draw([Word(text: mark, bold: true)], margin + 4, y, sz, accent, 20, "left")
                    text(str(it), sz, colO ?? textColor, bold: boldO ?? false, x: margin + 20, maxW: width - 20, after: 3)
                }
                y += 6
            case "checklist":
                let sz = sizeO ?? base
                for it in items {
                    ensure(sz * 1.6)
                    g.setStrokeColor(UIColor(rgb: accent).cgColor); g.setLineWidth(1.2)
                    g.stroke(CGRect(x: margin + 2, y: y + sz * 0.15, width: sz * 0.9, height: sz * 0.9))
                    text(str(it), sz, colO ?? textColor, x: margin + sz * 1.8, maxW: width - sz * 1.8, after: 4)
                }
                y += 6
            case "quote":
                let sz = sizeO ?? 12
                ensure(sz * 1.4)
                let y0 = y, p0 = pages
                text(t, sz, colO ?? soft, bold: boldO ?? false, align: alignO ?? "left", x: margin + 16, maxW: width - 16, after: 0)
                if pages == p0 { fill(CGRect(x: margin, y: y0, width: 3, height: y - y0), accent) }
                y += 10
            case "box": box(b, sizeO ?? base + 0.5, colO, bg, alignO ?? "left", boldO ?? false)
            case "banner":
                let sz = sizeO ?? 34, f = bg ?? accent, fg = colO ?? (dark(f) ? 0xFFFFFF : textColor)
                let sub = str(b["subtitle"]), ssz = max(11, sz * 0.42), al = alignO ?? "center"
                let n = wrap(t, sz, width, boldO ?? true).count, m = sub.isEmpty ? 0 : wrap(sub, ssz, width, false).count
                let h = sz * 1.4 + CGFloat(n) * sz * 1.15 + (m > 0 ? 6 + CGFloat(m) * ssz * 1.35 : 0)
                let atTop = pages == 0 || y <= margin + 0.5
                ensure(h)
                let y0 = atTop ? 0 : y
                fill(CGRect(x: 0, y: y0, width: size.width, height: h), f)
                y = y0 + sz * 0.7
                text(t, sz, fg, bold: boldO ?? true, align: al, leading: 1.15, after: 0)
                if m > 0 { y += 6; text(sub, ssz, fg, align: al, leading: 1.35, after: 0) }
                y = y0 + h + 22
            case "cards": cards(items, sizeO ?? max(8, base - 0.5), colO, bg ?? tint(accent, 0.9), alignO ?? "left")
            case "signature":
                let sz = sizeO ?? base
                ensure(sz * 5); y += sz * 2.5
                line(CGPoint(x: margin, y: y), CGPoint(x: margin + min(220, width), y: y), 0x666666, 0.8); y += 4
                text(t.isEmpty ? "Signature" : t, sz * 0.9, colO ?? soft, after: 10)
            case "table": table(b)
            case "divider":
                ensure(16); y += 6
                line(CGPoint(x: margin, y: y), CGPoint(x: size.width - margin, y: y), 0xCCCCCC, 0.8); y += 10
            case "spacer": if pages == 0 { newPage() }; y += min(400, max(0, num(b["height"]) ?? 20))
            case "pageBreak": newPage()
            default: if !t.isEmpty { text(t, sizeO ?? base, colO ?? textColor, bold: boldO ?? false, align: alignO ?? "left", after: 8, bg: bg) }
            }
        }

        private func box(_ b: JSON, _ sz: CGFloat, _ col: Int?, _ bg: Int?, _ al: String, _ bold: Bool) {
            let tsz = max(sz + 1, sz * 1.15), pad = min(28, max(10, sz * 1.1)), f = bg ?? tint(accent, 0.88), bar: CGFloat = bg == nil ? 4 : 0
            let title = str(b["title"]), body = str(b["text"]), inner = width - 2 * pad - bar
            let n = title.isEmpty ? 0 : wrap(title, tsz, inner, true).count, m = body.isEmpty ? 0 : wrap(body, sz, inner, bold).count
            let h = pad * 2 + CGFloat(n) * tsz * 1.3 + (n > 0 && m > 0 ? 4 : 0) + CGFloat(m) * sz * 1.4
            ensure(min(h, size.height - 2 * margin))
            let y0 = y, p0 = pages
            fill(CGRect(x: margin, y: y, width: width, height: min(h, size.height - y)), f, radius: 8)
            if bar > 0 { fill(CGRect(x: margin, y: y + 6, width: 4, height: h - 12), accent) }
            let light = dark(f), x = margin + pad + bar
            y += pad
            if n > 0 { text(title, tsz, col ?? (light ? 0xFFFFFF : accent), bold: true, align: al, x: x, maxW: inner, leading: 1.3, after: m > 0 ? 4 : 0) }
            if m > 0 { text(body, sz, col ?? (light ? 0xFFFFFF : textColor), bold: bold, align: al, x: x, maxW: inner, after: 0) }
            y = (pages == p0 ? y0 + h : y + pad) + 10
        }

        private func cards(_ items: [Any], _ sz: CGFloat, _ col: Int?, _ f: Int, _ al: String) {
            let all = items.prefix(12).map { $0 as? JSON ?? ["text": str($0)] }
            guard !all.isEmpty else { return }
            let per = all.count == 4 ? 2 : min(3, all.count), gap: CGFloat = 10, pad: CGFloat = 10
            let cw = (width - gap * CGFloat(per - 1)) / CGFloat(per), inner = cw - 2 * pad, tsz = sz * 1.25
            for s in stride(from: 0, to: all.count, by: per) {
                let row = Array(all[s..<min(all.count, s + per)])
                let h = row.map { c -> CGFloat in
                    let t = str(c["title"]), b = str(c["text"])
                    let n = t.isEmpty ? 0 : wrap(t, tsz, inner, true).count, m = b.isEmpty ? 0 : wrap(b, sz, inner, false).count
                    return pad * 2 + CGFloat(n) * tsz * 1.3 + CGFloat(m) * sz * 1.4 + (n > 0 && m > 0 ? 4 : 0)
                }.max()!
                ensure(h)
                let y0 = y
                for (i, c) in row.enumerated() {
                    let x = margin + CGFloat(i) * (cw + gap), t = str(c["title"]), b = str(c["text"])
                    fill(CGRect(x: x, y: y0, width: cw, height: h), f, radius: 8)
                    y = y0 + pad
                    if !t.isEmpty { text(t, tsz, col ?? (dark(f) ? 0xFFFFFF : accent), bold: true, align: al, x: x + pad, maxW: inner, leading: 1.3, after: 4) }
                    if !b.isEmpty { text(b, sz, dark(f) ? 0xFFFFFF : textColor, align: al, x: x + pad, maxW: inner, after: 0) }
                }
                y = y0 + h + gap
            }
            y += 6
        }

        private func table(_ b: JSON) {
            let head = (b["header"] as? [Any])?.map(str) ?? []
            let rows = (b["rows"] as? [[Any]] ?? []).map { $0.map(str) }
            let cols = max(head.count, rows.map(\.count).max() ?? 0)
            guard cols > 0 else { return }
            let sz = num(b["size"]).map { min(20, max(6, $0)) } ?? (cols > 5 ? 9 : 10), pad: CGFloat = 6
            let want = (0..<cols).map { i in min(width * 0.6, max(40, (([head] + rows).compactMap { $0.indices.contains(i) ? w($0[i], true, sz) : nil }.max() ?? 20) + 2 * pad)) }
            let k = width / want.reduce(0, +), cw = want.map { $0 * k }
            func row(_ cells: [String], header: Bool, zebra: Bool) {
                let wr = (0..<cols).map { wrap(cells.indices.contains($0) ? cells[$0] : "", sz, cw[$0] - 2 * pad, header) }
                let h = CGFloat(wr.map(\.count).max()!) * sz * 1.35 + 2 * pad
                ensure(h)
                if header || zebra { fill(CGRect(x: margin, y: y, width: width, height: h), header ? accent : tint(accent, 0.94)) }
                var x = margin
                let col = header ? (dark(accent) ? 0xFFFFFF : 0x222222) : zebra ? 0x222222 : textColor
                for i in 0..<cols {
                    for (n, l) in wr[i].enumerated() { draw(l, x + pad, y + pad + CGFloat(n) * sz * 1.35, sz, col, cw[i] - 2 * pad, "left") }
                    x += cw[i]
                }
                line(CGPoint(x: margin, y: y + h), CGPoint(x: size.width - margin, y: y + h), 0xD9D9D9, 0.5)
                y += h
            }
            y += 4
            if !head.isEmpty { row(head, header: true, zebra: false) }
            for (i, r) in rows.enumerated() { row(r, header: false, zebra: i % 2 == 1) }
            y += 12
        }
    }
}
