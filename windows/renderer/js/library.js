// Library: your PDF folder with folder tabs ("Unsorted" = PDFs directly in the folder), thumbnails,
// book-part sorting, drag a PDF onto a tab to move it, drop files from Explorer, paste with Ctrl+V.
import { S, setSettings, progress, saveStore, baseName, fileName, joinPath } from './state.js';
import { h, icon, ibtn, btn, toast, menu, modal, prompt, confirmBox, withBusy, fmtSize, fmtDate, debounce } from './ui.js';
import { openPdf } from './pdfview.js';
import { PdfFile, blankPdf, imagesToPdf, mergePdfs } from './pdfengine.js';
import * as parts from './structure.js';
import { openSettings, shortcutsDialog } from './settings.js';

const SORTS = [['NAME', 'Sort by name'], ['DATE', 'Sort by last modified'], ['PART_FIRST', 'Book part: first to latest'], ['PART_LATEST', 'Book part: latest first']];
const IMG = /\.(png|jpe?g|gif|bmp|webp)$/i;
const OFFICE = /\.(docx?|xlsx?|pptx?|odt|ods|odp|rtf|txt|html?)$/i;

let lastTab = null;

export class Library {
  constructor() { this.sel = null; this.filter = ''; this.thumbQueue = []; this.thumbBusy = 0; this.observer = null; this.aiFlags = {}; }

  async mount(root) {
    this.root = root;
    window.folio.appSetTitle('PDF Folio');
    this.tab = lastTab || S.settings.root;
    this.el = h('div.screen.library');
    root.append(this.el);
    this.build();
    await this.refresh();
  }
  unmount() { this.observer && this.observer.disconnect(); this.dead = true; }

  build() {
    this.searchInput = h('input', { placeholder: 'Search PDFs  (Ctrl+F)', oninput: debounce(() => { this.filter = this.searchInput.value.trim().toLowerCase(); this.renderGrid(); }, 120) });
    this.pathEl = h('div.lib-path', { title: 'Click to choose another folder', onclick: () => this.chooseRoot() });
    this.countEl = h('div.muted', { style: { fontSize: '12.5px' } });
    this.tabsEl = h('div.tabs');
    this.gridEl = h('div.grid', { tabindex: 0 });
    this.contEl = h('div');
    this.gridEl.addEventListener('mousedown', (e) => { if (e.target === this.gridEl) this.select(null); });
    this.el.append(
      h('div.lib-head', {},
        h('div', {}, h('h1', {}, 'Library'), this.pathEl),
        h('div.grow'),
        h('label.search-box', {}, icon('search', 18), this.searchInput),
        ibtn('sort', 'Sort', (e) => this.sortMenu(e.currentTarget)),
        ibtn('keyboard', 'Keyboard shortcuts', () => shortcutsDialog(), { key: 'F1' }),
        ibtn('settings', 'Settings', async () => { if (await openSettings()) this.refresh(); }),
      ),
      this.contEl,
      h('div.lib-card', {},
        h('div.lib-card-head', {}, h('div.grow', {}, h('h2', {}, 'PDFs'), this.countEl),
          btn('Open file…', () => this.openExternal(), { icon: 'open' }),
          btn('New PDF', () => this.newPdf(), { primary: true, icon: 'filePlus', title: 'New PDF (Ctrl+N)' })),
        this.tabsEl, this.gridEl));
  }

  async refresh() {
    const s = S.settings;
    this.pathEl.textContent = s.root;
    const lib = await window.folio.libList(s.root, this.tab);
    if (this.dead) return;
    this.lib = lib;
    this.tab = lib.tab; lastTab = this.tab;
    this.parts = S.stores.parts;
    this.renderTabs();
    this.renderGrid();
    this.renderContinue();
    this.scanParts();
  }

  /** "Continue reading": the books you opened last that you haven't finished. */
  async renderContinue() {
    const recent = Object.entries(S.stores.recent || {}).sort((a, b) => b[1] - a[1]).map(([p]) => p);
    const rows = [];
    for (const p of recent) {
      if (rows.length >= 6) break;
      const pr = progress(p);
      if (!pr || pr.total < 2 || pr.page >= pr.total - 1) continue;
      const st = await window.folio.fsStat(p);
      if (!st) continue;
      rows.push({ path: p, pr, st });
    }
    if (this.dead) return;
    if (!rows.length) { this.contEl.replaceChildren(); return; }
    const row = h('div.continue');
    for (const r of rows) {
      const th = h('div.cthumb');
      const b = h('button.cont', { title: r.path, onclick: () => this.open(r.path) }, th,
        h('div.grow', {}, h('b', {}, baseName(r.path)), h('small', {}, `Page ${r.pr.page + 1} of ${r.pr.total} · ${Math.round(((r.pr.page + 1) / r.pr.total) * 100)}%`),
          h('div.bar', {}, h('div', { style: { width: Math.round(((r.pr.page + 1) / r.pr.total) * 100) + '%' } }))));
      row.append(b);
      window.folio.thumbGet(`${r.path}|${r.st.mtime}|${r.st.size}`).then((bytes) => { if (bytes) th.append(h('img', { src: URL.createObjectURL(new Blob([bytes], { type: 'image/jpeg' })) })); });
    }
    this.contEl.replaceChildren(h('div.section-label', {}, 'Continue reading'), row);
  }

  label(dir) { return dir === S.settings.root ? 'Unsorted' : fileName(dir); }

  renderTabs() {
    const root = S.settings.root;
    const mk = (path, name, count, ic) => {
      const t = h('button.tab', { class: path === this.tab ? 'on' : '', title: path, onclick: () => { this.tab = path; lastTab = path; this.sel = null; this.refresh(); } },
        icon(ic, 18), name, h('span.count', {}, count));
      t.addEventListener('dragover', (e) => { if (this.dragFile && path !== this.dragFrom) { e.preventDefault(); t.classList.add('drop'); } });
      t.addEventListener('dragleave', () => t.classList.remove('drop'));
      t.addEventListener('drop', (e) => { e.preventDefault(); t.classList.remove('drop'); if (this.dragFile) this.moveTo(this.dragFile, path); });
      if (path !== root) t.addEventListener('contextmenu', (e) => { e.preventDefault(); this.folderMenu(path, { x: e.clientX, y: e.clientY }); });
      return t;
    };
    this.tabsEl.replaceChildren(
      mk(root, 'Unsorted', this.lib.unsorted, 'pdf'),
      ...this.lib.folders.map((f) => mk(f.path, f.name, f.count, f.path === this.tab ? 'folderOpen' : 'folder')),
      h('button.tab.add', { onclick: () => this.newFolder(), title: 'New folder (Ctrl+Shift+N)' }, icon('folderPlus', 18), 'New folder'));
  }

  sorted() {
    let list = this.lib.pdfs.slice();
    const m = S.settings.sort;
    if (m === 'DATE') list.sort((a, b) => b.mtime - a.mtime);
    else if (m === 'PART_FIRST' || m === 'PART_LATEST') list = parts.sortByPart(list, this.parts, m === 'PART_LATEST');
    else list.sort((a, b) => a.name.toLowerCase().localeCompare(b.name.toLowerCase(), undefined, { numeric: true }));
    if (this.filter) list = list.filter((f) => f.name.toLowerCase().includes(this.filter));
    return list;
  }

  renderGrid() {
    const list = this.files = this.sorted();
    this.countEl.textContent = `${list.length} in ${this.label(this.tab)}${this.filter ? ` matching "${this.filter}"` : ''}`;
    this.observer && this.observer.disconnect();
    this.observer = new IntersectionObserver((ents) => { for (const e of ents) if (e.isIntersecting) { this.observer.unobserve(e.target); this.loadThumb(e.target); } }, { root: this.gridEl, rootMargin: '300px' });
    if (!this.lib.exists) {
      this.gridEl.replaceChildren(h('div.empty', {}, icon('folder', 48), h('h3', {}, 'Folder not found'), h('div', {}, S.settings.root), h('div', { style: { marginTop: '16px' } }, btn('Choose a folder', () => this.chooseRoot(), { primary: true }))));
      return;
    }
    if (!list.length) {
      this.gridEl.replaceChildren(h('div.empty', {}, icon('pdf', 48),
        h('h3', {}, this.filter ? 'No PDFs match your search' : this.tab === S.settings.root ? 'No unsorted PDFs' : `${this.label(this.tab)} is empty`),
        h('div', {}, 'Click New PDF, drop PDFs here from Explorer, paste with Ctrl+V, or drag a PDF from another tab onto this tab.')));
      return;
    }
    this.groups = parts.groups(list, this.parts);
    const cards = list.map((f) => this.card(f, list));
    const tip = this.lib.folders.length ? h('div.tip', {}, 'Tip: drag a PDF onto a folder tab to move it. Right-click for more.') : null;
    this.gridEl.replaceChildren(...cards, tip || '');
    if (this.sel && !list.some((f) => f.path === this.sel)) this.sel = null;
    this.highlightSel();
  }

  card(f, list) {
    const pr = progress(f.path);
    const info = parts.inSeries(f, list, this.parts, this.groups) ? parts.partInfo(f, this.parts) : null;
    const img = h('div.thumb', {}, h('div.ph', {}, icon('pdf', 40)));
    img.dataset.path = f.path; img.dataset.key = `${f.path}|${f.mtime}|${f.size}`;
    if (info) img.append(h('span.badge', {}, `Part ${info.part}`));
    if (pr && pr.total > 1) img.append(h('div.progress', {}, h('div', { style: { width: Math.round(((pr.page + 1) / pr.total) * 100) + '%' } })));
    const meta = pr ? `Page ${pr.page + 1} of ${pr.total}` : `${fmtDate(f.mtime)} · ${fmtSize(f.size)}`;
    const c = h('div.card', { tabindex: -1, draggable: true, title: f.name },
      img, h('div.card-name', {}, baseName(f.name)), h('div.card-meta', {}, meta),
      ibtn('dots', 'More', (e) => { e.stopPropagation(); this.select(f.path); this.fileMenu(f, e.currentTarget); }, { class: 'more' }));
    c.dataset.path = f.path;
    c.addEventListener('mousedown', () => this.select(f.path));
    c.addEventListener('dblclick', () => this.open(f.path));
    c.addEventListener('contextmenu', (e) => { e.preventDefault(); this.select(f.path); this.fileMenu(f, { x: e.clientX, y: e.clientY }); });
    c.addEventListener('dragstart', (e) => {
      this.dragFile = f.path; this.dragFrom = this.tab;
      e.dataTransfer.setData('text/plain', f.path); e.dataTransfer.effectAllowed = 'move';
      c.classList.add('dragging');
    });
    c.addEventListener('dragend', () => { c.classList.remove('dragging'); this.dragFile = null; });
    window.folio.aiHas(f.path).then((yes) => { if (yes) img.append(h('span.badge.ai', { title: 'Made with AI: open in the editor to keep chatting' }, '✨ AI')); });
    this.observer.observe(img);
    return c;
  }

  async loadThumb(el) {
    const key = el.dataset.key;
    const cached = await window.folio.thumbGet(key);
    if (cached) return this.setThumb(el, cached);
    this.thumbQueue.push(el);
    this.pumpThumbs();
  }
  async pumpThumbs() {
    while (this.thumbBusy < 2 && this.thumbQueue.length && !this.dead) {
      const el = this.thumbQueue.shift();
      this.thumbBusy++;
      (async () => {
        try {
          const bytes = await window.folio.fsRead(el.dataset.path);
          const doc = await openPdf(bytes);
          const c = await doc.thumbnail(0, 300);
          doc.destroy();
          const blob = await new Promise((r) => c.toBlob(r, 'image/jpeg', 0.82));
          const buf = new Uint8Array(await blob.arrayBuffer());
          window.folio.thumbPut(el.dataset.key, buf);
          this.setThumb(el, buf);
        } catch (e) { /* unreadable PDF: keep the icon */ }
        this.thumbBusy--; this.pumpThumbs();
      })();
    }
  }
  setThumb(el, bytes) {
    const url = URL.createObjectURL(new Blob([bytes], { type: 'image/jpeg' }));
    const ph = el.querySelector('.ph'); if (ph) ph.remove();
    el.prepend(h('img', { src: url, alt: '', draggable: false }));
  }

  /** Looks inside PDFs without a part number in their name (title, "Part Two" on the first pages). */
  async scanParts() {
    const todo = this.lib.pdfs.filter((f) => parts.needsScan(f, this.parts));
    if (!todo.length || this.scanning) return;
    this.scanning = true;
    let found = false;
    for (const f of todo.slice(0, 60)) {
      if (this.dead) break;
      let n = 0;
      try {
        if (f.size < 80e6) {
          const pf = await PdfFile.open(await window.folio.fsRead(f.path));
          const title = pf.title();
          n = (title && parts.fromTitle(title)[1]) || 0;
          if (!n) {
            const lines = [];
            for (let i = 0; i < Math.min(3, pf.pageCount); i++) lines.push(...pf.lines(i).map((l) => l.text));
            n = parts.fromText(lines) || 0;
          }
        }
      } catch {}
      this.parts[f.path + '|' + Math.round(f.mtime)] = n;
      if (n) found = true;
    }
    saveStore('parts');
    this.scanning = false;
    if (found && !this.dead) this.renderGrid();
  }

  select(path) { this.sel = path; this.highlightSel(); }
  highlightSel() {
    this.gridEl.querySelectorAll('.card').forEach((c) => c.classList.toggle('sel', c.dataset.path === this.sel));
    const c = this.gridEl.querySelector('.card.sel'); if (c) c.scrollIntoView({ block: 'nearest' });
  }

  open(path) { S.nav.viewer(path); }
  edit(path) { S.nav.editor(path); }

  fileMenu(f, at) {
    menu([
      { label: 'Open', icon: 'book', key: 'Enter', onClick: () => this.open(f.path) },
      { label: 'Edit', icon: 'edit', key: 'E', onClick: () => this.edit(f.path) },
      { label: 'Edit with AI', icon: 'sparkles', onClick: () => S.nav.editor(f.path, { ai: true }) },
      '-',
      { label: 'Rename', icon: 'rename', key: 'F2', onClick: () => this.rename(f.path) },
      { label: 'Move to…', icon: 'move', key: 'M', onClick: () => this.moveDialog(f.path) },
      { label: 'Duplicate', icon: 'duplicate', key: 'Ctrl+D', onClick: () => this.duplicate(f.path) },
      { label: 'Show in Explorer', icon: 'explorer', onClick: () => window.folio.shellShow(f.path) },
      { label: 'Open with another app', icon: 'open', onClick: () => window.folio.shellOpen(f.path) },
      '-',
      { label: 'Delete', icon: 'del', key: 'Del', onClick: () => this.remove(f.path) },
    ], at);
  }
  folderMenu(path, at) {
    menu([
      { label: 'Rename folder', icon: 'rename', onClick: () => this.rename(path) },
      { label: 'Show in Explorer', icon: 'explorer', onClick: () => window.folio.shellShow(path) },
      '-',
      { label: 'Delete folder', icon: 'del', onClick: () => this.remove(path) },
    ], at);
  }
  sortMenu(at) {
    menu(SORTS.map(([k, l]) => ({ label: l, checked: S.settings.sort === k, onClick: async () => { await setSettings({ sort: k }); this.renderGrid(); } })), at);
  }

  async chooseRoot() {
    const p = await window.folio.dialogFolder(S.settings.root);
    if (p) { await setSettings({ root: p }); this.tab = p; lastTab = p; this.refresh(); }
  }
  async newFolder() {
    const name = await prompt('New folder', 'Folder name', '', 'Create');
    if (!name) return;
    try { const p = await window.folio.fsMkdir(S.settings.root, name); this.tab = p; this.refresh(); } catch (e) { toast(e.message); }
  }
  async rename(path) {
    const isFile = /\.pdf$/i.test(path);
    const name = await prompt('Rename', 'Name', isFile ? baseName(path) : fileName(path), 'Rename');
    if (!name) return;
    try {
      const np = await window.folio.fsRename(path, name);
      if (path === this.tab) this.tab = np;
      if (this.sel === path) this.sel = np;
      this.refresh();
    } catch (e) { toast(e.message); }
  }
  async remove(path) {
    const isFile = /\.pdf$/i.test(path);
    const ok = await confirmBox(`Delete ${fileName(path)}?`, isFile ? 'The PDF goes to the Recycle Bin.' : 'This folder and all PDFs in it go to the Recycle Bin.', 'Delete', true);
    if (!ok) return;
    try { await window.folio.fsTrash(path); if (path === this.tab) this.tab = S.settings.root; toast('Moved to the Recycle Bin'); this.refresh(); } catch (e) { toast(e.message); }
  }
  async moveTo(path, dir) {
    try { await window.folio.fsMove(path, dir); toast(`Moved to ${this.label(dir)}`); this.refresh(); } catch (e) { toast(e.message); }
  }
  async moveDialog(path) {
    const folders = await window.folio.libAllFolders(S.settings.root);
    const list = h('div', { style: { maxHeight: '50vh', overflow: 'auto' } });
    const r = await modal({ title: `Move ${baseName(path)}`, content: list, buttons: [{ label: 'Cancel', value: null }], width: 420,
      onOpen: (card, close) => {
        for (const f of folders) {
          const here = f.path === path.replace(/[\\/][^\\/]*$/, '');
          list.append(h('button.toc-item', { disabled: here, style: { paddingLeft: 10 + f.depth * 18 + 'px', opacity: here ? 0.45 : 1 }, onclick: () => close(f.path) },
            h('span.row', {}, icon(f.depth ? 'folder' : 'pdf', 18), f.depth ? f.name : 'Unsorted (main folder)', here ? h('span.muted', {}, '  (here)') : null)));
        }
      } });
    if (r) this.moveTo(path, r);
  }
  async duplicate(path) {
    try { const np = await window.folio.fsCopyInto(path, path.replace(/[\\/][^\\/]*$/, '')); this.sel = np; this.refresh(); toast('Duplicated'); } catch (e) { toast(e.message); }
  }
  async openExternal() {
    const files = await window.folio.dialogOpen({ title: 'Open a PDF', filters: [{ name: 'PDF', extensions: ['pdf'] }] });
    if (files[0]) this.open(files[0]);
  }

  // ----- adding files -----
  dropLabel() { return `Drop PDFs, pictures or Office files to add them to ${this.label(this.tab)}`; }
  async onDropFiles(paths) { await this.addFiles(paths); }
  async addFiles(paths) {
    const pdfs = paths.filter((p) => /\.pdf$/i.test(p)), imgs = paths.filter((p) => IMG.test(p)), office = paths.filter((p) => OFFICE.test(p));
    let last = null;
    for (const p of pdfs) { try { last = await window.folio.fsCopyInto(p, this.tab); } catch (e) { toast(e.message); } }
    if (imgs.length) last = await this.pdfFromImages(await Promise.all(imgs.map((p) => window.folio.fsRead(p))), baseName(fileName(imgs[0]).replace(/\.\w+$/, '')));
    for (const p of office) last = await this.convertOffice(p) || last;
    if (pdfs.length) toast(`Added ${pdfs.length} PDF${pdfs.length > 1 ? 's' : ''} to ${this.label(this.tab)}`);
    if (last) this.sel = last;
    this.refresh();
  }
  async pdfFromImages(list, name) {
    return withBusy(`Making a PDF from ${list.length} picture${list.length > 1 ? 's' : ''}…`, async () => {
      const bytes = await imagesToPdf(await Promise.all(list.map(toPngOrJpg)));
      const out = await window.folio.fsUnique(this.tab, name || 'Pictures', 'pdf');
      await window.folio.fsWrite(out, bytes);
      return out;
    });
  }
  async convertOffice(p) {
    if (!S.info.hasNutrient) { toast('Converting Office files is not available in this version'); return null; }
    return withBusy(`Converting ${fileName(p)} to PDF…`, async () => {
      try {
        const out = await window.folio.fsUnique(this.tab, fileName(p).replace(/\.\w+$/, ''), 'pdf');
        await window.folio.nutrientConvert(p, out);
        return out;
      } catch (e) { toast(e.message, 5000); return null; }
    });
  }
  async onPaste(clip) {
    if (clip.files && clip.files.length) return this.addFiles(clip.files);
    if (clip.image) {
      const name = await prompt('New PDF from the picture on the clipboard', 'Name', 'Pasted picture', 'Create');
      if (!name) return;
      const out = await this.pdfFromImages([clip.image], name);
      this.sel = out; this.refresh(); toast('PDF made from the pasted picture');
      return;
    }
    toast('Nothing to paste: copy a PDF file or a picture first');
  }

  // ----- new PDF -----
  async newPdf(preset) {
    const r = await newPdfDialog(preset);
    if (!r) return;
    const dir = this.tab;
    try {
      if (r.mode === 'BLANK') {
        const out = await window.folio.fsUnique(dir, r.name, 'pdf');
        await window.folio.fsWrite(out, await blankPdf(r.size[0], r.size[1]));
        S.nav.editor(out);
      } else if (r.mode === 'AI') {
        const out = await window.folio.fsUnique(dir, r.name, 'pdf');
        await window.folio.fsWrite(out, await blankPdf(595.28, 841.89));
        await window.folio.aiSave(out, { html: '', chat: [], images: [] });
        S.nav.editor(out, { ai: true, prompt: r.prompt });
      } else if (r.mode === 'PHOTOS') {
        const files = await window.folio.dialogOpen({ title: 'Choose pictures', multi: true, filters: [{ name: 'Pictures', extensions: ['jpg', 'jpeg', 'png', 'gif', 'bmp', 'webp'] }] });
        if (!files.length) return;
        const out = await this.pdfFromImages(await Promise.all(files.map((p) => window.folio.fsRead(p))), r.name);
        S.nav.viewer(out);
      } else if (r.mode === 'OFFICE') {
        const files = await window.folio.dialogOpen({ title: 'Choose a Word, Excel or PowerPoint file', filters: [{ name: 'Office and text files', extensions: ['doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'odt', 'ods', 'odp', 'rtf', 'txt', 'html'] }] });
        if (!files.length) return;
        const out = await this.convertOffice(files[0]);
        if (out) S.nav.viewer(out);
      } else if (r.mode === 'MERGE') {
        const files = await window.folio.dialogOpen({ title: 'Choose the PDFs to combine (in order)', multi: true, defaultPath: dir, filters: [{ name: 'PDF', extensions: ['pdf'] }] });
        if (files.length < 1) return;
        const out = await withBusy('Combining PDFs…', async () => {
          const bytes = await mergePdfs(await Promise.all(files.map((p) => window.folio.fsRead(p))));
          const o = await window.folio.fsUnique(dir, r.name, 'pdf'); await window.folio.fsWrite(o, bytes); return o;
        });
        S.nav.viewer(out);
      }
    } catch (e) { toast(e.message || 'Could not create the PDF'); }
  }

  onKey(e, k, typing) {
    if (k === 'Ctrl+F') { this.searchInput.focus(); this.searchInput.select(); return true; }
    if (k === 'Ctrl+N') { this.newPdf(); return true; }
    if (k === 'Ctrl+Shift+N') { this.newFolder(); return true; }
    if (k === 'Ctrl+O') { this.openExternal(); return true; }
    if (k === 'F1') { shortcutsDialog(); return true; }
    if (k === 'F5') { this.refresh(); return true; }
    if (k === 'Ctrl+Tab' || k === 'Ctrl+Shift+Tab') {
      const tabs = [S.settings.root, ...this.lib.folders.map((f) => f.path)];
      const i = tabs.indexOf(this.tab);
      this.tab = tabs[(i + (k === 'Ctrl+Tab' ? 1 : tabs.length - 1)) % tabs.length]; this.sel = null; this.refresh(); return true;
    }
    if (typing) {
      if (e.key === 'Escape') { this.searchInput.value = ''; this.filter = ''; this.renderGrid(); this.gridEl.focus(); return true; }
      if (e.key === 'ArrowDown' || e.key === 'Enter') { if (this.files.length) { this.select(this.sel || this.files[0].path); this.gridEl.focus(); if (e.key === 'Enter') this.open(this.sel); } return true; }
      return false;
    }
    const files = this.files || [];
    const i = files.findIndex((f) => f.path === this.sel);
    const cols = Math.max(1, Math.round(this.gridEl.clientWidth / 186));
    const go = (j) => { if (files.length) { this.select(files[Math.max(0, Math.min(files.length - 1, j))].path); } return true; };
    switch (k) {
      case 'ArrowRight': return go(i < 0 ? 0 : i + 1);
      case 'ArrowLeft': return go(i < 0 ? 0 : i - 1);
      case 'ArrowDown': return go(i < 0 ? 0 : i + cols);
      case 'ArrowUp': return go(i < 0 ? 0 : i - cols);
      case 'Home': return go(0);
      case 'End': return go(files.length - 1);
      case 'Enter': if (this.sel) this.open(this.sel); return true;
      case 'E': if (this.sel) this.edit(this.sel); return true;
      case 'F2': if (this.sel) this.rename(this.sel); return true;
      case 'M': if (this.sel) this.moveDialog(this.sel); return true;
      case 'Ctrl+D': if (this.sel) this.duplicate(this.sel); return true;
      case 'Delete': if (this.sel) this.remove(this.sel); return true;
      case 'Ctrl+C': if (this.sel) { window.folio.clipWriteText(this.sel); toast('File path copied'); } return true;
      default: return false;
    }
  }
}

export async function toPngOrJpg(bytes) {
  const isPng = bytes[0] === 0x89 && bytes[1] === 0x50, isJpg = bytes[0] === 0xff && bytes[1] === 0xd8;
  if (isPng || isJpg) return bytes;
  const bmp = await createImageBitmap(new Blob([bytes]));
  const c = document.createElement('canvas'); c.width = bmp.width; c.height = bmp.height;
  c.getContext('2d').drawImage(bmp, 0, 0);
  const blob = await new Promise((r) => c.toBlob(r, 'image/png'));
  return new Uint8Array(await blob.arrayBuffer());
}

const PAGE_SIZES = [['A4 portrait', [595.28, 841.89]], ['A4 landscape', [841.89, 595.28]], ['US Letter', [612, 792]], ['A5', [419.53, 595.28]]];

export async function newPdfDialog(preset = {}) {
  const modes = [
    ['BLANK', 'filePlus', 'Blank PDF', 'Start with an empty page and add text, pictures and drawings.'],
    ['AI', 'sparkles', 'Generate with AI', 'Describe it (invoice, CV, flyer, letter…) and the AI designs it.'],
    ['PHOTOS', 'images', 'From pictures', 'Each picture becomes a page. Works offline.'],
    ['OFFICE', 'office', 'From Word, Excel, PowerPoint', 'Converted online by Nutrient.'],
    ['MERGE', 'merge', 'Combine PDFs', 'Join several PDFs into one, in the order you pick them.'],
  ];
  let mode = preset.mode || 'BLANK', size = PAGE_SIZES[0][1];
  const name = h('input.field', { type: 'text', value: preset.name || 'New document' });
  const promptEl = h('textarea.field', { rows: 4, placeholder: 'For example: an invoice from Bakkerij De Molen to Café Het Plein for 40 breads at €3.20, 9% VAT. Or paste a picture later in the chat.' });
  const sizesEl = h('div.sizes');
  const renderSizes = () => sizesEl.replaceChildren(...PAGE_SIZES.map(([l, s]) => h('button.chip', { class: s === size ? 'on' : '', onclick: () => { size = s; renderSizes(); } }, l)));
  renderSizes();
  const promptWrap = h('label.lbl', {}, 'What should the PDF be? (optional, you can also chat after)', promptEl);
  const sizeWrap = h('div', {}, h('div.lbl', { style: { marginBottom: '6px' } }, 'Page size'), sizesEl);
  const modesEl = h('div.modes');
  const renderModes = () => {
    modesEl.replaceChildren(...modes.map(([k, ic, t, d]) => h('button.mode', { class: k === mode ? 'on' : '', onclick: () => { mode = k; renderModes(); } },
      icon(ic, 22), h('div', {}, h('b', {}, t), h('small', {}, d)))));
    promptWrap.classList.toggle('hidden', mode !== 'AI');
    sizeWrap.classList.toggle('hidden', mode !== 'BLANK');
    if (!S.info.hasNutrient && mode === 'OFFICE') mode = 'BLANK';
  };
  renderModes();
  return modal({
    title: 'New PDF', width: 620,
    content: h('div', {}, modesEl, h('label.lbl', {}, 'Name', name), sizeWrap, promptWrap),
    buttons: [{ label: 'Cancel', value: null }, { label: 'Create', primary: true, onClick: () => ({ mode, name: name.value.trim() || 'New document', size, prompt: promptEl.value.trim() }) }],
  });
}
