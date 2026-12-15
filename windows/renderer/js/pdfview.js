// pdf.js wrapper: open, render pages (canvas + selectable text layer), thumbnails, text for search.
import * as pdfjsLib from '../vendor/pdf.min.mjs';

pdfjsLib.GlobalWorkerOptions.workerSrc = new URL('../vendor/pdf.worker.min.mjs', import.meta.url).href;
const CMAPS = new URL('../vendor/cmaps/', import.meta.url).href;
const FONTS = new URL('../vendor/standard_fonts/', import.meta.url).href;

export async function openPdf(bytes) {
  const task = pdfjsLib.getDocument({ data: bytes, cMapUrl: CMAPS, cMapPacked: true, standardFontDataUrl: FONTS, isEvalSupported: false, enableXfa: false });
  const doc = await task.promise;
  return new ViewDoc(doc);
}

export class ViewDoc {
  constructor(doc) {
    this.doc = doc;
    this.pageCount = doc.numPages;
    this.pages = new Map();
    this.sizes = [];
    this.textCache = new Map();
  }
  async init() {
    // page sizes (as displayed, points)
    const n = this.pageCount;
    for (let i = 0; i < n; i++) {
      if (i < 400 || n < 800) {
        const p = await this.page(i);
        const v = p.getViewport({ scale: 1 });
        this.sizes.push({ width: v.width, height: v.height });
      } else this.sizes.push(this.sizes[this.sizes.length - 1]);
    }
    return this;
  }
  async page(i) {
    if (!this.pages.has(i)) this.pages.set(i, this.doc.getPage(i + 1));
    return this.pages.get(i);
  }
  /** Renders page i into a canvas at a CSS scale. Returns { canvas, viewport }. */
  async render(i, scale, canvas, { background } = {}) {
    const p = await this.page(i);
    const viewport = p.getViewport({ scale });
    let dpr = window.devicePixelRatio || 1;
    const maxPx = 16e6;
    if (viewport.width * viewport.height * dpr * dpr > maxPx) dpr = Math.sqrt(maxPx / (viewport.width * viewport.height));
    canvas = canvas || document.createElement('canvas');
    const w = Math.floor(viewport.width * dpr), hgt = Math.floor(viewport.height * dpr);
    // render into a fresh canvas first, then swap, so the old picture stays until the new one is ready
    const tmp = document.createElement('canvas');
    tmp.width = w; tmp.height = hgt;
    const ctx = tmp.getContext('2d', { alpha: false });
    ctx.fillStyle = background || '#fff'; ctx.fillRect(0, 0, w, hgt);
    if (canvas.__task) { try { canvas.__task.cancel(); } catch {} }
    const task = p.render({ canvasContext: ctx, viewport, transform: dpr !== 1 ? [dpr, 0, 0, dpr, 0, 0] : null, background: background || 'white' });
    canvas.__task = task;
    try { await task.promise; } catch (e) { if (e && e.name === 'RenderingCancelledException') return null; throw e; }
    canvas.__task = null;
    canvas.width = w; canvas.height = hgt;
    canvas.getContext('2d').drawImage(tmp, 0, 0);
    canvas.style.width = viewport.width + 'px'; canvas.style.height = viewport.height + 'px';
    return { canvas, viewport };
  }
  async textLayer(i, container, scale) {
    const p = await this.page(i);
    const viewport = p.getViewport({ scale });
    container.replaceChildren();
    container.parentElement && container.parentElement.style.setProperty('--scale-factor', scale);
    const tl = new pdfjsLib.TextLayer({ textContentSource: p.streamTextContent({ includeMarkedContent: false }), container, viewport });
    await tl.render();
    return tl;
  }
  async thumbnail(i, width) {
    const p = await this.page(i);
    const v1 = p.getViewport({ scale: 1 });
    const scale = width / v1.width;
    const viewport = p.getViewport({ scale });
    const c = document.createElement('canvas');
    c.width = Math.round(viewport.width); c.height = Math.round(viewport.height);
    const ctx = c.getContext('2d');
    ctx.fillStyle = '#fff'; ctx.fillRect(0, 0, c.width, c.height);
    await p.render({ canvasContext: ctx, viewport }).promise;
    return c;
  }
  /** Text items of a page with their boxes in display points (for search and highlights). */
  async textItems(i) {
    if (this.textCache.has(i)) return this.textCache.get(i);
    const p = await this.page(i);
    const v = p.getViewport({ scale: 1 });
    const tc = await p.getTextContent();
    const items = [];
    for (const it of tc.items) {
      if (!it.str) continue;
      const tx = pdfjsLib.Util.transform(v.transform, it.transform);
      const fh = Math.hypot(tx[2], tx[3]);
      const angle = Math.atan2(tx[1], tx[0]);
      const w = it.width * v.scale;
      items.push({ str: it.str, x: tx[4], y: tx[5] - fh, w: Math.abs(Math.cos(angle)) > 0.9 ? w : fh, h: fh, eol: it.hasEOL });
    }
    const text = items.map((x) => x.str + (x.eol ? '\n' : '')).join('');
    const r = { items, text };
    this.textCache.set(i, r);
    return r;
  }
  async outline() {
    try {
      const o = await this.doc.getOutline();
      if (!o) return [];
      const out = [];
      const walk = async (nodes, level) => {
        for (const n of nodes) {
          let page = -1;
          try {
            let dest = n.dest;
            if (typeof dest === 'string') dest = await this.doc.getDestination(dest);
            if (Array.isArray(dest) && dest[0]) page = typeof dest[0] === 'number' ? dest[0] : await this.doc.getPageIndex(dest[0]);
          } catch {}
          if (n.title && page >= 0) out.push({ title: n.title.trim(), page, level });
          if (n.items && n.items.length && level < 3 && out.length < 2000) await walk(n.items, level + 1);
        }
      };
      await walk(o, 0);
      return out;
    } catch { return []; }
  }
  async metadataTitle() { try { const m = await this.doc.getMetadata(); return m.info && m.info.Title || null; } catch { return null; } }
  destroy() { try { this.doc.destroy(); } catch {} }
}

export { pdfjsLib };
