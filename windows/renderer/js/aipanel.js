// AI chat next to the editor: describe the PDF, keep chatting to change it, paste pictures (Ctrl+V)
// for a logo or photo, or a screenshot of a design to copy. One chat per PDF, saved with it.
import { S, baseName, dirName } from './state.js';
import { h, icon, ibtn, btn, toast, menu } from './ui.js';

const STARTERS = [
  ['Invoice', 'Make an invoice from my company to a client, with 3 example items, 21% VAT and payment details.'],
  ['CV', 'Make a modern one-page CV for a marketing specialist with 6 years of experience.'],
  ['Flyer', 'Make a bright flyer for a garage sale on Saturday at 10:00 in the Dorpsstraat.'],
  ['Letter', 'Write a formal letter to cancel my gym membership per the end of next month.'],
  ['Menu', 'Make an elegant menu for an Italian restaurant with starters, mains and desserts.'],
  ['Certificate', 'Make a certificate of completion for a first-aid course.'],
];

export class AiPanel {
  constructor(editor, el) { this.ed = editor; this.el = el; this.chat = []; this.images = []; this.pending = []; this.versions = []; this.busy = false; }

  async init(firstPrompt, sourceText) {
    const st = await window.folio.aiLoad(this.ed.path);
    this.isAi = !!st;
    if (st) { this.chat = st.chat || []; this.html = st.html || ''; this.images = st.images || []; this.meta = st.meta || {}; this.sourceText = st.sourceText || ''; this.versions = st.versions || []; if (st.pendingImages && !this.chat.length) this.pendingFromStore = st.pendingImages; }
    this.build();
    this.renderMsgs();
    if (firstPrompt) { this.input.value = firstPrompt; this.send(); }
  }
  destroy() { this.dead = true; }
  focus() { setTimeout(() => this.input && this.input.focus(), 0); }

  build() {
    this.msgs = h('div.ai-msgs');
    this.input = h('textarea.field', { rows: 3, placeholder: this.isAi ? 'Tell the AI what to make or change…  (Ctrl+V pastes a picture)' : 'For example: make a nicer version of this PDF',
      onkeydown: (e) => this.onKey(e) });
    this.input.addEventListener('dragover', (e) => e.preventDefault());
    this.atts = h('div.ai-atts');
    this.sendBtn = btn('Send', () => this.send(), { primary: true, icon: 'send' });
    this.modelBtn = h('button.chip', { title: 'AI model', onclick: (e) => this.modelMenu(e.currentTarget) });
    this.undoBtn = ibtn('undo', 'Undo the last AI change', () => this.revert());
    this.el.replaceChildren(
      h('div.ai-head', {}, icon('sparkles', 20), h('b', {}, 'AI designer'), this.modelBtn, this.undoBtn, ibtn('close', 'Close (Ctrl+J)', () => this.ed.toggleAi(false))),
      this.msgs,
      h('div.ai-input', {}, this.atts, this.input,
        h('div.row', {}, ibtn('attach', 'Add a picture (logo, photo, or a design to copy)', () => this.pickImage()), h('span.muted.grow', { style: { fontSize: '12px' } }, 'Enter sends · Shift+Enter new line'), this.sendBtn)));
    this.el.addEventListener('drop', async (e) => {
      const files = [...e.dataTransfer.files].map((f) => window.folio.pathForFile(f)).filter((p) => /\.(png|jpe?g|gif|bmp|webp)$/i.test(p));
      if (!files.length) return;
      e.preventDefault(); e.stopPropagation();
      for (const p of files) await this.attach(await window.folio.fsRead(p));
    }, true);
    this.updateModel();
    this.updateUndo();
  }
  updateModel() { this.modelBtn.textContent = (S.settings.aiModel || '').includes('lite') ? 'Fast' : 'Smart'; }
  updateUndo() { this.undoBtn.disabled = !this.versions.length || this.busy; }
  modelMenu(at) {
    menu([['gemini-3-flash-preview', 'Smart (Gemini 3 Flash): best results'], ['gemini-flash-lite-latest', 'Fast (Flash-Lite): quicker, simpler']].map(([k, l]) => ({ label: l, checked: S.settings.aiModel === k,
      onClick: async () => { const { setSettings } = await import('./state.js'); await setSettings({ aiModel: k }); this.updateModel(); } })), at);
  }

  renderMsgs() {
    this.msgs.replaceChildren();
    if (!this.chat.length) {
      if (this.isAi) {
        this.msgs.append(h('div.ai-intro', {}, h('p', { style: { marginTop: 0 } }, 'Describe the PDF you want. The AI writes and designs it; then keep chatting to change anything: “make the title bigger”, “add our logo” (paste it with Ctrl+V), “translate to English”, “fit it on one page”.'),
          h('div', {}, STARTERS.map(([l, p]) => h('button.chip', { onclick: () => { this.input.value = p; this.input.focus(); } }, l)))));
      } else {
        this.msgs.append(h('div.ai-intro', {}, h('p', { style: { marginTop: 0 } }, 'This PDF wasn’t made with AI. Ask the AI to make a new, nicely designed PDF from it. Your original stays as it is.'),
          h('div', {}, [['Nicer version', 'Make a nicer, modern version of this document with the same content.'], ['One-page summary', 'Make a one-page summary of this document.'],
            ['Translate', 'Translate this document to English and keep the structure.'], ['Make it a letter', 'Turn this into a formal letter.']].map(([l, p]) => h('button.chip', { onclick: () => { this.input.value = p; this.input.focus(); } }, l)))));
      }
    }
    for (const m of this.chat) this.msgs.append(this.msgEl(m));
    if (this.busy) this.msgs.append(this.typing = h('div.msg.ai', {}, h('div.typing', {}, h('i'), h('i'), h('i'))));
    this.msgs.scrollTop = this.msgs.scrollHeight;
  }
  msgEl(m) {
    const e = h('div.msg', { class: m.user ? 'user' : m.error ? 'ai err' : 'ai' }, m.text);
    for (const n of m.images || []) window.folio.aiImageUrl(this.ed.path, n).then((u) => e.append(h('img', { src: u })));
    return e;
  }

  async onKey(e) {
    e.stopPropagation();
    if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); this.send(); return; }
    if (e.key === 'Escape') { this.ed.pagesEl.focus(); return; }
    if (e.key.toLowerCase() === 'v' && e.ctrlKey) {
      const clip = await window.folio.clipRead();
      if (clip.image) { e.preventDefault(); await this.attach(clip.image); }
    }
    if (e.key.toLowerCase() === 'j' && e.ctrlKey) { e.preventDefault(); this.ed.toggleAi(false); }
  }
  async pickImage() {
    const files = await window.folio.dialogOpen({ title: 'Add a picture for the AI', multi: true, filters: [{ name: 'Pictures', extensions: ['png', 'jpg', 'jpeg', 'gif', 'bmp', 'webp'] }] });
    for (const f of files) await this.attach(await window.folio.fsRead(f));
  }
  async attach(bytes) {
    const { toPngOrJpg } = await import('./library.js');
    bytes = await toPngOrJpg(bytes);
    // keep pictures a sensible size for the AI and the PDF
    bytes = await shrink(bytes, 1800);
    const mime = bytes[0] === 0xff ? 'image/jpeg' : 'image/png';
    if (!this.isAi) { this.pendingBytes = (this.pendingBytes || []).concat([bytes]); }
    const name = this.isAi ? await window.folio.aiPutImage(this.ed.path, bytes, mime) : null;
    const url = URL.createObjectURL(new Blob([bytes], { type: mime }));
    const entry = { name, url, bytes };
    this.pending.push(entry);
    this.renderAtts();
  }
  renderAtts() {
    this.atts.replaceChildren(...this.pending.map((p) => h('div.ai-att', {}, h('img', { src: p.url }), h('button.ibtn', { title: 'Remove', onclick: () => { this.pending = this.pending.filter((x) => x !== p); this.renderAtts(); } }, icon('close', 14)))));
  }

  async sourceTextOfPdf() {
    const pf = this.ed.pf;
    const out = [];
    let len = 0;
    for (let i = 0; i < pf.pageCount && len < 60000; i++) { const t = pf.lines(i).map((l) => l.text).join('\n'); out.push(`--- page ${i + 1} ---\n${t}`); len += t.length; }
    return out.join('\n');
  }

  async send() {
    const text = this.input.value.trim();
    if ((!text && !this.pending.length) || this.busy) return;
    if (!S.info.hasAi) { toast('No AI key is built into this version'); return; }
    if (!this.isAi) {
      // make a new AI PDF next to this one, based on its text
      if (this.ed.dirty && !(await this.ed.canLeave())) return;
      const src = await this.sourceTextOfPdf();
      const out = await window.folio.fsUnique(dirName(this.ed.path), baseName(this.ed.path) + ' (AI)', 'pdf');
      await window.folio.fsWrite(out, this.ed.bytes);
      const images = [];
      for (const p of this.pending) images.push({ name: await window.folio.aiPutImage(out, p.bytes, p.bytes[0] === 0xff ? 'image/jpeg' : 'image/png') });
      await window.folio.aiSave(out, { html: '', chat: [], images, sourceText: src, pendingImages: images.map((i) => i.name) });
      this.ed.dirty = false;
      S.nav.editor(out, { ai: true, prompt: text || 'Make a nicer version of this document.' });
      return;
    }
    const fresh = this.pending.map((p) => p.name);
    if (this.pendingFromStore) { fresh.unshift(...this.pendingFromStore); this.pendingFromStore = null; }
    for (const n of fresh) if (!this.images.some((i) => i.name === n)) this.images.push({ name: n });
    const msg = { user: true, text: text || 'Use this picture.', images: fresh };
    this.chat.push(msg);
    this.input.value = ''; this.pending = []; this.renderAtts();
    this.busy = true; this.sendBtn.disabled = true; this.updateUndo();
    this.renderMsgs();
    const t0 = Date.now();
    try {
      const history = this.chat.filter((m) => !m.error).slice(-16).map((m) => ({ user: m.user, text: m.text, images: m.images }));
      const r = await window.folio.aiChat({ pdf: this.ed.path, history, html: this.html, images: this.images, model: S.settings.aiModel, sourceText: this.sourceText });
      if (this.dead) return;
      const bytes = await window.folio.aiRender({ html: r.html, pdf: this.ed.path, pageNumbers: r.pageNumbers, fitOnePage: r.onePage, pageSize: r.pageSize });
      if (this.html) this.versions.push({ html: this.html, meta: this.meta });
      if (this.versions.length > 20) this.versions.shift();
      this.html = r.html; this.meta = { pageNumbers: r.pageNumbers, onePage: r.onePage, pageSize: r.pageSize, title: r.title };
      this.chat.push({ user: false, text: r.reply });
      await this.ed.replaceFromAi(bytes);
      console.log(`AI ${r.model} ${((Date.now() - t0) / 1000).toFixed(1)}s`);
    } catch (e) {
      this.chat.push({ user: false, text: (e.message || String(e)).replace(/^Error invoking remote method '[^']+': (Error: )?/, ''), error: true });
    } finally {
      this.busy = false; this.sendBtn.disabled = false;
      await this.persist();
      if (!this.dead) { this.renderMsgs(); this.updateUndo(); }
    }
  }
  async persist() {
    await window.folio.aiSave(this.ed.path, { html: this.html, chat: this.chat, images: this.images, meta: this.meta, sourceText: this.sourceText, versions: this.versions });
  }
  async revert() {
    const v = this.versions.pop(); if (!v || this.busy) return;
    this.busy = true; this.updateUndo();
    try {
      const bytes = await window.folio.aiRender({ html: v.html, pdf: this.ed.path, pageNumbers: v.meta && v.meta.pageNumbers, fitOnePage: v.meta && v.meta.onePage, pageSize: v.meta && v.meta.pageSize });
      this.html = v.html; this.meta = v.meta;
      this.chat.push({ user: false, text: 'Went back to the previous version.' });
      await this.ed.replaceFromAi(bytes);
    } catch (e) { toast(e.message); }
    this.busy = false; await this.persist(); this.renderMsgs(); this.updateUndo();
  }
}

async function shrink(bytes, max) {
  const bmp = await createImageBitmap(new Blob([bytes]));
  if (bmp.width <= max && bmp.height <= max) return bytes;
  const f = max / Math.max(bmp.width, bmp.height);
  const c = document.createElement('canvas'); c.width = Math.round(bmp.width * f); c.height = Math.round(bmp.height * f);
  c.getContext('2d').drawImage(bmp, 0, 0, c.width, c.height);
  const isJpg = bytes[0] === 0xff;
  const blob = await new Promise((r) => c.toBlob(r, isJpg ? 'image/jpeg' : 'image/png', 0.9));
  return new Uint8Array(await blob.arrayBuffer());
}
