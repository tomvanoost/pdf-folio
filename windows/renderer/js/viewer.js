// Reader: single page, two pages side by side, or continuous scroll; zoom, search, bookmarks,
// contents, page thumbnails, read aloud, reading colours, text selection with Ctrl+C.
import { S, saveStore, setSettings, progress, saveProgress, bookmarks, toggleBookmark, markOpened, baseName, fileName, dirName } from './state.js';
import { h, icon, ibtn, btn, toast, menu, modal, prompt, withBusy, debounce } from './ui.js';
import { openPdf } from './pdfview.js';
import { PdfFile } from './pdfengine.js';
import * as structure from './structure.js';
import { ReadAloud, voices } from './tts.js';
import { offerVoice } from './voices.js';
import { VIEW_MODES, THEMES } from './settings.js';

const fold = (s) => s.normalize('NFD').replace(/\p{M}+/gu, '').toLowerCase();

export class Viewer {
  constructor(path, opts = {}) { this.path = path; this.opts = opts; this.zoom = 'fit'; this.cur = 0; this.side = null; this.matches = []; this.mi = -1; this.rendered = new Map(); }

  async mount(root) {
    this.el = h('div.screen.viewer');
    root.append(this.el);
    window.folio.appSetTitle(baseName(this.path) + ' – PDF Folio');
    try {
      this.bytes = await window.folio.fsRead(this.path);
      this.doc = await (await openPdf(this.bytes.slice())).init();
    } catch (e) {
      this.el.append(h('div.topbar', {}, ibtn('back', 'Back to library', () => S.nav.library())), h('div.empty', {}, icon('pdf', 48), h('h3', {}, 'This PDF could not be opened'), h('div', {}, String(e.message || e))));
      return;
    }
    this.n = this.doc.pageCount;
    markOpened(this.path);
    const pr = progress(this.path);
    this.cur = this.opts.page != null ? this.opts.page : pr && pr.total === this.n ? Math.min(pr.page, this.n - 1) : 0;
    this.build();
    this.layout();
    addEventListener('resize', this.onResize = debounce(() => this.layout(true), 120));
  }
  unmount() {
    removeEventListener('resize', this.onResize);
    this.reader && this.reader.stop();
    this.doc && this.doc.destroy();
    this.dead = true;
  }

  // ---------- UI ----------
  build() {
    this.pageInput = h('input.page-input', { value: this.cur + 1, onkeydown: (e) => { if (e.key === 'Enter') { this.go(+this.pageInput.value - 1); this.pagesEl.focus(); } } });
    this.zoomLbl = h('button.zoom-label', { title: 'Zoom', onclick: (e) => this.zoomMenu(e.currentTarget) }, '100%');
    this.modeBtns = Object.fromEntries([['SINGLE', 'single', 'Single page', '1'], ['DOUBLE', 'double', 'Two pages side by side', '2'], ['SCROLL', 'scroll', 'Continuous scroll', '3']]
      .map(([m, ic, t, k]) => [m, ibtn(ic, t, () => this.setMode(m), { key: k })]));
    this.bmBtn = ibtn('bookmark', 'Bookmark this page', () => this.toggleBm(), { key: 'Ctrl+D' });
    this.readBtn = ibtn('speak', 'Read aloud', () => this.toggleRead(), { key: 'R' });
    this.sideBtn = ibtn('sidebar', 'Contents, bookmarks and pages', () => this.toggleSide());
    this.el.append(h('div.topbar', {},
      ibtn('back', 'Back to library', () => S.nav.library(), { key: 'Esc' }),
      h('div.title', {}, baseName(this.path)),
      h('div.grow'),
      this.sideBtn, h('div.sep'),
      ibtn('chevL', 'Previous page', () => this.step(-1), { key: '←' }), this.pageInput, h('span.muted', {}, `/ ${this.n}`), ibtn('chevR', 'Next page', () => this.step(1), { key: '→' }),
      h('div.sep'),
      ibtn('zoomOut', 'Zoom out', () => this.zoomBy(1 / 1.2), { key: 'Ctrl+−' }), this.zoomLbl, ibtn('zoomIn', 'Zoom in', () => this.zoomBy(1.2), { key: 'Ctrl++' }),
      h('div.sep'), ...Object.values(this.modeBtns), h('div.sep'),
      ibtn('search', 'Search', () => this.openFind(), { key: 'Ctrl+F' }), this.bmBtn, this.readBtn,
      ibtn('theme', 'Reading colours', (e) => this.themeMenu(e.currentTarget)),
      h('div.sep'),
      btn('Edit', () => this.edit(), { icon: 'edit', tonal: true, title: 'Edit (Ctrl+E)' }),
      ibtn('dots', 'More', (e) => this.moreMenu(e.currentTarget))));
    this.sideEl = h('div.side.hidden');
    this.inner = h('div.pages-inner');
    this.pagesEl = h('div.pages', { tabindex: 0 }, this.inner);
    this.pagesEl.addEventListener('scroll', () => this.onScroll());
    this.pagesEl.addEventListener('wheel', (e) => this.onWheel(e), { passive: false });
    this.readbar = h('div.readbar.hidden');
    this.el.append(h('div.doc-body', {}, this.sideEl, this.pagesEl), this.readbar);
    this.applyTheme();
    setTimeout(() => this.pagesEl.focus(), 0);
  }

  get mode() {
    const m = S.settings.viewMode || 'AUTO';
    if (m === 'AUTO') return this.pagesEl && this.pagesEl.clientWidth > this.pagesEl.clientHeight * 1.25 && this.n > 1 ? 'DOUBLE' : 'SINGLE';
    return m;
  }
  /** Pages shown together with page i (two-page view: cover alone, then 2-3, 4-5, …). */
  spreadOf(i) {
    if (this.mode !== 'DOUBLE') return [i];
    if (i === 0) return [0];
    const a = i % 2 === 1 ? i : i - 1;
    return a + 1 < this.n ? [a, a + 1] : [a];
  }

  scaleFor(pages) {
    const W = this.pagesEl.clientWidth - 48, H = this.pagesEl.clientHeight - 48;
    const sw = pages.reduce((s, p) => s + this.doc.sizes[p].width, 0) + (pages.length - 1) * 14;
    const sh = Math.max(...pages.map((p) => this.doc.sizes[p].height));
    if (this.zoom === 'fit') return this.mode === 'SCROLL' ? Math.min(W / sw, 1.6) : Math.max(0.1, Math.min(W / sw, H / sh));
    if (this.zoom === 'width') return W / sw;
    return this.zoom;
  }

  layout(keep) {
    if (this.dead) return;
    const mode = this.mode;
    for (const [m, b] of Object.entries(this.modeBtns)) b.classList.toggle('on', m === mode);
    this.inner.replaceChildren();
    this.rendered.clear();
    this.pageEls = new Map();
    this.observer && this.observer.disconnect();
    this.observer = new IntersectionObserver((ents) => {
      for (const e of ents) { const i = +e.target.dataset.i; if (e.isIntersecting) this.visible.add(i); else this.visible.delete(i); }
      this.renderVisible();
    }, { root: this.pagesEl, rootMargin: '600px 0px' });
    this.visible = new Set();
    if (mode === 'SCROLL') {
      this.scale = this.scaleFor([this.widestPage()]);
      for (let i = 0; i < this.n; i++) this.inner.append(this.pageEl(i));
      requestAnimationFrame(() => this.scrollToPage(this.cur, false));
    } else {
      const sp = this.spreadOf(this.cur);
      this.scale = this.scaleFor(sp);
      const row = h('div.spread', {}, sp.map((i) => this.pageEl(i)));
      this.inner.append(row);
      this.inner.style.minHeight = '100%'; this.inner.style.justifyContent = 'center';
      this.pagesEl.scrollTop = 0;
    }
    if (mode === 'SCROLL') { this.inner.style.minHeight = ''; this.inner.style.justifyContent = ''; }
    this.zoomLbl.textContent = Math.round(this.scale * 100) + '%';
    this.updateChrome();
  }
  widestPage() { let w = 0, k = 0; for (let i = 0; i < Math.min(this.n, 50); i++) if (this.doc.sizes[i].width > w) { w = this.doc.sizes[i].width; k = i; } return k; }

  pageEl(i) {
    const s = this.doc.sizes[i];
    const el = h('div.page', { style: { width: s.width * this.scale + 'px', height: s.height * this.scale + 'px' } },
      h('canvas.pdf'), h('div.textLayer'), h('div.hls'), h('div.pnum', {}, i + 1));
    el.dataset.i = i;
    el.style.setProperty('--scale-factor', this.scale);
    this.pageEls.set(i, el);
    this.observer.observe(el);
    return el;
  }

  renderVisible() {
    clearTimeout(this.rvTimer);
    this.rvTimer = setTimeout(async () => {
      for (const i of [...this.visible].sort((a, b) => Math.abs(a - this.cur) - Math.abs(b - this.cur))) {
        if (this.rendered.get(i) === this.scale) continue;
        const el = this.pageEls.get(i); if (!el) continue;
        this.rendered.set(i, this.scale);
        const scale = this.scale;
        try {
          await this.doc.render(i, scale, el.querySelector('canvas.pdf'));
          if (scale !== this.scale || this.dead) continue;
          await this.doc.textLayer(i, el.querySelector('.textLayer'), scale);
          this.drawHighlights(i);
        } catch (e) { console.warn(e); }
      }
    }, 30);
  }

  updateChrome() {
    this.pageInput.value = this.cur + 1;
    const bm = bookmarks(this.path).includes(this.cur);
    this.bmBtn.replaceChildren(icon(bm ? 'bookmarkOn' : 'bookmark', 20));
    this.bmBtn.classList.toggle('on', bm);
    saveProgress(this.path, this.cur, this.n);
    if (this.side) this.markSideCurrent();
  }

  go(i, fromScroll) {
    i = Math.max(0, Math.min(this.n - 1, i | 0));
    if (this.mode === 'SCROLL') {
      this.cur = i;
      if (!fromScroll) this.scrollToPage(i);
      this.updateChrome();
    } else {
      const old = this.spreadOf(this.cur).join(',');
      this.cur = i;
      if (this.spreadOf(i).join(',') !== old) this.layout(); else this.updateChrome();
    }
  }
  step(d) {
    if (this.mode === 'DOUBLE') {
      const sp = this.spreadOf(this.cur);
      return this.go(d > 0 ? sp[sp.length - 1] + 1 : sp[0] - 1);
    }
    this.go(this.cur + d);
  }
  scrollToPage(i, smooth) {
    const el = this.pageEls.get(i); if (!el) return;
    this.pagesEl.scrollTo({ top: el.offsetTop - 16, behavior: smooth ? 'smooth' : 'auto' });
  }
  onScroll() {
    if (this.mode !== 'SCROLL') return;
    const mid = this.pagesEl.scrollTop + this.pagesEl.clientHeight * 0.35;
    // the last page whose top is above the line at 35% of the window
    let k = 0;
    for (const [i, el] of this.pageEls) { if (el.offsetTop <= mid) k = i; else break; }
    if (k !== this.cur) { this.cur = k; this.updateChrome(); }
  }
  onWheel(e) {
    if (e.ctrlKey) { e.preventDefault(); this.zoomBy(e.deltaY < 0 ? 1.1 : 1 / 1.1, e); return; }
    if (this.mode === 'SCROLL') return;
    const el = this.pagesEl;
    const atBottom = el.scrollTop + el.clientHeight >= el.scrollHeight - 2, atTop = el.scrollTop <= 0;
    if ((e.deltaY > 0 && atBottom) || (e.deltaY < 0 && atTop)) {
      e.preventDefault();
      const now = Date.now();
      if (now - (this.lastFlip || 0) < 350) return;
      this.lastFlip = now;
      this.step(e.deltaY > 0 ? 1 : -1);
      if (e.deltaY < 0) requestAnimationFrame(() => { el.scrollTop = el.scrollHeight; });
    }
  }

  setMode(m) { setSettings({ viewMode: m }).then(() => { this.zoom = 'fit'; this.layout(); }); }
  zoomBy(f) {
    const cur = this.scale;
    this.zoom = Math.max(0.2, Math.min(5, cur * f));
    const keepPage = this.cur;
    const ratio = this.pagesEl.scrollTop / Math.max(1, this.pagesEl.scrollHeight);
    this.layout();
    if (this.mode === 'SCROLL') { this.cur = keepPage; this.pagesEl.scrollTop = ratio * this.pagesEl.scrollHeight; }
  }
  zoomMenu(at) {
    menu([{ label: 'Fit page', key: 'Ctrl+0', onClick: () => { this.zoom = 'fit'; this.layout(); } }, { label: 'Fit width', onClick: () => { this.zoom = 'width'; this.layout(); } }, '-',
      ...[0.5, 0.75, 1, 1.25, 1.5, 2, 3].map((z) => ({ label: Math.round(z * 100) + '%', onClick: () => { this.zoom = z; this.layout(); } }))], at);
  }
  themeMenu(at) {
    menu(THEMES.map(([k, l]) => ({ label: l, checked: S.settings.theme === k, onClick: async () => { await setSettings({ theme: k }); this.applyTheme(); } })), at);
  }
  applyTheme() { this.pagesEl.className = 'pages theme-' + (S.settings.theme || 'NORMAL'); }

  moreMenu(at) {
    menu([
      { label: 'Go to page…', icon: 'chevR', key: 'Ctrl+G', onClick: () => this.goDialog() },
      { label: 'Edit with AI', icon: 'sparkles', onClick: () => S.nav.editor(this.path, { ai: true, page: this.cur }) },
      { label: 'Recognize text (OCR)', icon: 'ocr', disabled: !S.info.hasNutrient, onClick: () => this.ocr() },
      '-',
      { label: 'Copy page as picture', icon: 'copy', key: 'Ctrl+Shift+C', onClick: () => this.copyPage() },
      { label: 'Copy all text of this page', icon: 'copy', onClick: () => this.copyPageText() },
      { label: 'Show in Explorer', icon: 'explorer', onClick: () => window.folio.shellShow(this.path) },
      { label: 'Open with another app (print…)', icon: 'print', onClick: () => window.folio.shellOpen(this.path) },
      '-',
      { label: 'Page layout', header: 'Page layout' },
      ...VIEW_MODES.map(([k, l]) => ({ label: l, checked: S.settings.viewMode === k, onClick: () => this.setMode(k) })),
    ], at);
  }
  async goDialog() {
    const v = await prompt('Go to page', `Page (1–${this.n})`, String(this.cur + 1), 'Go');
    if (v && +v) this.go(+v - 1);
  }
  edit() { S.nav.editor(this.path, { page: this.cur }); }

  async copyPage() {
    const c = await this.doc.thumbnail(this.cur, Math.min(2000, this.doc.sizes[this.cur].width * 2.5));
    const blob = await new Promise((r) => c.toBlob(r, 'image/png'));
    await window.folio.clipWriteImage(new Uint8Array(await blob.arrayBuffer()));
    toast(`Page ${this.cur + 1} copied as a picture. Paste it anywhere with Ctrl+V`);
  }
  async copyPageText() {
    const t = await this.doc.textItems(this.cur);
    await window.folio.clipWriteText(t.text);
    toast(t.text.trim() ? 'Text of this page copied' : 'This page has no text (try Recognize text)');
  }
  async ocr() {
    const ok = await modal({ title: 'Recognize text (OCR)', content: h('p.muted', {}, 'The PDF is sent to Nutrient, which finds the text in scanned pages (Dutch and English). You get a copy called "(OCR)" in which search, read aloud, copying and editing text work. Your original stays as it is. The free Nutrient plan puts a small "For Evaluation Purposes Only" mark on the pages.'),
      buttons: [{ label: 'Cancel', value: false }, { label: 'Recognize text', primary: true, value: true }] });
    if (!ok) return;
    try {
      const out = await withBusy('Recognizing text… this can take a minute', async () => {
        const o = await window.folio.fsUnique(dirName(this.path), baseName(this.path) + ' (OCR)', 'pdf');
        await window.folio.nutrientOcr(this.path, o); return o;
      });
      toast('Done: opened the copy with text');
      S.nav.viewer(out, { page: this.cur });
    } catch (e) { toast(e.message, 5000); }
  }

  // ---------- bookmarks / side panel ----------
  toggleBm() { const on = toggleBookmark(this.path, this.cur); toast(on ? `Bookmarked page ${this.cur + 1}` : 'Bookmark removed'); this.updateChrome(); if (this.side === 'bm') this.renderSide(); }
  toggleSide(tab) {
    if (this.side && (!tab || tab === this.side)) { this.side = null; this.sideEl.classList.add('hidden'); this.sideBtn.classList.remove('on'); }
    else { this.side = tab || this.side || 'toc'; this.sideEl.classList.remove('hidden'); this.sideBtn.classList.add('on'); this.renderSide(); }
    setTimeout(() => this.layout(), 0);
  }
  renderSide() {
    const tabs = [['toc', 'Contents'], ['bm', 'Bookmarks'], ['pages', 'Pages']];
    const body = h('div.side-body');
    this.sideEl.replaceChildren(h('div.side-tabs', {}, tabs.map(([k, l]) => h('button.chip', { class: this.side === k ? 'on' : '', onclick: () => { this.side = k; this.renderSide(); } }, l))), body);
    this.sideBody = body;
    if (this.side === 'bm') {
      const bms = bookmarks(this.path);
      if (!bms.length) body.append(h('div.ai-intro', {}, 'No bookmarks yet. Press Ctrl+D or the bookmark button to bookmark a page.'));
      for (const p of bms) body.append(h('button.toc-item', { onclick: () => this.go(p) }, h('span.pg', {}, p + 1), `Page ${p + 1}`));
    } else if (this.side === 'pages') {
      const grid = h('div.thumbs.single'); body.append(grid);
      const obs = new IntersectionObserver((ents) => ents.forEach(async (e) => {
        if (!e.isIntersecting) return; obs.unobserve(e.target);
        const i = +e.target.dataset.i;
        const c = await this.doc.thumbnail(i, 200); e.target.querySelector('.ph').replaceWith(c);
      }), { root: body, rootMargin: '200px' });
      for (let i = 0; i < this.n; i++) {
        const s = this.doc.sizes[i];
        const b = h('button.th', { onclick: () => this.go(i) }, h('div.ph', { style: { aspectRatio: `${s.width} / ${s.height}` } }), String(i + 1));
        b.dataset.i = i; grid.append(b); obs.observe(b);
      }
    } else {
      body.append(h('div.ai-intro', {}, 'Finding chapters…'));
      this.contents().then((list) => {
        if (this.side !== 'toc' || this.sideBody !== body) return;
        body.replaceChildren();
        if (!list.length) body.append(h('div.ai-intro', {}, 'No chapters found in this PDF.'));
        for (const c of list) body.append(h('button.toc-item', { style: { paddingLeft: 10 + c.level * 14 + 'px' }, onclick: () => this.go(c.page) }, h('span.pg', {}, c.page + 1), c.title));
        this.tocList = list;
        this.markSideCurrent();
      });
    }
    this.markSideCurrent();
  }
  markSideCurrent() {
    if (!this.sideBody) return;
    if (this.side === 'pages') this.sideBody.querySelectorAll('.th').forEach((b) => b.classList.toggle('cur', +b.dataset.i === this.cur));
    if (this.side === 'toc' && this.tocList) {
      let k = -1; this.tocList.forEach((c, j) => { if (c.page <= this.cur) k = j; });
      [...this.sideBody.querySelectorAll('.toc-item')].forEach((b, j) => b.classList.toggle('cur', j === k));
    }
  }

  // ---------- document structure (chapters, read aloud) ----------
  async engine() {
    if (!this.pf) this.pf = await PdfFile.open(this.bytes);
    return this.pf;
  }
  async allLines(onProgress) {
    if (this.linesAll) return this.linesAll;
    const pf = await this.engine();
    const out = {};
    for (let i = 0; i < pf.pageCount; i++) {
      out[i] = pf.lines(i);
      if (i % 10 === 9) { onProgress && onProgress(i); await new Promise((r) => setTimeout(r, 0)); }
      if (this.dead) break;
    }
    // pages without real text lines (e.g. text in forms): use pdf.js text
    for (let i = 0; i < pf.pageCount; i++) {
      if (out[i].length || this.dead) continue;
      const t = await this.doc.textItems(i);
      if (t.items.length) out[i] = t.items.map((it) => ({ text: it.str, left: it.x, right: it.x + it.w, top: it.y, bottom: it.y + it.h, baseline: it.y + it.h * 0.8, fontSize: it.h, bold: false }));
    }
    return (this.linesAll = out);
  }
  async structure() {
    if (!this.struct) this.struct = structure.analyze(await this.allLines());
    return this.struct;
  }
  async contents() {
    const o = await this.doc.outline();
    if (o.length) return o;
    try { return (await this.structure()).chapters; } catch { return []; }
  }

  // ---------- read aloud ----------
  async toggleRead() {
    if (this.reader && this.reader.active) { this.reader.stop(); return; }
    if (!voices().length) await new Promise((r) => { speechSynthesis.onvoiceschanged = r; setTimeout(r, 1200); });
    let st;
    try { st = await withBusy('Getting the book ready to read aloud…', () => this.structure()); } catch (e) { toast('Could not read the text of this PDF'); return; }
    const sample = Object.values(st.pages).slice(0, 20).flat().map((b) => b.text).join(' ');
    if (!sample.trim()) { toast('This PDF has no text to read. Try More → Recognize text (OCR).', 4500); return; }
    const lang = structure.language(sample);
    await offerVoice(lang);
    this.reader = new ReadAloud({
      getBlocks: async (p) => st.pages[p] || [], pageCount: this.n, lang,
      onPage: (p) => { if (!this.spreadOf(this.cur).includes(p)) this.go(p); },
      onSentence: (text, heading) => { this.caption.textContent = text; if (heading) this.chap.textContent = text; },
      onState: () => this.renderReadbar(),
    });
    this.reader.start(this.cur);
  }
  renderReadbar() {
    const r = this.reader;
    this.readBtn.classList.toggle('on', !!(r && r.active));
    if (!r || !r.active) { this.readbar.classList.add('hidden'); return; }
    if (!this.caption) { this.caption = h('div', {}); this.chap = h('div.chap', {}); }
    this.readbar.classList.remove('hidden');
    this.readbar.replaceChildren(
      ibtn('prev', 'Previous sentence', () => r.prev()),
      ibtn(r.paused ? 'play' : 'pause', r.paused ? 'Continue' : 'Pause', () => r.toggle(), { key: 'Space' }),
      ibtn('next', 'Next sentence', () => r.next()),
      h('div.caption', {}, this.chap, this.caption),
      ibtn('voice', 'Voice & speed', async () => { const { openSettings } = await import('./settings.js'); await openSettings(); }),
      ibtn('stop', 'Stop reading', () => r.stop(), { key: 'R' }));
  }

  // ---------- search ----------
  openFind() {
    if (!this.findbar) {
      this.findInput = h('input', { placeholder: 'Search in this PDF', onkeydown: (e) => {
        if (e.key === 'Enter') { e.preventDefault(); if (this.findInput.value !== this.lastQuery) this.search(this.findInput.value); else this.nextMatch(e.shiftKey ? -1 : 1); }
        if (e.key === 'Escape') { e.preventDefault(); this.closeFind(); }
      } });
      this.findCount = h('span.cnt');
      this.findbar = h('div.findbar', {}, icon('search', 18), this.findInput, this.findCount,
        ibtn('chevL', 'Previous', () => this.nextMatch(-1), { key: 'Shift+F3' }), ibtn('chevR', 'Next', () => this.nextMatch(1), { key: 'F3' }), ibtn('close', 'Close', () => this.closeFind()));
      this.el.querySelector('.doc-body').style.position = 'relative';
      this.el.querySelector('.doc-body').append(this.findbar);
    }
    this.findbar.classList.remove('hidden');
    const sel = String(window.getSelection() || '').trim();
    if (sel && sel.length < 80) this.findInput.value = sel;
    this.findInput.focus(); this.findInput.select();
  }
  closeFind() { this.findbar && this.findbar.classList.add('hidden'); this.matches = []; this.mi = -1; this.lastQuery = ''; this.redrawHighlights(); this.pagesEl.focus(); }
  async search(q) {
    this.lastQuery = q;
    this.matches = []; this.mi = -1;
    const needle = fold(q.trim());
    if (!needle) { this.findCount.textContent = ''; this.redrawHighlights(); return; }
    this.findCount.textContent = 'Searching…';
    const token = (this.searchToken = {});
    for (let p = 0; p < this.n; p++) {
      const t = await this.doc.textItems(p);
      if (token !== this.searchToken) return;
      // search in the joined text, then map back to items
      let joined = '', map = [];
      t.items.forEach((it, k) => {
        const f = fold(it.str);
        for (let c = 0; c < f.length; c++) map.push([k, Math.min(c, it.str.length - 1)]);
        joined += f;
        const nx = t.items[k + 1];
        const gap = nx ? (Math.abs(nx.y - it.y) > it.h * 0.5 || nx.x - (it.x + it.w) > it.h * 0.15 || nx.x < it.x) : true;
        if (it.eol || gap) { if (!joined.endsWith(' ')) { joined += ' '; map.push([k, it.str.length]); } }
      });
      joined = joined.replace(/\s/g, ' ');
      let from = 0, idx;
      while ((idx = joined.indexOf(needle, from)) >= 0) {
        const rects = [];
        let a = idx;
        while (a < idx + needle.length) {
          const [k, c0] = map[a];
          let b = a; while (b + 1 < idx + needle.length && map[b + 1][0] === k) b++;
          const it = t.items[k]; const c1 = map[b][1];
          const len = Math.max(1, it.str.length);
          rects.push({ x: it.x + it.w * (c0 / len), y: it.y, w: Math.max(2, it.w * ((Math.min(c1 + 1, len) - c0) / len)), h: it.h * 1.15 });
          a = b + 1;
        }
        this.matches.push({ page: p, rects });
        from = idx + needle.length;
      }
      if (p % 20 === 0) { this.findCount.textContent = `${this.matches.length} found…`; await new Promise((r) => setTimeout(r, 0)); }
    }
    this.findCount.textContent = this.matches.length ? '' : 'No results';
    if (this.matches.length) {
      const k = this.matches.findIndex((m) => m.page >= this.cur);
      this.mi = (k < 0 ? 0 : k) - 1;
      this.nextMatch(1);
    } else this.redrawHighlights();
  }
  nextMatch(d) {
    if (!this.matches.length) { if (this.findInput && this.findInput.value) this.search(this.findInput.value); return; }
    this.mi = (this.mi + d + this.matches.length) % this.matches.length;
    const m = this.matches[this.mi];
    this.findCount.textContent = `${this.mi + 1} of ${this.matches.length}`;
    this.go(m.page);
    this.redrawHighlights();
    requestAnimationFrame(() => {
      const el = this.pageEls.get(m.page); if (!el) return;
      const r = m.rects[0];
      const y = el.offsetTop + r.y * this.scale - this.pagesEl.clientHeight / 3;
      if (this.mode === 'SCROLL' || this.pagesEl.scrollHeight > this.pagesEl.clientHeight) this.pagesEl.scrollTo({ top: Math.max(0, y) });
    });
  }
  redrawHighlights() { for (const i of this.pageEls.keys()) this.drawHighlights(i); }
  drawHighlights(i) {
    const el = this.pageEls.get(i); if (!el) return;
    const box = el.querySelector('.hls'); box.replaceChildren();
    this.matches.forEach((m, k) => {
      if (m.page !== i) return;
      for (const r of m.rects) box.append(h('div.hl', { class: k === this.mi ? 'cur' : '', style: { left: r.x * this.scale + 'px', top: r.y * this.scale + 'px', width: r.w * this.scale + 'px', height: r.h * this.scale + 'px' } }));
    });
  }

  // ---------- keys ----------
  onKey(e, k, typing) {
    if (k === 'Ctrl+F') { this.openFind(); return true; }
    if (k === 'F3' || k === 'Shift+F3') { if (!this.findbar || this.findbar.classList.contains('hidden')) this.openFind(); else this.nextMatch(k === 'F3' ? 1 : -1); return true; }
    if (k === 'Ctrl+E') { this.edit(); return true; }
    if (k === 'Ctrl+G') { this.goDialog(); return true; }
    if (k === 'Ctrl+D') { this.toggleBm(); return true; }
    if (k === 'Ctrl+=' || k === 'Ctrl++' || k === 'Ctrl+Shift++') { this.zoomBy(1.2); return true; }
    if (k === 'Ctrl+-') { this.zoomBy(1 / 1.2); return true; }
    if (k === 'Ctrl+0') { this.zoom = 'fit'; this.layout(); return true; }
    if (k === 'Ctrl+Shift+C') { this.copyPage(); return true; }
    if (k === 'F1') { import('./settings.js').then((m) => m.shortcutsDialog()); return true; }
    if (typing) return false;
    const scrollable = this.pagesEl.scrollHeight > this.pagesEl.clientHeight + 4;
    switch (k) {
      case 'Escape': if (this.reader && this.reader.active) this.reader.stop(); else S.nav.library(); return true;
      case 'ArrowRight': case 'PageDown': this.step(1); return true;
      case 'ArrowLeft': case 'PageUp': this.step(-1); return true;
      case 'ArrowDown': if (this.mode === 'SCROLL' || scrollable) return false; this.step(1); return true;
      case 'ArrowUp': if (this.mode === 'SCROLL' || scrollable) return false; this.step(-1); return true;
      case ' ': if (this.reader && this.reader.active) { this.reader.toggle(); return true; } if (this.mode === 'SCROLL' || scrollable) return false; this.step(1); return true;
      case 'Shift+ ': this.step(-1); return true;
      case 'Home': this.go(0); return true;
      case 'End': this.go(this.n - 1); return true;
      case '1': this.setMode('SINGLE'); return true;
      case '2': this.setMode('DOUBLE'); return true;
      case '3': this.setMode('SCROLL'); return true;
      case 'R': this.toggleRead(); return true;
      case 'B': this.toggleSide(); return true;
      case 'F11': return false;
      default: return false;
    }
  }
}
