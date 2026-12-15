// Editor: change existing text (keeps the PDF's own font), text boxes, pictures, drawing, highlight,
// underline, strike-through, whiteout, shapes, page operations, undo/redo, copy/paste, AI panel.
import { S, baseName, fileName, dirName } from './state.js';
import { h, icon, ibtn, btn, toast, menu, modal, confirmBox, withBusy, colorButton, hexColor, debounce, SWATCHES } from './ui.js';
import { openPdf } from './pdfview.js';
import { PdfFile, saveItems, modifyPages } from './pdfengine.js';
import { FONTS, LINE, ascent, cssFont, measure, closestFont, screenFamily, fontBytes, realBold } from './fonts.js';
import { AiPanel } from './aipanel.js';
import { toPngOrJpg } from './library.js';

let nextId = 1;
const nid = () => nextId++;
const TOOLS = [
  ['SELECT', 'cursor', 'Select', 'V'], ['EDIT_TEXT', 'textEdit', 'Edit text', 'E'], ['TEXT', 'textBox', 'Add text', 'T'], ['IMAGE', 'image', 'Picture', 'I'],
  ['PEN', 'pen', 'Draw', 'P'], ['HIGHLIGHT', 'highlight', 'Highlight', 'H'], ['UNDERLINE', 'underline', 'Underline', 'U'], ['STRIKE', 'strike', 'Strike out', 'S'],
  ['WHITEOUT', 'eraser', 'Whiteout', 'W'], ['SHAPE', 'shapes', 'Shapes', 'R'],
];
const HINTS = {
  SELECT: 'Click an item to select it, drag to move, drag the corner to resize. Double-click text to change it. Ctrl+C / Ctrl+V copy and paste, Delete removes.',
  EDIT_TEXT: 'Click a line of text in the PDF to change it. It keeps the PDF’s own font, size and colour.',
  TEXT: 'Click where you want to add text.',
  IMAGE: 'Click on the page to place a picture, or just paste one with Ctrl+V.',
  PEN: 'Draw with the mouse or pen.',
  HIGHLIGHT: 'Drag over text to highlight it. It follows the lines of text.',
  UNDERLINE: 'Drag over text to underline it.',
  STRIKE: 'Drag over text to strike it out.',
  WHITEOUT: 'Drag over something to cover it with the page colour.',
  SHAPE: 'Drag to draw the shape.',
};

const clone = (x) => JSON.parse(JSON.stringify(x));

export class Editor {
  constructor(path, opts = {}) {
    this.path = path; this.opts = opts;
    this.items = []; this.undo = []; this.redo = []; this.sel = null; this.tool = 'SELECT'; this.dirty = false;
    this.images = new Map(); // imgId → { bytes, bmp, w, h }
    this.style = { color: 0x000000, size: 14, font: 'SANS', bold: false, pen: 0x1976d2, penW: 2.5, penA: 1, hl: 0xffeb3b, line: 0xd32f2f, shapeKind: 'rect', shapeColor: 0xd32f2f, shapeW: 2, shapeFill: null };
    this.scale = 1; this.cur = opts.page || 0;
  }

  async mount(root) {
    this.root = root;
    this.el = h('div.screen.editor');
    root.append(this.el);
    window.folio.appSetTitle(baseName(this.path) + ' – Editing – PDF Folio');
    try { this.bytes = await window.folio.fsRead(this.path); } catch (e) { toast('Could not open the PDF'); return S.nav.library(); }
    this.build();
    await this.reload();
    const isAi = await window.folio.aiHas(this.path);
    if (this.opts.ai || isAi) this.toggleAi(true);
    addEventListener('resize', this.onResize = debounce(() => this.fitZoom(), 150));
  }
  unmount() { removeEventListener('resize', this.onResize); this.vdoc && this.vdoc.destroy(); this.dead = true; this.ai && this.ai.destroy(); }

  async canLeave(closingApp) {
    this.finishInline();
    if (!this.dirty) return true;
    const r = await modal({ title: 'Save your changes?', content: h('p.muted', {}, `You changed ${baseName(this.path)}. Save before ${closingApp ? 'closing' : 'leaving'}?`),
      buttons: [{ label: 'Cancel', value: 'cancel' }, { label: 'Don’t save', value: 'discard' }, { label: 'Save', primary: true, value: 'save' }], dismissValue: 'cancel' });
    if (r === 'cancel') return false;
    if (r === 'save') return await this.save();
    return true;
  }

  // ---------- building the screen ----------
  build() {
    this.saveBtn = btn('Save', () => this.save(), { primary: true, icon: 'save', title: 'Save (Ctrl+S)' });
    this.undoBtn = ibtn('undo', 'Undo', () => this.doUndo(), { key: 'Ctrl+Z' });
    this.redoBtn = ibtn('redo', 'Redo', () => this.doRedo(), { key: 'Ctrl+Y' });
    this.titleEl = h('div.title', {}, baseName(this.path));
    this.aiBtn = btn('AI', () => this.toggleAi(), { icon: 'sparkles', title: 'AI chat (Ctrl+J)', tonal: true });
    this.el.append(h('div.topbar', {},
      ibtn('back', 'Close the editor', () => this.close(), { key: 'Esc' }), this.titleEl, h('div.grow'),
      this.undoBtn, this.redoBtn, h('div.sep'),
      ibtn('zoomOut', 'Zoom out', () => this.setZoom(this.scale / 1.2), { key: 'Ctrl+−' }),
      this.zoomLbl = h('button.zoom-label', { onclick: () => this.fitZoom(true) , title: 'Fit width' }, '100%'),
      ibtn('zoomIn', 'Zoom in', () => this.setZoom(this.scale * 1.2), { key: 'Ctrl++' }), h('div.sep'),
      btn('Pages', (e) => this.pageMenu(e.currentTarget), { icon: 'pages', title: 'Add, delete, rotate and move pages' }),
      this.aiBtn, h('div.sep'),
      btn('Reader', () => this.close(true), { icon: 'book', title: 'Back to reading' }),
      ibtn('saveAs', 'Save as a new PDF', () => this.saveAs(), { key: 'Ctrl+Shift+S' }), this.saveBtn));
    this.toolBtns = {};
    const tb = h('div.toolbar');
    for (const [k, ic, l, key] of TOOLS) {
      const b = h('button.tool', { title: `${l} (${key})`, onclick: () => this.setTool(k) }, icon(ic, 22), l);
      this.toolBtns[k] = b; tb.append(b);
      if (k === 'IMAGE') tb.append(h('button.tool', { title: 'Signature (G)', onclick: () => this.signature() }, icon('signature', 22), 'Sign'));
      if (k === 'EDIT_TEXT' || k === 'IMAGE' || k === 'STRIKE') tb.append(h('div.sep'));
    }
    tb.append(h('div.grow'), ibtn('paste', 'Paste (Ctrl+V)', () => this.pasteFromButton()), ibtn('keyboard', 'Keyboard shortcuts (F1)', () => import('./settings.js').then((m) => m.shortcutsDialog())));
    this.propbar = h('div.propbar');
    this.inner = h('div.pages-inner');
    this.pagesEl = h('div.pages', { tabindex: 0 }, this.inner);
    this.pagesEl.addEventListener('scroll', () => this.onScroll());
    this.pagesEl.addEventListener('wheel', (e) => { if (e.ctrlKey) { e.preventDefault(); this.setZoom(this.scale * (e.deltaY < 0 ? 1.1 : 1 / 1.1)); } }, { passive: false });
    this.thumbsEl = h('div.side', { style: { width: '170px' } });
    this.aiEl = h('div.ai-panel.hidden');
    this.body = h('div.doc-body', {}, this.thumbsEl, this.pagesEl, this.aiEl);
    this.el.append(tb, this.propbar, this.body);
    this.setTool('SELECT');
    this.updateButtons();
  }

  async reload(keepScroll) {
    const top = this.pagesEl.scrollTop;
    this.vdoc && this.vdoc.destroy();
    this.vdoc = await (await openPdf(this.bytes.slice())).init();
    this.pf = await PdfFile.open(this.bytes.slice());
    this.n = this.vdoc.pageCount;
    this.cur = Math.min(this.cur, this.n - 1);
    this.layout();
    if (keepScroll) this.pagesEl.scrollTop = top; else requestAnimationFrame(() => this.scrollToPage(this.cur));
    this.renderThumbs();
  }

  fitZoom(force) {
    const W = this.pagesEl.clientWidth - 60;
    let w = 0; for (let i = 0; i < Math.min(this.n, 30); i++) w = Math.max(w, this.vdoc.sizes[i].width);
    const s = Math.max(0.3, Math.min(W / w, force ? 4 : 1.5));
    if (force || this.zoomAuto !== false) { this.zoomAuto = true; this.applyScale(s); }
  }
  setZoom(s) { this.zoomAuto = false; this.applyScale(Math.max(0.25, Math.min(5, s))); }
  applyScale(s) {
    const ratio = this.pagesEl.scrollTop / Math.max(1, this.pagesEl.scrollHeight);
    this.scale = s;
    this.layout();
    this.pagesEl.scrollTop = ratio * this.pagesEl.scrollHeight;
  }

  layout() {
    if (!this.vdoc) return;
    if (this.zoomAuto == null) {
      const W = this.pagesEl.clientWidth - 60;
      let w = 0; for (let i = 0; i < Math.min(this.n, 30); i++) w = Math.max(w, this.vdoc.sizes[i].width);
      this.scale = Math.max(0.3, Math.min(W / w, 1.5)); this.zoomAuto = true;
    }
    this.zoomLbl.textContent = Math.round(this.scale * 100) + '%';
    this.inner.replaceChildren();
    this.pageEls = new Map();
    this.observer && this.observer.disconnect();
    this.visible = new Set(); this.rendered = new Map();
    this.observer = new IntersectionObserver((ents) => {
      for (const e of ents) { const i = +e.target.dataset.i; if (e.isIntersecting) this.visible.add(i); else this.visible.delete(i); }
      this.renderVisible();
    }, { root: this.pagesEl, rootMargin: '500px 0px' });
    for (let i = 0; i < this.n; i++) {
      const s = this.vdoc.sizes[i];
      const W = s.width * this.scale, H = s.height * this.scale;
      const ov = h('div.overlay');
      const oc = h('canvas');
      ov.append(oc);
      const el = h('div.page', { style: { width: W + 'px', height: H + 'px' } }, h('canvas.pdf'), ov, h('div.pnum', {}, i + 1));
      el.dataset.i = i;
      this.pageEls.set(i, el);
      this.observer.observe(el);
      this.inner.append(el);
      this.bindOverlay(ov, i);
    }
  }

  renderVisible() {
    clearTimeout(this.rvT);
    this.rvT = setTimeout(async () => {
      for (const i of [...this.visible].sort((a, b) => Math.abs(a - this.cur) - Math.abs(b - this.cur))) {
        if (this.rendered.get(i) === this.scale) { this.drawOverlay(i); continue; }
        this.rendered.set(i, this.scale);
        const el = this.pageEls.get(i);
        try { await this.vdoc.render(i, this.scale, el.querySelector('canvas.pdf')); } catch (e) { console.warn(e); }
        this.drawOverlay(i);
      }
    }, 20);
  }

  onScroll() {
    const mid = this.pagesEl.scrollTop + this.pagesEl.clientHeight * 0.35;
    let k = 0;
    for (const [i, el] of this.pageEls) { if (el.offsetTop <= mid) k = i; else break; }
    if (k !== this.cur) { this.cur = k; this.markThumb(); }
  }
  scrollToPage(i) { const el = this.pageEls.get(i); if (el) this.pagesEl.scrollTop = el.offsetTop - 16; this.cur = i; this.markThumb(); }

  // ---------- thumbnails ----------
  renderThumbs() {
    const grid = h('div.thumbs.single', { style: { padding: '10px 14px' } });
    this.thumbsEl.replaceChildren(h('div.side-body', {}, grid));
    const obs = new IntersectionObserver((ents) => ents.forEach(async (e) => {
      if (!e.isIntersecting) return; obs.unobserve(e.target);
      try { const c = await this.vdoc.thumbnail(+e.target.dataset.i, 130); e.target.querySelector('.ph').replaceWith(c); } catch {}
    }), { root: this.thumbsEl.firstChild, rootMargin: '200px' });
    for (let i = 0; i < this.n; i++) {
      const s = this.vdoc.sizes[i];
      const b = h('button.th', { draggable: true, onclick: () => this.scrollToPage(i), title: 'Click to go there, drag to move the page, right-click for page actions' },
        h('div.ph', { style: { aspectRatio: `${s.width} / ${s.height}` } }), String(i + 1));
      b.dataset.i = i;
      b.addEventListener('contextmenu', (e) => { e.preventDefault(); this.cur = i; this.markThumb(); this.pageMenu({ x: e.clientX, y: e.clientY }); });
      b.addEventListener('dragstart', (e) => { this.dragPage = i; e.dataTransfer.setData('text/plain', 'page'); });
      b.addEventListener('dragover', (e) => { if (this.dragPage != null) { e.preventDefault(); b.classList.add('drop-before'); } });
      b.addEventListener('dragleave', () => b.classList.remove('drop-before'));
      b.addEventListener('drop', (e) => { e.preventDefault(); b.classList.remove('drop-before'); const from = this.dragPage; this.dragPage = null; if (from != null && from !== i) this.movePage(from, i > from ? i - 1 : i); });
      b.addEventListener('dragend', () => { this.dragPage = null; });
      grid.append(b); obs.observe(b);
    }
    this.markThumb();
  }
  markThumb() { this.thumbsEl.querySelectorAll('.th').forEach((b) => b.classList.toggle('cur', +b.dataset.i === this.cur)); }

  // ---------- tools & property bar ----------
  setTool(t) {
    this.finishInline();
    this.tool = t;
    for (const [k, b] of Object.entries(this.toolBtns)) b.classList.toggle('on', k === t);
    this.body.className = 'doc-body tool-' + t;
    if (t !== 'SELECT' && t !== 'TEXT' && t !== 'EDIT_TEXT') this.sel = null;
    if (t === 'IMAGE') this.pickImage();
    this.updateProps();
    this.redrawAll();
  }

  selected() { return this.items.find((x) => x.id === this.sel) || null; }

  updateProps() {
    const it = this.selected();
    const bar = this.propbar;
    bar.replaceChildren();
    const sep = () => h('div.sep', { style: { width: '1px', height: '22px', background: 'var(--line)', margin: '0 4px' } });
    const t = it ? it.type : null;
    const showText = t === 'text' || (!it && (this.tool === 'TEXT' || this.tool === 'EDIT_TEXT'));
    if (showText) {
      const src = it || this.style;
      const fontSel = h('select.field', { title: 'Font', onchange: () => this.setProp(it, { font: fontSel.value === '__own' ? src.font : fontSel.value, useOwn: fontSel.value === '__own' }) },
        it && it.pdfFontName ? h('option', { value: '__own', selected: it.useOwn !== false }, `Original font (${it.pdfFontName.slice(0, 28)})`) : null,
        Object.entries(FONTS).map(([k, f]) => h('option', { value: k, selected: (!it || !it.pdfFontName || it.useOwn === false) && src.font === k }, f.label)));
      const size = h('input.field', { type: 'number', min: 4, max: 200, step: 0.5, value: +(+src.size).toFixed(1), style: { width: '72px' }, title: 'Size (pt)', onchange: () => this.setProp(it, { size: Math.max(4, Math.min(200, +size.value || 12)) }) });
      const bold = ibtn('bold', 'Bold', () => this.setProp(it, { bold: !(it || this.style).bold }), { class: src.bold ? 'on' : '' });
      bar.append(h('span.muted', {}, 'Text'), fontSel, size, bold, colorButton(src.color, (c) => this.setProp(it, { color: c }), 'Text colour'));
      if (it) bar.append(sep(), btn('Change text', () => this.startInline(it), { icon: 'edit' }));
    } else if (t === 'ink' || (!it && this.tool === 'PEN')) {
      const src = it || { color: this.style.pen, width: this.style.penW, alpha: this.style.penA };
      const w = h('input', { type: 'range', min: 0.5, max: 20, step: 0.5, value: src.width, oninput: () => this.setProp(it, { width: +w.value }, 'penW') });
      const a = h('input', { type: 'range', min: 0.1, max: 1, step: 0.05, value: src.alpha ?? 1, oninput: () => this.setProp(it, { alpha: +a.value }, 'penA') });
      bar.append(h('span.muted', {}, 'Pen'), colorButton(src.color, (c) => this.setProp(it, { color: c }, 'pen'), 'Pen colour'), h('span.muted', {}, 'Thickness'), w, h('span.muted', {}, 'Opacity'), a);
    } else if (t === 'box' || (!it && ['HIGHLIGHT', 'UNDERLINE', 'STRIKE', 'WHITEOUT'].includes(this.tool))) {
      const kind = it ? it.kind : this.tool.toLowerCase();
      const src = it || { color: kind === 'highlight' ? this.style.hl : kind === 'whiteout' ? 0xffffff : this.style.line };
      bar.append(h('span.muted', {}, { highlight: 'Highlight', underline: 'Underline', strike: 'Strike out', whiteout: 'Whiteout' }[kind] || 'Box'),
        colorButton(src.color, (c) => this.setProp(it, { color: c }, kind === 'highlight' ? 'hl' : kind === 'whiteout' ? null : 'line'), 'Colour'));
      if (kind === 'highlight') bar.append(...[0xffeb3b, 0x81c784, 0x64b5f6, 0xf48fb1, 0xffb74d].map((c) => h('button.swatch', { style: { background: hexColor(c), width: '24px', height: '24px' }, onclick: () => this.setProp(it, { color: c }, 'hl') })));
    } else if (t === 'shape' || (!it && this.tool === 'SHAPE')) {
      const src = it || { kind: this.style.shapeKind, color: this.style.shapeColor, width: this.style.shapeW, fill: this.style.shapeFill };
      const kinds = [['rect', 'rect', 'Rectangle'], ['ellipse', 'ellipse', 'Ellipse'], ['line', 'line', 'Line'], ['arrow', 'arrow', 'Arrow']];
      bar.append(h('span.muted', {}, 'Shape'), ...kinds.map(([k, ic, l]) => ibtn(ic, l, () => { if (it) this.setProp(it, { kind: k }); else { this.style.shapeKind = k; this.updateProps(); } }, { class: src.kind === k ? 'on' : '' })), sep(),
        colorButton(src.color, (c) => this.setProp(it, { color: c }, 'shapeColor'), 'Line colour'));
      const w = h('input', { type: 'range', min: 0.5, max: 16, step: 0.5, value: src.width, oninput: () => this.setProp(it, { width: +w.value }, 'shapeW') });
      bar.append(h('span.muted', {}, 'Thickness'), w);
      if (src.kind === 'rect' || src.kind === 'ellipse') {
        bar.append(h('label.row', { style: { gap: '4px' } }, h('input', { type: 'checkbox', checked: src.fill != null, onchange: (e) => this.setProp(it, { fill: e.target.checked ? 0xfff3e0 : null }, 'shapeFill') }), 'Fill'));
        if (src.fill != null) bar.append(colorButton(src.fill, (c) => this.setProp(it, { fill: c }, 'shapeFill'), 'Fill colour'));
      }
    } else if (t === 'image') {
      const a = h('input', { type: 'range', min: 0.1, max: 1, step: 0.05, value: it.alpha ?? 1, oninput: () => this.setProp(it, { alpha: +a.value }) });
      bar.append(h('span.muted', {}, 'Picture'), h('span.muted', {}, 'Opacity'), a, btn('Reset size', () => this.resetImage(it), {}));
    } else {
      bar.append(h('span.hint', {}, HINTS[this.tool] || ''));
    }
    if (it) {
      bar.append(h('div.grow'),
        ibtn('copy', 'Copy', () => this.copySel(), { key: 'Ctrl+C' }), ibtn('duplicate', 'Duplicate', () => this.duplicateSel(), { key: 'Ctrl+D' }),
        ibtn('front', 'Bring to front', () => this.reorder(1)), ibtn('backward', 'Send to back', () => this.reorder(-1)),
        ibtn('del', 'Delete', () => this.deleteSel(), { key: 'Delete' }));
    }
  }

  /** Changes a property of the selected item, or of the tool's default style. */
  setProp(it, patch, styleKey) {
    if (!it) {
      if (patch.color != null) { if (styleKey) this.style[styleKey] = patch.color; else this.style.color = patch.color; }
      if (patch.size != null) this.style.size = patch.size;
      if (patch.font != null) this.style.font = patch.font;
      if (patch.bold != null) this.style.bold = patch.bold;
      if (patch.width != null) this.style[styleKey || 'penW'] = patch.width;
      if (patch.alpha != null && styleKey) this.style[styleKey] = patch.alpha;
      if ('fill' in patch) this.style.shapeFill = patch.fill;
      if (patch.kind) this.style.shapeKind = patch.kind;
      this.updateProps();
      return;
    }
    this.snapshot();
    Object.assign(it, patch);
    if (it.type === 'text' && 'useOwn' in patch && !patch.useOwn) it.pdfFontRes = null;
    if (styleKey && patch.color != null) this.style[styleKey] = patch.color;
    this.changed(it.page);
    if (patch.kind || 'fill' in patch || 'font' in patch || 'useOwn' in patch || 'bold' in patch) this.updateProps();
    if (this.inline && this.inline.item === it) this.styleInline();
  }

  // ---------- items ----------
  snapshot() {
    this.undo.push({ items: clone(this.items) });
    if (this.undo.length > 200) this.undo.shift();
    this.redo = [];
    this.updateButtons();
  }
  changed(page) {
    this.dirty = true;
    this.updateButtons();
    if (page == null) this.redrawAll(); else this.drawOverlay(page);
  }
  updateButtons() {
    this.undoBtn.disabled = !this.undo.length; this.redoBtn.disabled = !this.redo.length;
    this.titleEl.textContent = baseName(this.path) + (this.dirty ? ' •' : '');
    this.saveBtn.classList.toggle('primary', true);
  }
  async doUndo() {
    this.finishInline();
    const s = this.undo.pop(); if (!s) return;
    this.redo.push(s.bytes ? { items: clone(this.items), bytes: this.bytes } : { items: clone(this.items) });
    this.items = s.items;
    if (s.bytes) { this.bytes = s.bytes; await this.reload(true); }
    this.sel = null; this.dirty = true; this.updateProps(); this.changed();
  }
  async doRedo() {
    this.finishInline();
    const s = this.redo.pop(); if (!s) return;
    this.undo.push(s.bytes ? { items: clone(this.items), bytes: this.bytes } : { items: clone(this.items) });
    this.items = s.items;
    if (s.bytes) { this.bytes = s.bytes; await this.reload(true); }
    this.sel = null; this.dirty = true; this.updateProps(); this.changed();
  }
  add(it, select = true) {
    this.snapshot();
    it.id = nid();
    this.items.push(it);
    if (select) this.sel = it.id;
    this.changed(it.page);
    this.updateProps();
    return it;
  }
  deleteSel() {
    const it = this.selected(); if (!it) return;
    this.snapshot();
    this.items = this.items.filter((x) => x !== it);
    this.sel = null;
    this.changed(it.page); this.updateProps();
  }
  reorder(d) {
    const it = this.selected(); if (!it) return;
    this.snapshot();
    this.items = this.items.filter((x) => x !== it);
    if (d > 0) this.items.push(it); else this.items.unshift(it);
    this.changed(it.page);
  }
  duplicateSel() {
    const it = this.selected(); if (!it) return;
    const c = clone(it); this.offsetItem(c, 12, 12); delete c.cover; delete c.sourceKey;
    this.add(c);
  }
  offsetItem(it, dx, dy) {
    if (it.type === 'ink') it.points = it.points.map(([x, y]) => [x + dx, y + dy]);
    else if (it.type === 'shape' && (it.kind === 'line' || it.kind === 'arrow')) { it.x1 += dx; it.x2 += dx; it.y1 += dy; it.y2 += dy; it.x += dx; it.y += dy; }
    else { it.x += dx; it.y += dy; }
    if (it.cover) { /* moved changed text: the original stays removed */ }
  }

  bounds(it) {
    switch (it.type) {
      case 'text': { const m = this.measureText(it); return { x: it.x, y: it.y, w: m.w, h: m.h }; }
      case 'ink': { const xs = it.points.map((p) => p[0]), ys = it.points.map((p) => p[1]); const pad = it.width / 2 + 2; return { x: Math.min(...xs) - pad, y: Math.min(...ys) - pad, w: Math.max(...xs) - Math.min(...xs) + 2 * pad, h: Math.max(...ys) - Math.min(...ys) + 2 * pad }; }
      case 'shape': if (it.kind === 'line' || it.kind === 'arrow') { const pad = Math.max(4, it.width * 2); return { x: Math.min(it.x1, it.x2) - pad, y: Math.min(it.y1, it.y2) - pad, w: Math.abs(it.x2 - it.x1) + 2 * pad, h: Math.abs(it.y2 - it.y1) + 2 * pad }; }
      // fallthrough
      default: return { x: it.x, y: it.y, w: it.w, h: it.h };
    }
  }
  textFamily(it) { return it.pdfFontName && it.useOwn !== false ? screenFamily(it.pdfFontName) : null; }
  measureText(it) { return measure(it.text || ' ', it.size, it.font, it.bold, this.textFamily(it)); }
  textAscent(it) { return it.cover ? 0.92 : ascent(it.font, it.bold); }

  hit(page, x, y) {
    for (let k = this.items.length - 1; k >= 0; k--) {
      const it = this.items[k];
      if (it.page !== page) continue;
      const b = this.bounds(it), slop = 4 / this.scale;
      if (x >= b.x - slop && x <= b.x + b.w + slop && y >= b.y - slop && y <= b.y + b.h + slop) {
        if (it.type === 'ink') { // close to the line?
          const d = Math.min(...it.points.map((p, j) => (j ? segDist(x, y, it.points[j - 1], p) : Math.hypot(x - p[0], y - p[1]))));
          if (d > it.width / 2 + 6 / this.scale) continue;
        }
        return it;
      }
    }
    return null;
  }

  // ---------- drawing the overlay ----------
  redrawAll() { if (this.pageEls) for (const i of this.pageEls.keys()) if (this.visible && this.visible.has(i)) this.drawOverlay(i); }
  drawOverlay(i) {
    const el = this.pageEls && this.pageEls.get(i); if (!el) return;
    const c = el.querySelector('.overlay canvas');
    const s = this.vdoc.sizes[i];
    const dpr = window.devicePixelRatio || 1;
    const W = Math.round(s.width * this.scale * dpr), H = Math.round(s.height * this.scale * dpr);
    if (c.width !== W || c.height !== H) { c.width = W; c.height = H; c.style.width = s.width * this.scale + 'px'; c.style.height = s.height * this.scale + 'px'; }
    const g = c.getContext('2d');
    g.setTransform(1, 0, 0, 1, 0, 0); g.clearRect(0, 0, W, H);
    g.setTransform(dpr * this.scale, 0, 0, dpr * this.scale, 0, 0);
    // lines you can click in "Edit text"
    if (this.tool === 'EDIT_TEXT') {
      const lines = this.pf.lines(i);
      g.save();
      for (const l of lines) {
        const done = this.items.some((t) => t.sourceKey === `${i}:${lines.indexOf(l)}`);
        if (done) continue;
        const hover = this.hoverLine && this.hoverLine.page === i && this.hoverLine.line === l;
        g.fillStyle = hover ? 'rgba(30,99,214,.16)' : 'rgba(30,99,214,.05)';
        g.strokeStyle = hover ? 'rgba(30,99,214,.9)' : 'rgba(30,99,214,.28)'; g.lineWidth = 1 / this.scale;
        g.fillRect(l.left - 1, l.top - 1, l.right - l.left + 2, l.bottom - l.top + 2);
        g.strokeRect(l.left - 1, l.top - 1, l.right - l.left + 2, l.bottom - l.top + 2);
      }
      g.restore();
    }
    for (const it of this.items) if (it.page === i) this.drawItem(g, it);
    // live drawing
    const d = this.drag;
    if (d && d.page === i) {
      if (d.kind === 'ink' && d.points.length) this.drawItem(g, { type: 'ink', points: d.points, color: this.style.pen, width: this.style.penW, alpha: this.style.penA });
      if (d.kind === 'rect') {
        g.save(); g.strokeStyle = '#1e63d6'; g.setLineDash([4 / this.scale, 3 / this.scale]); g.lineWidth = 1 / this.scale;
        g.strokeRect(Math.min(d.x0, d.x1), Math.min(d.y0, d.y1), Math.abs(d.x1 - d.x0), Math.abs(d.y1 - d.y0)); g.restore();
        if (d.preview) for (const b of d.preview) this.drawItem(g, b);
      }
      if (d.kind === 'shape') this.drawItem(g, d.shape);
    }
    // selection
    const sel = this.selected();
    if (sel && sel.page === i && !(this.inline && this.inline.item === sel)) {
      const b = this.bounds(sel);
      g.save(); g.strokeStyle = '#1e63d6'; g.lineWidth = 1.5 / this.scale; g.setLineDash([5 / this.scale, 3 / this.scale]);
      g.strokeRect(b.x - 2 / this.scale, b.y - 2 / this.scale, b.w + 4 / this.scale, b.h + 4 / this.scale);
      g.setLineDash([]); g.fillStyle = '#fff';
      const r = 5 / this.scale;
      g.beginPath(); g.arc(b.x + b.w + 2 / this.scale, b.y + b.h + 2 / this.scale, r, 0, Math.PI * 2); g.fill(); g.stroke();
      g.restore();
    }
  }
  drawItem(g, it) {
    g.save();
    if (it.alpha != null && it.alpha < 1) g.globalAlpha = it.alpha;
    switch (it.type) {
      case 'text': {
        if (this.inline && this.inline.item === it) { if (it.cover) { g.fillStyle = hexColor(it.cover.bg ?? 0xffffff); g.fillRect(it.cover.left, it.cover.top, it.cover.right - it.cover.left, it.cover.bottom - it.cover.top); } break; }
        if (it.cover) { g.fillStyle = hexColor(it.cover.bg ?? 0xffffff); g.fillRect(it.cover.left, it.cover.top, it.cover.right - it.cover.left, it.cover.bottom - it.cover.top); }
        g.fillStyle = hexColor(it.color);
        g.font = cssFont(it.font, it.bold, it.size, this.textFamily(it));
        g.textBaseline = 'alphabetic';
        const asc = this.textAscent(it);
        it.text.split('\n').forEach((ln, k) => {
          const y = it.y + asc * it.size + k * LINE * it.size;
          g.fillText(ln, it.x, y);
          if (it.bold && !realBold(it.font) && !this.textFamily(it)) { g.strokeStyle = hexColor(it.color); g.lineWidth = it.size * 0.035; g.strokeText(ln, it.x, y); }
        });
        break;
      }
      case 'box': g.fillStyle = hexColor(it.color); if (it.kind === 'highlight') { g.globalAlpha = it.alpha ?? 0.4; g.globalCompositeOperation = 'multiply'; } g.fillRect(it.x, it.y, it.w, it.h); break;
      case 'ink': {
        if (!it.points.length) break;
        g.strokeStyle = hexColor(it.color); g.lineWidth = it.width; g.lineCap = 'round'; g.lineJoin = 'round';
        g.beginPath(); g.moveTo(it.points[0][0], it.points[0][1]);
        if (it.points.length === 1) g.lineTo(it.points[0][0] + 0.1, it.points[0][1]);
        for (const p of it.points.slice(1)) g.lineTo(p[0], p[1]);
        g.stroke(); break;
      }
      case 'shape': {
        g.strokeStyle = hexColor(it.color); g.lineWidth = it.width; g.lineCap = 'round'; g.lineJoin = 'round';
        if (it.kind === 'rect') { if (it.fill != null) { g.fillStyle = hexColor(it.fill); g.fillRect(it.x, it.y, it.w, it.h); } g.strokeRect(it.x, it.y, it.w, it.h); }
        else if (it.kind === 'ellipse') { g.beginPath(); g.ellipse(it.x + it.w / 2, it.y + it.h / 2, Math.abs(it.w / 2), Math.abs(it.h / 2), 0, 0, Math.PI * 2); if (it.fill != null) { g.fillStyle = hexColor(it.fill); g.fill(); } g.stroke(); }
        else {
          g.beginPath(); g.moveTo(it.x1, it.y1); g.lineTo(it.x2, it.y2); g.stroke();
          if (it.kind === 'arrow') {
            const a = Math.atan2(it.y2 - it.y1, it.x2 - it.x1), L = Math.max(6, it.width * 4);
            g.fillStyle = hexColor(it.color); g.beginPath(); g.moveTo(it.x2, it.y2);
            g.lineTo(it.x2 + L * Math.cos(a + Math.PI * 0.85), it.y2 + L * Math.sin(a + Math.PI * 0.85));
            g.lineTo(it.x2 + L * Math.cos(a - Math.PI * 0.85), it.y2 + L * Math.sin(a - Math.PI * 0.85)); g.closePath(); g.fill();
          }
        }
        break;
      }
      case 'image': {
        const im = this.images.get(it.img);
        if (im && im.bmp) g.drawImage(im.bmp, it.x, it.y, it.w, it.h);
        else { g.fillStyle = '#eee'; g.fillRect(it.x, it.y, it.w, it.h); }
        break;
      }
    }
    g.restore();
  }

  // ---------- mouse ----------
  bindOverlay(ov, page) {
    const pt = (e) => { const r = ov.getBoundingClientRect(); return [(e.clientX - r.left) / this.scale, (e.clientY - r.top) / this.scale]; };
    ov.addEventListener('mousedown', (e) => {
      if (e.button !== 0) return;
      e.preventDefault(); // keep the focus where we put it (e.g. in the text being edited)
      if (!this.inline) this.pagesEl.focus({ preventScroll: true });
      this.cur = page; this.markThumb();
      const [x, y] = pt(e);
      if (this.inline) { if (this.inline.page === page && e.target === this.inline.ta) return; this.finishInline(); }
      this.onDown(page, x, y, e);
      const move = (ev) => { const [mx, my] = pt(ev); this.onMove(page, mx, my, ev); };
      const up = (ev) => { removeEventListener('mousemove', move); removeEventListener('mouseup', up); const [mx, my] = pt(ev); this.onUp(page, mx, my, ev); };
      addEventListener('mousemove', move); addEventListener('mouseup', up);
    });
    ov.addEventListener('mousemove', (e) => {
      if (this.drag) return;
      const [x, y] = pt(e);
      if (this.tool === 'EDIT_TEXT') {
        const l = this.lineAt(page, x, y);
        const key = l ? page + ':' + l.left + ':' + l.top : null;
        if (key !== this.hoverKey) { this.hoverKey = key; this.hoverLine = l ? { page, line: l } : null; this.drawOverlay(page); }
      }
      if (this.tool === 'SELECT') {
        const sel = this.selected();
        let cur = 'default';
        if (sel && sel.page === page) { const b = this.bounds(sel); if (Math.hypot(x - (b.x + b.w), y - (b.y + b.h)) < 9 / this.scale) cur = 'nwse-resize'; }
        if (cur === 'default' && this.hit(page, x, y)) cur = 'move';
        ov.style.cursor = cur;
      }
    });
    ov.addEventListener('dblclick', (e) => {
      const [x, y] = pt(e);
      const it = this.hit(page, x, y);
      if (it && it.type === 'text') this.startInline(it);
      else if (!it && this.tool === 'SELECT') { const l = this.lineAt(page, x, y); if (l) this.editLine(page, l); }
    });
    ov.addEventListener('contextmenu', (e) => {
      e.preventDefault();
      const [x, y] = pt(e);
      const it = this.hit(page, x, y);
      if (it) { this.sel = it.id; this.updateProps(); this.drawOverlay(page); }
      this.contextMenu(page, x, y, it, { x: e.clientX, y: e.clientY });
    });
  }

  lineAt(page, x, y) {
    const lines = this.pf.lines(page);
    return lines.find((l) => x >= l.left - 2 && x <= l.right + 2 && y >= l.top - 2 && y <= l.bottom + 2 &&
      !this.items.some((t) => t.sourceKey === `${page}:${lines.indexOf(l)}`)) || null;
  }

  onDown(page, x, y, e) {
    const t = this.tool;
    if (t === 'SELECT' || ((t === 'TEXT' || t === 'EDIT_TEXT') && this.hit(page, x, y))) {
      const sel = this.selected();
      if (sel && sel.page === page) {
        const b = this.bounds(sel);
        if (Math.hypot(x - (b.x + b.w), y - (b.y + b.h)) < 9 / this.scale) { this.drag = { kind: 'resize', page, it: sel, start: clone(sel), b, x0: x, y0: y }; return; }
      }
      const it = this.hit(page, x, y);
      this.sel = it ? it.id : null;
      this.updateProps(); this.drawOverlay(page);
      if (it) this.drag = { kind: 'move', page, it, start: clone(it), x0: x, y0: y, moved: false };
      return;
    }
    if (t === 'TEXT') {
      const it = this.add({ type: 'text', page, x, y: y - this.style.size * 0.6, text: '', size: this.style.size, color: this.style.color, font: this.style.font, bold: this.style.bold });
      this.startInline(it, true);
      return;
    }
    if (t === 'EDIT_TEXT') {
      const l = this.lineAt(page, x, y);
      if (l) this.editLine(page, l);
      else toast('Click on a line of text. No text here? It may be a scan: use Recognize text (OCR) in the reader.');
      return;
    }
    if (t === 'IMAGE') { this.pickImage(page, x, y); return; }
    if (t === 'PEN') { this.drag = { kind: 'ink', page, points: [[x, y]] }; return; }
    if (['HIGHLIGHT', 'UNDERLINE', 'STRIKE', 'WHITEOUT'].includes(t)) { this.drag = { kind: 'rect', page, x0: x, y0: y, x1: x, y1: y }; return; }
    if (t === 'SHAPE') {
      const k = this.style.shapeKind;
      this.drag = { kind: 'shape', page, x0: x, y0: y, shape: { type: 'shape', kind: k, page, x, y, w: 0, h: 0, x1: x, y1: y, x2: x, y2: y, color: this.style.shapeColor, width: this.style.shapeW, fill: this.style.shapeFill } };
    }
  }

  onMove(page, x, y, e) {
    const d = this.drag; if (!d) return;
    if (d.kind === 'move') {
      let dx = x - d.x0, dy = y - d.y0;
      if (!d.moved && Math.hypot(dx, dy) * this.scale < 3) return;
      if (!d.moved) { this.snapshot(); d.moved = true; }
      if (e.shiftKey) { if (Math.abs(dx) > Math.abs(dy)) dy = 0; else dx = 0; }
      const it = d.it, s = d.start;
      Object.assign(it, clone(s));
      this.offsetItem(it, dx, dy);
      this.changed(page);
    } else if (d.kind === 'resize') {
      if (!d.moved) { this.snapshot(); d.moved = true; }
      const it = d.it, s = d.start, b = d.b;
      const fx = Math.max(0.05, (b.w + (x - d.x0)) / b.w), fy = Math.max(0.05, (b.h + (y - d.y0)) / b.h);
      if (it.type === 'text') { it.size = Math.max(4, Math.min(300, s.size * Math.max(fx, fy))); }
      else if (it.type === 'image') { const f = e.shiftKey ? null : Math.max(fx, fy); it.w = s.w * (f || fx); it.h = s.h * (f || fy); }
      else if (it.type === 'ink') { it.points = s.points.map(([px, py]) => [b.x + (px - b.x) * fx, b.y + (py - b.y) * fy]); }
      else if (it.type === 'shape' && (it.kind === 'line' || it.kind === 'arrow')) { it.x2 = s.x2 + (x - d.x0); it.y2 = s.y2 + (y - d.y0); }
      else { it.w = Math.max(1, s.w * fx); it.h = Math.max(1, s.h * fy); }
      this.changed(page);
    } else if (d.kind === 'ink') {
      const last = d.points[d.points.length - 1];
      if (Math.hypot(x - last[0], y - last[1]) * this.scale > 1.5) { d.points.push([x, y]); this.drawOverlay(page); }
    } else if (d.kind === 'rect') {
      d.x1 = x; d.y1 = y;
      d.preview = this.tool === 'WHITEOUT' ? null : this.markBoxes(page, d);
      this.drawOverlay(page);
    } else if (d.kind === 'shape') {
      const s = d.shape;
      if (e.shiftKey && (s.kind === 'rect' || s.kind === 'ellipse')) { const m = Math.max(Math.abs(x - d.x0), Math.abs(y - d.y0)); x = d.x0 + Math.sign(x - d.x0 || 1) * m; y = d.y0 + Math.sign(y - d.y0 || 1) * m; }
      s.x = Math.min(d.x0, x); s.y = Math.min(d.y0, y); s.w = Math.abs(x - d.x0); s.h = Math.abs(y - d.y0); s.x2 = x; s.y2 = y;
      this.drawOverlay(page);
    }
  }

  onUp(page, x, y) {
    const d = this.drag; this.drag = null;
    if (!d) return;
    if (d.kind === 'move' || d.kind === 'resize') { this.drawOverlay(page); this.updateProps(); return; }
    if (d.kind === 'ink') {
      if (d.points.length) this.add({ type: 'ink', page, points: simplify(d.points, 0.6), color: this.style.pen, width: this.style.penW, alpha: this.style.penA }, false);
      return;
    }
    if (d.kind === 'rect') {
      const r = { x: Math.min(d.x0, d.x1), y: Math.min(d.y0, d.y1), w: Math.abs(d.x1 - d.x0), h: Math.abs(d.y1 - d.y0) };
      if (this.tool === 'WHITEOUT') {
        if (r.w < 2 || r.h < 2) return this.drawOverlay(page);
        this.add({ type: 'box', kind: 'whiteout', page, ...r, color: this.sampleBg(page, r) ?? 0xffffff, alpha: 1 }, false);
        return;
      }
      const boxes = this.markBoxes(page, d);
      if (!boxes.length) { this.drawOverlay(page); if (Math.max(r.w, r.h) > 3) toast('No text there. Drag over a line of text.'); return; }
      this.snapshot();
      for (const b of boxes) { b.id = nid(); this.items.push(b); }
      this.changed(page);
      return;
    }
    if (d.kind === 'shape') {
      const s = d.shape;
      if (Math.max(s.w, s.h, Math.hypot(s.x2 - s.x1, s.y2 - s.y1)) < 3) return this.drawOverlay(page);
      this.add(s);
    }
  }

  /** Highlight / underline / strike boxes that follow the lines of text, like selecting text. */
  markBoxes(page, d) {
    const kind = this.tool.toLowerCase();
    const top = Math.min(d.y0, d.y1), bottom = Math.max(d.y0, d.y1);
    const lines = this.pf.lines(page).filter((l) => l.bottom > top && l.top < bottom).sort((a, b) => a.top - b.top || a.left - b.left);
    const [sx, ex] = d.y0 <= d.y1 ? [d.x0, d.x1] : [d.x1, d.x0];
    const out = [];
    const single = lines.length && new Set(lines.map((l) => Math.round(l.baseline))).size === 1;
    lines.forEach((l, k) => {
      let a = l.left, b = l.right;
      if (single) { a = Math.max(l.left, Math.min(sx, ex)); b = Math.min(l.right, Math.max(sx, ex)); }
      else {
        const first = Math.round(l.baseline) === Math.round(lines[0].baseline), last = Math.round(l.baseline) === Math.round(lines[lines.length - 1].baseline);
        if (first) a = Math.max(l.left, sx);
        if (last) b = Math.min(l.right, ex);
      }
      if (b - a < 1) return;
      const fs = l.fontSize;
      if (kind === 'highlight') out.push({ type: 'box', kind, page, x: a, y: l.top, w: b - a, h: l.bottom - l.top, color: this.style.hl, alpha: 0.4 });
      else if (kind === 'underline') out.push({ type: 'box', kind, page, x: a, y: l.baseline + fs * 0.09, w: b - a, h: Math.max(0.7, fs * 0.065), color: this.style.line, alpha: 1 });
      else out.push({ type: 'box', kind, page, x: a, y: l.baseline - fs * 0.3, w: b - a, h: Math.max(0.7, fs * 0.065), color: this.style.line, alpha: 1 });
    });
    if (!out.length && kind === 'highlight' && Math.abs(d.x1 - d.x0) > 3 && bottom - top > 3) out.push({ type: 'box', kind, page, x: Math.min(d.x0, d.x1), y: top, w: Math.abs(d.x1 - d.x0), h: bottom - top, color: this.style.hl, alpha: 0.4 });
    return out;
  }

  /** The page colour around a rectangle (from the rendered page), so covers blend in. */
  sampleBg(page, r) {
    const el = this.pageEls.get(page); if (!el) return null;
    const c = el.querySelector('canvas.pdf'); if (!c.width) return null;
    const k = c.width / (this.vdoc.sizes[page].width);
    const g = c.getContext('2d', { willReadFrequently: true });
    const pts = [[r.x - 2, r.y - 2], [r.x + r.w + 2, r.y - 2], [r.x - 2, r.y + r.h + 2], [r.x + r.w + 2, r.y + r.h + 2], [r.x + r.w / 2, r.y - 3], [r.x + r.w / 2, r.y + r.h + 3], [r.x - 3, r.y + r.h / 2]];
    const counts = new Map();
    for (const [px, py] of pts) {
      const X = Math.round(px * k), Y = Math.round(py * k);
      if (X < 0 || Y < 0 || X >= c.width || Y >= c.height) continue;
      const d = g.getImageData(X, Y, 1, 1).data;
      const v = (d[0] << 16) | (d[1] << 8) | d[2];
      counts.set(v, (counts.get(v) || 0) + 1);
    }
    let best = null, n = 0; for (const [v, m] of counts) if (m > n) { best = v; n = m; }
    return best;
  }

  // ---------- changing text ----------
  editLine(page, l) {
    const lines = this.pf.lines(page);
    const key = `${page}:${lines.indexOf(l)}`;
    const existing = this.items.find((t) => t.sourceKey === key);
    if (existing) return this.startInline(existing);
    const own = l.fontRes ? true : false;
    const it = this.add({
      type: 'text', page, x: l.left, y: l.baseline - l.fontSize * 0.92, text: l.text, size: l.fontSize, color: l.color, bold: l.bold,
      font: closestFont(l.fontName), pdfFontRes: own ? l.fontRes : null, pdfFontName: l.fontName || null, useOwn: own,
      cover: { left: l.left - 1, top: l.top - 1, right: l.right + 1, bottom: l.bottom + 1, baseline: l.baseline, size: l.fontSize, bg: this.sampleBg(page, { x: l.left - 1, y: l.top - 1, w: l.right - l.left + 2, h: l.bottom - l.top + 2 }) ?? 0xffffff },
      sourceKey: key,
    });
    this.startInline(it);
  }

  startInline(it, isNew) {
    this.finishInline();
    this.sel = it.id;
    const el = this.pageEls.get(it.page);
    const ta = h('textarea.inline-edit', { spellcheck: true });
    ta.value = it.text;
    el.append(ta);
    this.inline = { item: it, ta, page: it.page, before: it.text, isNew };
    this.styleInline();
    ta.addEventListener('input', () => this.styleInline());
    ta.addEventListener('keydown', (e) => {
      e.stopPropagation();
      if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); this.finishInline(); }
      else if (e.key === 'Escape') { e.preventDefault(); this.finishInline(true); }
    });
    ta.addEventListener('blur', () => setTimeout(() => { if (this.inline && this.inline.ta === ta && document.activeElement !== ta && !document.querySelector('.menu')) this.finishInline(); }, 120));
    ta.focus();
    ta.setSelectionRange(0, ta.value.length);
    this.updateProps();
    this.drawOverlay(it.page);
  }
  styleInline() {
    const inl = this.inline; if (!inl) return;
    const it = inl.item, ta = inl.ta;
    const fam = this.textFamily(it);
    const m = measure(ta.value || ' ', it.size, it.font, it.bold, fam);
    const minW = it.cover ? it.cover.right - it.cover.left : 40;
    Object.assign(ta.style, {
      left: it.x * this.scale + 'px', top: (it.y + (this.textAscent(it) - ascent(it.font, it.bold)) * it.size) * this.scale - 1 + 'px',
      width: Math.max(minW, m.w + it.size) * this.scale + 'px', height: m.h * this.scale + 4 + 'px',
      font: cssFont(it.font, it.bold, it.size * this.scale, fam), lineHeight: LINE, color: hexColor(it.color),
      background: hexColor(it.cover ? it.cover.bg ?? 0xffffff : 0xffffff),
    });
  }
  finishInline(cancel) {
    const inl = this.inline; if (!inl) return;
    this.inline = null;
    const it = inl.item;
    const text = cancel ? inl.before : inl.ta.value.replace(/\r/g, '');
    inl.ta.remove();
    if (cancel && inl.isNew) { this.items = this.items.filter((x) => x !== it); this.undo.pop(); }
    else if (!text.trim() && !it.cover) { this.items = this.items.filter((x) => x !== it); this.sel = null; }
    else if (text !== it.text || inl.isNew) {
      if (!inl.isNew && !it.cover) this.snapshot();
      it.text = text;
    } else if (it.cover && text === it.text && inl.before === text && this.items[this.items.length - 1] === it && this.undo.length && !this.wasEdited(it)) {
      // opened a line and changed nothing: forget it
      this.items = this.items.filter((x) => x !== it); this.undo.pop(); this.sel = null;
    }
    this.changed(it.page);
    this.updateProps();
    this.pagesEl.focus({ preventScroll: true });
  }
  wasEdited(it) { return it.size !== it.cover.size || it.useOwn === false; }

  // ---------- pictures ----------
  async addImageBytes(bytes, page, x, y) {
    bytes = await toPngOrJpg(bytes);
    const bmp = await createImageBitmap(new Blob([bytes]));
    const id = 'img' + nid();
    this.images.set(id, { bytes, bmp, w: bmp.width, h: bmp.height });
    const ps = this.vdoc.sizes[page];
    let w = bmp.width * 0.75, hgt = bmp.height * 0.75; // 96 dpi pixels → points
    const max = Math.min(ps.width, ps.height) * 0.6;
    if (w > max || hgt > max) { const f = max / Math.max(w, hgt); w *= f; hgt *= f; }
    if (x == null) { const vis = this.visibleCenter(page); x = vis[0] - w / 2; y = vis[1] - hgt / 2; }
    this.setToolQuiet('SELECT');
    return this.add({ type: 'image', page, img: id, x, y, w, h: hgt, alpha: 1 });
  }
  setToolQuiet(t) { this.tool = t; for (const [k, b] of Object.entries(this.toolBtns)) b.classList.toggle('on', k === t); this.body.className = 'doc-body tool-' + t; }
  visibleCenter(page) {
    const el = this.pageEls.get(page), s = this.vdoc.sizes[page];
    const top = Math.max(0, (this.pagesEl.scrollTop - el.offsetTop) / this.scale), bottom = Math.min(s.height, (this.pagesEl.scrollTop + this.pagesEl.clientHeight - el.offsetTop) / this.scale);
    return [s.width / 2, Math.max(40, Math.min(s.height - 40, (top + bottom) / 2))];
  }
  async pickImage(page, x, y) {
    const files = await window.folio.dialogOpen({ title: 'Choose a picture', filters: [{ name: 'Pictures', extensions: ['png', 'jpg', 'jpeg', 'gif', 'bmp', 'webp'] }] });
    if (!files.length) { this.setToolQuiet('SELECT'); this.updateProps(); return; }
    const it = await this.addImageBytes(await window.folio.fsRead(files[0]), page ?? this.cur);
    if (x != null) { it.x = x - it.w / 2; it.y = y - it.h / 2; this.changed(it.page); }
  }
  /** Draw (or reuse) your signature and place it as a picture. */
  async signature() {
    this.finishInline();
    const saved = S.settings.signature;
    const W = 560, H = 200;
    const c = h('canvas', { width: W * 2, height: H * 2, style: { width: W + 'px', height: H + 'px', background: '#fff', borderRadius: '12px', border: '1px solid var(--line2)', cursor: 'crosshair', touchAction: 'none', display: 'block' } });
    const g = c.getContext('2d'); g.scale(2, 2); g.lineCap = 'round'; g.lineJoin = 'round';
    let color = 0x1a237e, strokes = [], cur = null;
    const redraw = () => { g.clearRect(0, 0, W, H); g.strokeStyle = '#ccc'; g.lineWidth = 1; g.beginPath(); g.moveTo(30, H - 50); g.lineTo(W - 30, H - 50); g.stroke();
      g.strokeStyle = hexColor(color); g.lineWidth = 2.6; for (const s2 of strokes) { g.beginPath(); s2.forEach(([x, y], k) => (k ? g.lineTo(x, y) : g.moveTo(x, y))); if (s2.length === 1) g.lineTo(s2[0][0] + 0.1, s2[0][1]); g.stroke(); } };
    redraw();
    c.addEventListener('pointerdown', (e) => { c.setPointerCapture(e.pointerId); cur = [[e.offsetX, e.offsetY]]; strokes.push(cur); redraw(); });
    c.addEventListener('pointermove', (e) => { if (cur) { cur.push([e.offsetX, e.offsetY]); redraw(); } });
    c.addEventListener('pointerup', () => { cur = null; });
    const colors = h('div.row', {}, [0x000000, 0x1a237e, 0x1565c0].map((col) => h('button.swatch', { style: { background: hexColor(col) }, onclick: () => { color = col; redraw(); } })),
      h('div.grow'), btn('Clear', () => { strokes = []; redraw(); }));
    const content = h('div', {}, h('p.muted', { style: { marginTop: 0 } }, 'Sign with your mouse, pen or touch screen.'), c, h('div', { style: { marginTop: '10px' } }, colors),
      saved ? h('div', { style: { marginTop: '12px' } }, h('div.muted', { style: { fontSize: '12.5px', marginBottom: '6px' } }, 'Or use your saved signature:'),
        h('button.chip', { style: { height: 'auto', padding: '6px' }, onclick: () => { content.__useSaved = true; content.closest('.modal').__close('saved'); } }, h('img', { src: saved, style: { height: '50px' } }))) : null);
    const r = await modal({ title: 'Signature', content, width: 620, buttons: [{ label: 'Cancel', value: null }, { label: 'Place signature', primary: true, onClick: () => (strokes.length ? 'new' : false) }] });
    if (!r) return;
    let dataUrl = saved;
    if (r === 'new') {
      const xs = strokes.flat().map((p) => p[0]), ys = strokes.flat().map((p) => p[1]);
      const x0 = Math.max(0, Math.min(...xs) - 6), y0 = Math.max(0, Math.min(...ys) - 6), x1 = Math.min(W, Math.max(...xs) + 6), y1 = Math.min(H, Math.max(...ys) + 6);
      const out = document.createElement('canvas'); out.width = (x1 - x0) * 3; out.height = (y1 - y0) * 3;
      const o = out.getContext('2d'); o.scale(3, 3); o.translate(-x0, -y0); o.lineCap = 'round'; o.lineJoin = 'round'; o.strokeStyle = hexColor(color); o.lineWidth = 2.6;
      for (const s2 of strokes) { o.beginPath(); s2.forEach(([x, y], k) => (k ? o.lineTo(x, y) : o.moveTo(x, y))); if (s2.length === 1) o.lineTo(s2[0][0] + 0.1, s2[0][1]); o.stroke(); }
      dataUrl = out.toDataURL('image/png');
      const { setSettings } = await import('./state.js'); await setSettings({ signature: dataUrl });
    }
    const bytes = Uint8Array.from(atob(dataUrl.split(',')[1]), (ch) => ch.charCodeAt(0));
    const it = await this.addImageBytes(bytes, this.cur);
    const f = 160 / it.w; it.w *= f; it.h *= f; const [cx, cy] = this.visibleCenter(this.cur); it.x = cx - it.w / 2; it.y = cy - it.h / 2;
    this.changed(it.page);
    toast('Signature placed: drag it where you want it');
  }
  resetImage(it) { const im = this.images.get(it.img); if (!im) return; this.snapshot(); const r = im.h / im.w; it.h = it.w * r; this.changed(it.page); }

  // ---------- clipboard ----------
  async copySel(cut) {
    const it = this.selected(); if (!it) return false;
    let png = null, text = it.type === 'text' ? it.text : '';
    if (it.type === 'image') png = this.images.get(it.img).bytes;
    else {
      const b = this.bounds(it), k = 3;
      const c = document.createElement('canvas'); c.width = Math.max(1, Math.ceil(b.w * k)); c.height = Math.max(1, Math.ceil(b.h * k));
      const g = c.getContext('2d'); g.setTransform(k, 0, 0, k, -b.x * k, -b.y * k);
      const tmp = { ...it, cover: null }; this.drawItem(g, tmp);
      if (it.type !== 'text') png = new Uint8Array(await (await new Promise((r) => c.toBlob(r, 'image/png'))).arrayBuffer());
    }
    const payload = clone(it);
    if (it.type === 'image') payload.imgData = Array.from(this.images.get(it.img).bytes);
    await window.folio.clipWriteItems({ json: JSON.stringify([payload]), text, png: png && it.type !== 'text' ? png : null });
    if (cut) this.deleteSel(); else toast(it.type === 'text' ? 'Copied: paste it here, or as text in any app' : 'Copied: paste it here, or as a picture in any app');
    return true;
  }
  async onPaste(clip) {
    this.finishInline();
    const page = this.cur;
    if (clip.items && clip.items.length) {
      this.snapshot();
      let last;
      for (const raw of clip.items) {
        const it = clone(raw); delete it.cover; delete it.sourceKey; it.id = nid();
        if (it.imgData) { const bytes = Uint8Array.from(it.imgData); delete it.imgData; const bmp = await createImageBitmap(new Blob([bytes])); const id = 'img' + nid(); this.images.set(id, { bytes, bmp, w: bmp.width, h: bmp.height }); it.img = id; }
        if (it.page === page) this.offsetItem(it, 12, 12);
        else { // paste onto the page you are looking at, same place
          it.page = page;
        }
        if (it.type === 'text' && it.pdfFontRes) { it.pdfFontRes = null; it.useOwn = false; }
        this.items.push(it); last = it;
      }
      this.sel = last.id; this.changed(page); this.updateProps();
      return;
    }
    if (clip.image) { await this.addImageBytes(clip.image, page); toast('Picture pasted. Drag to move, drag the corner to resize'); return; }
    if (clip.files && clip.files.length) {
      const f = clip.files.find((p) => /\.(png|jpe?g|gif|bmp|webp)$/i.test(p));
      if (f) { await this.addImageBytes(await window.folio.fsRead(f), page); return; }
      const pdf = clip.files.find((p) => /\.pdf$/i.test(p));
      if (pdf) { this.insertPdf(pdf); return; }
    }
    if (clip.text && clip.text.trim()) {
      const [cx, cy] = this.visibleCenter(page);
      const text = clip.text.replace(/\r/g, '').trimEnd();
      const m = measure(text, this.style.size, this.style.font, this.style.bold);
      const ps = this.vdoc.sizes[page];
      this.setToolQuiet('SELECT');
      this.add({ type: 'text', page, x: Math.max(20, Math.min(ps.width - m.w - 10, cx - m.w / 2)), y: cy - m.h / 2, text, size: this.style.size, color: this.style.color, font: this.style.font, bold: this.style.bold });
      toast('Text pasted');
      return;
    }
    toast('The clipboard is empty');
  }
  async pasteFromButton() {
    const clip = await window.folio.clipRead();
    const items = await window.folio.clipReadItems();
    this.onPaste({ ...clip, items: items ? JSON.parse(items) : null });
  }

  contextMenu(page, x, y, it, at) {
    const items = [];
    if (it) {
      if (it.type === 'text') items.push({ label: 'Change text', icon: 'edit', onClick: () => this.startInline(it) });
      items.push({ label: 'Copy', icon: 'copy', key: 'Ctrl+C', onClick: () => this.copySel() }, { label: 'Cut', icon: 'copy', key: 'Ctrl+X', onClick: () => this.copySel(true) },
        { label: 'Duplicate', icon: 'duplicate', key: 'Ctrl+D', onClick: () => this.duplicateSel() },
        { label: 'Bring to front', icon: 'front', onClick: () => this.reorder(1) }, { label: 'Send to back', icon: 'backward', onClick: () => this.reorder(-1) }, '-',
        { label: 'Delete', icon: 'del', key: 'Delete', onClick: () => this.deleteSel() });
    } else {
      const l = this.lineAt(page, x, y);
      if (l) items.push({ label: 'Change this text', icon: 'textEdit', onClick: () => this.editLine(page, l) }, { label: 'Copy this line', icon: 'copy', onClick: () => { window.folio.clipWriteText(l.text); toast('Copied'); } }, '-');
      items.push({ label: 'Paste', icon: 'paste', key: 'Ctrl+V', onClick: () => this.pasteFromButton() },
        { label: 'Add text here', icon: 'textBox', onClick: () => { const it2 = this.add({ type: 'text', page, x, y: y - this.style.size * 0.6, text: '', size: this.style.size, color: this.style.color, font: this.style.font, bold: this.style.bold }); this.startInline(it2, true); } },
        { label: 'Add picture here…', icon: 'image', onClick: () => this.pickImage(page, x, y) }, '-',
        ...this.pageMenuItems());
    }
    menu(items, at);
  }

  // ---------- pages ----------
  pageMenuItems() {
    const p = this.cur;
    return [
      { header: `Page ${p + 1} of ${this.n}` },
      { label: 'Add a blank page after this one', icon: 'pageAdd', onClick: () => this.structural('Adding a page…', (d) => { const src = d.getPage(p); const { width, height } = src.getSize(); d.insertPage(p + 1, [width, height]); }, p + 1) },
      { label: 'Duplicate this page', icon: 'duplicate', onClick: () => this.structural('Duplicating…', async (d) => { const [cp] = await d.copyPages(d, [p]); d.insertPage(p + 1, cp); }, p + 1) },
      { label: 'Rotate right', icon: 'rotate', onClick: () => this.structural('Rotating…', (d, { degrees }) => { const pg = d.getPage(p); pg.setRotation(degrees(((pg.getRotation().angle || 0) + 90) % 360)); }, p) },
      { label: 'Rotate left', icon: 'rotate', onClick: () => this.structural('Rotating…', (d, { degrees }) => { const pg = d.getPage(p); pg.setRotation(degrees(((pg.getRotation().angle || 0) + 270) % 360)); }, p) },
      { label: 'Move page up', icon: 'up', disabled: p === 0, onClick: () => this.movePage(p, p - 1) },
      { label: 'Move page down', icon: 'down', disabled: p >= this.n - 1, onClick: () => this.movePage(p, p + 1) },
      { label: 'Insert pages from another PDF…', icon: 'insert', onClick: () => this.insertPdf() },
      { label: 'Insert pictures as pages…', icon: 'images', onClick: () => this.insertPictures() },
      { label: 'Save this page as a new PDF…', icon: 'saveAs', onClick: () => this.extractPage() },
      { label: 'Delete this page', icon: 'pageDel', disabled: this.n <= 1, onClick: () => this.deletePage() },
    ];
  }
  pageMenu(at) { menu(this.pageMenuItems(), at); }

  /** Burns pending items into the PDF, then changes the pages. Undo restores the previous PDF. */
  async structural(label, op, goTo) {
    this.finishInline();
    await withBusy(label, async () => {
      const before = { items: clone(this.items), bytes: this.bytes };
      let bytes = this.items.length ? await this.burn(this.bytes) : this.bytes;
      bytes = await modifyPages(bytes, op);
      this.undo.push(before); this.redo = [];
      this.bytes = bytes; this.items = []; this.sel = null; this.dirty = true;
      if (goTo != null) this.cur = goTo;
      await this.reload();
      this.updateButtons(); this.updateProps();
    });
  }
  movePage(from, to) {
    if (to < 0 || to >= this.n) return;
    return this.structural('Moving the page…', async (d) => { const pg = d.getPage(from); d.removePage(from); d.insertPage(to, pg); }, to);
  }
  async deletePage() {
    if (!(await confirmBox(`Delete page ${this.cur + 1}?`, 'You can undo this with Ctrl+Z until you close the editor.', 'Delete page', true))) return;
    const p = this.cur;
    this.structural('Deleting the page…', (d) => d.removePage(p), Math.max(0, p - 1));
  }
  async insertPdf(path) {
    if (!path) { const f = await window.folio.dialogOpen({ title: 'Insert pages from a PDF', filters: [{ name: 'PDF', extensions: ['pdf'] }] }); path = f[0]; }
    if (!path) return;
    const src = await window.folio.fsRead(path);
    const p = this.cur;
    this.structural('Inserting pages…', async (d, { PDFDocument }) => {
      const s = await PDFDocument.load(src, { ignoreEncryption: true });
      const pages = await d.copyPages(s, s.getPageIndices());
      pages.forEach((pg, k) => d.insertPage(p + 1 + k, pg));
    }, p + 1);
  }
  async insertPictures() {
    const files = await window.folio.dialogOpen({ title: 'Insert pictures as pages', multi: true, filters: [{ name: 'Pictures', extensions: ['png', 'jpg', 'jpeg', 'gif', 'bmp', 'webp'] }] });
    if (!files.length) return;
    const { imagesToPdf } = await import('./pdfengine.js');
    const pdf = await imagesToPdf(await Promise.all(files.map(async (f) => toPngOrJpg(await window.folio.fsRead(f)))));
    const p = this.cur;
    this.structural('Inserting pictures…', async (d, { PDFDocument }) => {
      const s = await PDFDocument.load(pdf);
      const pages = await d.copyPages(s, s.getPageIndices());
      pages.forEach((pg, k) => d.insertPage(p + 1 + k, pg));
    }, p + 1);
  }
  async extractPage() {
    const out = await window.folio.dialogSave({ title: 'Save this page as a new PDF', defaultPath: await window.folio.fsUnique(dirName(this.path), `${baseName(this.path)} - page ${this.cur + 1}`, 'pdf') });
    if (!out) return;
    const bytes = this.items.length ? await this.burn(this.bytes) : this.bytes;
    const { PDFDocument } = window.PDFLib;
    const src = await PDFDocument.load(bytes, { ignoreEncryption: true });
    const d = await PDFDocument.create();
    const [pg] = await d.copyPages(src, [this.cur]); d.addPage(pg);
    await window.folio.fsWrite(out, await d.save());
    toast('Saved ' + fileName(out));
  }

  // ---------- saving ----------
  async burn(bytes) {
    const items = this.items.map((it) => ({ ...it, pdfFontRes: it.useOwn === false ? null : it.pdfFontRes }));
    return saveItems(bytes, items, {
      fontBytes, ascentOf: (f, b) => ascent(f, b), lineHeight: LINE,
      imageBytes: async (it) => this.images.get(it.img).bytes,
    });
  }
  async save(target) {
    this.finishInline();
    const dest = target || this.path;
    try {
      await withBusy('Saving…', async () => {
        const bytes = this.items.length ? await this.burn(this.bytes) : this.bytes;
        await window.folio.fsWrite(dest, bytes);
        this.bytes = bytes; this.items = []; this.sel = null; this.undo = []; this.redo = []; this.dirty = false;
        if (dest !== this.path) { this.path = dest; window.folio.appSetTitle(baseName(dest) + ' – Editing – PDF Folio'); }
        await this.reload(true);
      });
      this.updateButtons(); this.updateProps();
      toast('Saved');
      return true;
    } catch (e) { console.error(e); toast('Could not save: ' + (e.message || e), 5000); return false; }
  }
  async saveAs() {
    const out = await window.folio.dialogSave({ title: 'Save as', defaultPath: await window.folio.fsUnique(dirName(this.path), baseName(this.path) + ' (edited)', 'pdf') });
    if (out) await this.save(out);
  }
  async close(toReader) {
    if (toReader) { if (await this.canLeave()) { this.dirty = false; S.nav.viewer(this.path, { page: this.cur }); } return; }
    S.nav.library();
  }

  // ---------- AI ----------
  async toggleAi(force) {
    const show = force != null ? force : this.aiEl.classList.contains('hidden');
    this.aiEl.classList.toggle('hidden', !show);
    this.aiBtn.classList.toggle('on', show);
    if (show && !this.ai) { this.ai = new AiPanel(this, this.aiEl); await this.ai.init(this.opts.prompt, this.opts.sourceText); }
    if (show) this.ai.focus();
    setTimeout(() => this.fitZoom(), 0);
  }
  /** New pages from the AI: the PDF file is replaced; your own items stay on top. */
  async replaceFromAi(bytes) {
    this.undo.push({ items: clone(this.items), bytes: this.bytes }); this.redo = [];
    this.bytes = bytes;
    await window.folio.fsWrite(this.path, bytes);
    await this.reload(true);
    this.updateButtons();
  }

  // ---------- keys ----------
  onKey(e, k, typing) {
    if (k === 'Ctrl+S') { this.save(); return true; }
    if (k === 'Ctrl+Shift+S') { this.saveAs(); return true; }
    if (k === 'Ctrl+J') { this.toggleAi(); return true; }
    if (k === 'F1') { import('./settings.js').then((m) => m.shortcutsDialog()); return true; }
    if (typing) return false;
    if (k === 'Ctrl+Z') { this.doUndo(); return true; }
    if (k === 'Ctrl+Y' || k === 'Ctrl+Shift+Z') { this.doRedo(); return true; }
    if (k === 'Ctrl+C') { this.copySel(); return true; }
    if (k === 'Ctrl+X') { this.copySel(true); return true; }
    if (k === 'Ctrl+D') { this.duplicateSel(); return true; }
    if (k === 'Ctrl+=' || k === 'Ctrl++' || k === 'Ctrl+Shift++') { this.setZoom(this.scale * 1.2); return true; }
    if (k === 'Ctrl+-') { this.setZoom(this.scale / 1.2); return true; }
    if (k === 'Ctrl+0') { this.fitZoom(true); return true; }
    if (k === 'Delete' || k === 'Backspace') { if (this.sel) this.deleteSel(); return true; }
    if (k === 'Escape') { if (this.drag) { this.drag = null; this.redrawAll(); } else if (this.sel) { this.sel = null; this.updateProps(); this.redrawAll(); } else if (this.tool !== 'SELECT') this.setTool('SELECT'); else this.close(); return true; }
    if (k === 'Enter' || k === 'F2') { const it = this.selected(); if (it && it.type === 'text') { this.startInline(it); return true; } }
    const arrows = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1], 'Shift+ArrowLeft': [-10, 0], 'Shift+ArrowRight': [10, 0], 'Shift+ArrowUp': [0, -10], 'Shift+ArrowDown': [0, 10] };
    if (arrows[k] && this.sel) {
      const it = this.selected();
      if (!this.nudging) { this.snapshot(); this.nudging = true; }
      clearTimeout(this.nudgeT); this.nudgeT = setTimeout(() => { this.nudging = false; }, 600);
      this.offsetItem(it, arrows[k][0], arrows[k][1]); this.changed(it.page); return true;
    }
    if (k === 'PageDown') { this.scrollToPage(Math.min(this.n - 1, this.cur + 1)); return true; }
    if (k === 'PageUp') { this.scrollToPage(Math.max(0, this.cur - 1)); return true; }
    if (k === 'G') { this.signature(); return true; }
    const tool = TOOLS.find((t) => t[3] === k);
    if (tool) { this.setTool(tool[0]); return true; }
    return false;
  }
  dropLabel() { return 'Drop a picture to place it on the page, or a PDF to insert its pages'; }
  async onDropFiles(paths) {
    for (const p of paths) {
      if (/\.(png|jpe?g|gif|bmp|webp)$/i.test(p)) await this.addImageBytes(await window.folio.fsRead(p), this.cur);
      else if (/\.pdf$/i.test(p)) await this.insertPdf(p);
    }
  }
}

function segDist(x, y, a, b) {
  const dx = b[0] - a[0], dy = b[1] - a[1];
  const l2 = dx * dx + dy * dy;
  let t = l2 ? ((x - a[0]) * dx + (y - a[1]) * dy) / l2 : 0;
  t = Math.max(0, Math.min(1, t));
  return Math.hypot(x - (a[0] + t * dx), y - (a[1] + t * dy));
}
function simplify(pts, tol) {
  if (pts.length < 3) return pts;
  const out = [pts[0]];
  for (let i = 1; i < pts.length - 1; i++) { const l = out[out.length - 1]; if (Math.hypot(pts[i][0] - l[0], pts[i][1] - l[1]) >= tol) out.push(pts[i]); }
  out.push(pts[pts.length - 1]);
  return out;
}
