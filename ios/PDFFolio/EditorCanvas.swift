import PDFKit
import SwiftUI

/// The page you edit: draws the page and your additions, and handles all touches.
final class CanvasView: UIView, UIGestureRecognizerDelegate {
    let model: EditorModel
    var onText: (EditItem, _ isNew: Bool) -> Void = { _, _ in }

    private var zoom: CGFloat = 1, offset = CGPoint.zero
    private var picture: UIImage?, pictureOf: ObjectIdentifier?, pictureScale: CGFloat = 0
    private var draft: [EditItem] = []
    private var start = CGPoint.zero, grabbed: EditItem?, resizing = false, stroke: [CGPoint] = []
    private var pinchItem: EditItem?, pinchZoom: CGFloat = 1

    init(_ m: EditorModel) {
        model = m
        super.init(frame: .zero)
        backgroundColor = .clear; contentMode = .redraw; isOpaque = false
        let tap = UITapGestureRecognizer(target: self, action: #selector(tapped))
        let twice = UITapGestureRecognizer(target: self, action: #selector(doubleTapped)); twice.numberOfTapsRequired = 2
        let pan = UIPanGestureRecognizer(target: self, action: #selector(dragged)); pan.maximumNumberOfTouches = 1
        let two = UIPanGestureRecognizer(target: self, action: #selector(scrolled)); two.minimumNumberOfTouches = 2
        let pinch = UIPinchGestureRecognizer(target: self, action: #selector(pinched))
        two.delegate = self; pinch.delegate = self
        [tap, twice, pan, two, pinch].forEach(addGestureRecognizer)
        isAccessibilityElement = true; accessibilityLabel = "Page"; accessibilityIdentifier = "canvas"
    }
    required init?(coder: NSCoder) { nil }

    func gestureRecognizer(_ g: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith o: UIGestureRecognizer) -> Bool {
        !(g is UITapGestureRecognizer || o is UITapGestureRecognizer)
    }

    // MARK: geometry

    private var size: CGSize { model.current?.page.visibleSize ?? CGSize(width: 1, height: 1) }
    private var fit: CGFloat { max(0.01, min((bounds.width - 24) / size.width, (bounds.height - 24) / size.height)) }
    private var scale: CGFloat { fit * zoom }
    private var origin: CGPoint { CGPoint(x: (bounds.width - size.width * scale) / 2 + offset.x, y: (bounds.height - size.height * scale) / 2 + offset.y) }
    private func toPage(_ p: CGPoint) -> CGPoint { CGPoint(x: (p.x - origin.x) / scale, y: (p.y - origin.y) / scale) }

    private func clamp() {
        let mx = max(0, (size.width * scale - bounds.width) / 2 + 24), my = max(0, (size.height * scale - bounds.height) / 2 + 24)
        offset.x = zoom <= 1 ? 0 : min(mx, max(-mx, offset.x)); offset.y = zoom <= 1 ? 0 : min(my, max(-my, offset.y))
    }
    func resetZoom() { zoom = 1; offset = .zero; setNeedsDisplay() }

    // MARK: drawing

    override func draw(_ r: CGRect) {
        guard let c = UIGraphicsGetCurrentContext(), let ref = model.current else { return }
        let page = CGRect(origin: origin, size: CGSize(width: size.width * scale, height: size.height * scale))
        c.saveGState()
        c.setShadow(offset: CGSize(width: 0, height: 1), blur: 8, color: UIColor.black.withAlphaComponent(0.18).cgColor)
        c.setFillColor(UIColor.white.cgColor); c.fill(page)
        c.restoreGState()
        let want = min(6, max(2, fit * contentScaleFactor * min(zoom, 3)))
        if pictureOf != ObjectIdentifier(ref.page) || pictureScale < want * 0.8 {
            picture = render(ref.page, want); pictureOf = ObjectIdentifier(ref.page); pictureScale = want
        }
        picture?.draw(in: page)
        c.saveGState()
        c.clip(to: page)
        c.translateBy(x: page.minX, y: page.minY); c.scaleBy(x: scale, y: scale)
        let mine = model.items.filter { $0.page == ref.id }
        mine.forEach { $0.drawCover(c) }
        (mine + draft).forEach { $0.draw(c) }
        let tint = UIColor(Color.brand).resolvedColor(with: traitCollection).cgColor
        if model.tool == .editText {
            c.setFillColor(UIColor(Color.brand).resolvedColor(with: traitCollection).withAlphaComponent(0.08).cgColor)
            model.lines(ref.page).forEach { c.fill($0.rect) }
        }
        if let s = model.selectedItem {
            let b = s.bounds.insetBy(dx: -3 / scale, dy: -3 / scale)
            c.setStrokeColor(tint); c.setLineWidth(1.5 / scale); c.stroke(b)
            let h = 7 / scale
            c.setFillColor(UIColor.white.cgColor)
            c.addEllipse(in: CGRect(x: b.maxX - h, y: b.maxY - h, width: h * 2, height: h * 2)); c.drawPath(using: .fillStroke)
        }
        c.setStrokeColor(UIColor.systemPink.cgColor); c.setLineWidth(1 / scale)
        for g in model.guides {
            c.move(to: g.vertical ? CGPoint(x: g.at, y: 0) : CGPoint(x: 0, y: g.at))
            c.addLine(to: g.vertical ? CGPoint(x: g.at, y: size.height) : CGPoint(x: size.width, y: g.at)); c.strokePath()
        }
        c.restoreGState()
    }

    private func render(_ p: PDFPage, _ s: CGFloat) -> UIImage {
        let f = UIGraphicsImageRendererFormat(); f.scale = s; f.opaque = true
        return UIGraphicsImageRenderer(size: p.visibleSize, format: f).image { c in
            UIColor.white.setFill(); c.fill(CGRect(origin: .zero, size: p.visibleSize))
            let h = p.visibleSize.height
            c.cgContext.translateBy(x: 0, y: h); c.cgContext.scaleBy(x: 1, y: -1)
            p.draw(with: .cropBox, to: c.cgContext)
        }
    }

    /// The colour of the paper around a line of text, so changed text blends in.
    private func paper(_ r: CGRect) -> Int {
        guard let cg = picture?.cgImage else { return 0xFFFFFF }
        let x = Int((r.minX - 2) * pictureScale), y = Int(r.midY * pictureScale)
        guard x >= 0, y >= 0, let px = cg.cropping(to: CGRect(x: x, y: y, width: 1, height: 1)) else { return 0xFFFFFF }
        var d = [UInt8](repeating: 255, count: 4)
        CGContext(data: &d, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)?
            .draw(px, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        return Int(d[0]) << 16 | Int(d[1]) << 8 | Int(d[2])
    }

    // MARK: touches

    @objc private func tapped(_ g: UITapGestureRecognizer) {
        guard let ref = model.current else { return }
        let p = toPage(g.location(in: self)), slop = 10 / scale
        switch model.tool {
        case .text:
            onText(EditItem(page: ref.id, kind: .text, rect: CGRect(origin: CGPoint(x: p.x, y: p.y - 10), size: .zero), color: model.color), true)
        case .editText:
            if let i = model.hit(p, slop: 2), i.kind == .text { onText(i, false); return }
            let near = model.lines(ref.page).filter { $0.rect.insetBy(dx: -slop, dy: -slop).contains(p) }
            guard let l = near.min(by: { abs($0.rect.midY - p.y) < abs($1.rect.midY - p.y) }) else { return }
            var i = EditItem(page: ref.id, kind: .text, rect: l.rect, color: l.color, text: l.text, size: (l.size * 10).rounded() / 10, font: l.closestFont, bold: l.bold)
            // Same width and baseline as the original
            let w = i.string.size().width
            if w > 0 { i.size *= min(1.15, max(0.85, l.rect.width / w)) }
            i.rect.origin.y = l.rect.midY - i.string.size().height / 2
            i.cover = l.rect.insetBy(dx: -1, dy: -0.5); i.coverColor = paper(l.rect)
            onText(i, true)
        default:
            model.selected = model.hit(p, slop: slop)?.id
            if model.selected != nil, model.tool != .select { let s = model.selected; model.tool = .select; model.selected = s }
        }
        setNeedsDisplay()
    }

    @objc private func doubleTapped(_ g: UITapGestureRecognizer) {
        let at = g.location(in: self), p = toPage(at)
        if let i = model.hit(p, slop: 4), i.kind == .text { onText(i, false); return }
        if zoom > 1 { resetZoom(); return }
        zoom = 2.5; offset = .zero
        let o = origin
        offset = CGPoint(x: at.x - (o.x + p.x * scale), y: at.y - (o.y + p.y * scale))
        clamp(); setNeedsDisplay()
    }

    @objc private func dragged(_ g: UIPanGestureRecognizer) {
        guard let ref = model.current else { return }
        let here = g.location(in: self), p = toPage(here), t = g.translation(in: self)
        switch g.state {
        case .began:
            start = toPage(CGPoint(x: here.x - t.x, y: here.y - t.y)); stroke = [start]; grabbed = nil; resizing = false
            if model.tool == .select {
                if let s = model.selectedItem, hypot(s.bounds.maxX - start.x, s.bounds.maxY - start.y) < 24 / scale { grabbed = s; resizing = true }
                else if let s = model.selectedItem, s.bounds.insetBy(dx: -12 / scale, dy: -12 / scale).contains(start) { grabbed = s }
                else if let h = model.hit(start, slop: 8 / scale) { grabbed = h; model.selected = h.id }
                if grabbed != nil { model.snapshot() }
            }
            fallthrough
        case .changed:
            let d = CGPoint(x: p.x - start.x, y: p.y - start.y)
            switch model.tool {
            case .select:
                if let i = grabbed {
                    if resizing { model.update(resized(i, d, p)) } else { model.update(model.snap(i.moved(d.x, d.y), distance: 6 / scale)) }
                } else { offset.x += t.x; offset.y += t.y; g.setTranslation(.zero, in: self); clamp() }
            case .pen:
                if let l = stroke.last, hypot(l.x - p.x, l.y - p.y) > 0.8 / scale { stroke.append(p) }
                draft = [EditItem(page: ref.id, kind: .ink, color: model.color, points: stroke, width: model.width)]
            case .highlight, .underline, .strike: draft = model.marks(from: start, to: p)
            case .shape:
                draft = [EditItem(page: ref.id, kind: .shape, color: model.color, points: [start, p], width: model.width, shape: model.shape, fill: model.filled ? lighter(model.color) : nil)]
            case .erase:
                draft = [EditItem(page: ref.id, kind: .box, rect: CGRect(x: min(start.x, p.x), y: min(start.y, p.y), width: abs(d.x), height: abs(d.y)), color: 0xFFFFFF)]
            default: break
            }
        default:
            let done = draft; draft = []; grabbed = nil; model.guides = []
            if g.state == .ended, let f = done.first, f.kind != .ink || f.points.count > 1, f.kind != .box || f.rect.width > 1 { model.add(done) }
        }
        setNeedsDisplay()
    }

    private func resized(_ i: EditItem, _ d: CGPoint, _ p: CGPoint) -> EditItem {
        let b = i.bounds
        if i.kind == .shape || i.kind == .box { // free shape
            let fx = max(0.05, (b.width + d.x) / max(1, b.width)), fy = max(0.05, (b.height + d.y) / max(1, b.height))
            var o = i
            o.rect = CGRect(x: i.rect.minX, y: i.rect.minY, width: max(2, i.rect.width * fx), height: max(1, i.rect.height * fy))
            o.points = i.points.map { CGPoint(x: b.minX + ($0.x - b.minX) * fx, y: b.minY + ($0.y - b.minY) * fy) }
            return o
        }
        let f = max(0.1, hypot(p.x - b.minX, p.y - b.minY) / max(1, hypot(b.width, b.height)))
        return i.scaled(f, around: b.origin)
    }

    @objc private func scrolled(_ g: UIPanGestureRecognizer) {
        guard pinchItem == nil else { return }
        let t = g.translation(in: self); g.setTranslation(.zero, in: self)
        offset.x += t.x; offset.y += t.y; clamp(); setNeedsDisplay()
    }

    @objc private func pinched(_ g: UIPinchGestureRecognizer) {
        switch g.state {
        case .began:
            pinchItem = model.selectedItem; pinchZoom = zoom
            if pinchItem != nil { model.snapshot() }
        case .changed:
            if let i = pinchItem { model.update(i.scaled(g.scale, around: CGPoint(x: i.bounds.midX, y: i.bounds.midY))) }
            else {
                let at = g.location(in: self), p = toPage(at)
                zoom = min(6, max(1, pinchZoom * g.scale))
                let o = origin
                offset.x += at.x - (o.x + p.x * scale); offset.y += at.y - (o.y + p.y * scale)
                clamp()
            }
        default: pinchItem = nil
        }
        setNeedsDisplay()
    }

    private func lighter(_ c: Int) -> Int {
        func m(_ v: Int) -> Int { v + (255 - v) * 3 / 4 }
        return m(c >> 16 & 255) << 16 | m(c >> 8 & 255) << 8 | m(c & 255)
    }
}

struct EditorCanvas: UIViewRepresentable {
    @ObservedObject var model: EditorModel
    let onText: (EditItem, Bool) -> Void
    final class Box { var page: UUID? }
    func makeCoordinator() -> Box { Box() }
    func makeUIView(context: Context) -> CanvasView { CanvasView(model) }
    func updateUIView(_ v: CanvasView, context: Context) {
        v.onText = onText
        if context.coordinator.page != model.current?.id { context.coordinator.page = model.current?.id; v.resetZoom() }
        v.setNeedsDisplay()
    }
}
