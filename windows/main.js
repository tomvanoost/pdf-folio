// PDF Folio for Windows: main process (windows, files, clipboard, AI and Nutrient calls).
const { app, BrowserWindow, ipcMain, dialog, clipboard, ClipboardItem, nativeImage, shell, net, session, Menu } = require('electron');
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');
const crypto = require('crypto');
const os = require('os');
const { pathToFileURL } = require('url');
const ai = require('./lib/ai');

const isTest = !!process.env.PDFFOLIO_TEST;
if (process.env.PDFFOLIO_USERDATA) app.setPath('userData', process.env.PDFFOLIO_USERDATA);

// ---------- keys (built in, scrambled) ----------
function unscramble(arr) { return Buffer.from((arr || []).map((v, i) => (v ^ (0x5a + i * 7)) & 0xff)).toString('utf8'); }
let KEYS = { gemini: '', nutrient: '' };
try { const k = require('./keys.json'); KEYS = { gemini: unscramble(k.g), nutrient: unscramble(k.n) }; } catch { /* no keys */ }

// ---------- small JSON stores in the user data folder ----------
const dataDir = () => app.getPath('userData');
const storeCache = {};
function storePath(name) { return path.join(dataDir(), name + '.json'); }
function readStore(name) {
  if (storeCache[name]) return storeCache[name];
  let v = {};
  try { v = JSON.parse(fs.readFileSync(storePath(name), 'utf8')); } catch { v = {}; }
  storeCache[name] = v; return v;
}
const writeTimers = {};
function writeStore(name, value) {
  storeCache[name] = value;
  clearTimeout(writeTimers[name]);
  writeTimers[name] = setTimeout(() => {
    fs.mkdirSync(dataDir(), { recursive: true });
    const tmp = storePath(name) + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(value));
    fs.renameSync(tmp, storePath(name));
  }, 150);
}
function flushStores() {
  for (const name of Object.keys(writeTimers)) {
    clearTimeout(writeTimers[name]);
    try { fs.mkdirSync(dataDir(), { recursive: true }); fs.writeFileSync(storePath(name), JSON.stringify(storeCache[name])); } catch {}
  }
}

function defaultRoot() {
  try { return app.getPath('downloads'); } catch { return os.homedir(); }
}
function settings() {
  const s = readStore('settings');
  return { root: defaultRoot(), sort: 'NAME', viewMode: 'AUTO', theme: 'NORMAL', ttsRate: 0.95, ttsPitch: 1, ttsVoice: '',
    aiModel: ai.SMART, zoom: 1, appTheme: 'light', ...s };
}

// ---------- files ----------
const isPdf = (n) => /\.pdf$/i.test(n);
function sanitize(name) { return String(name).replace(/[\\/:*?"<>|\n\r\t]/g, '_').trim().replace(/^\.+|\.+$/g, ''); }
function uniqueFile(dir, base, ext = 'pdf') {
  base = sanitize(base) || 'Untitled';
  const sfx = ext ? '.' + ext : '';
  let f = path.join(dir, base + sfx), i = 2;
  while (fs.existsSync(f)) { f = path.join(dir, `${base} (${i})${sfx}`); i++; }
  return f;
}
async function listDir(dir) {
  let entries = [];
  try { entries = await fsp.readdir(dir, { withFileTypes: true }); } catch { return { exists: false, folders: [], pdfs: [] }; }
  const folders = [], pdfs = [];
  for (const e of entries) {
    if (e.name.startsWith('.')) continue;
    const p = path.join(dir, e.name);
    if (e.isDirectory()) folders.push({ path: p, name: e.name });
    else if (e.isFile() && isPdf(e.name)) {
      try { const st = await fsp.stat(p); pdfs.push({ path: p, name: e.name, mtime: st.mtimeMs, size: st.size }); } catch {}
    }
  }
  folders.sort((a, b) => a.name.toLowerCase().localeCompare(b.name.toLowerCase()));
  return { exists: true, folders, pdfs };
}
async function countPdfs(dir) {
  try { return (await fsp.readdir(dir)).filter(isPdf).length; } catch { return 0; }
}
async function moveFile(src, destDir) {
  if (path.resolve(path.dirname(src)) === path.resolve(destDir)) return src;
  const st = await fsp.stat(src);
  if (st.isDirectory() && path.resolve(destDir).startsWith(path.resolve(src))) throw new Error("Can't move a folder into itself");
  const ext = st.isDirectory() ? '' : path.extname(src).slice(1);
  const dest = uniqueFile(destDir, st.isDirectory() ? path.basename(src) : path.basename(src, path.extname(src)), ext);
  try { await fsp.rename(src, dest); }
  catch { await fsp.cp(src, dest, { recursive: true }); await fsp.rm(src, { recursive: true, force: true }); }
  moveKeys(src, dest);
  return dest;
}
/** Keeps reading progress, bookmarks and the AI chat when a file or folder moves. */
function moveKeys(from, to) {
  for (const name of ['progress', 'bookmarks', 'recent']) {
    const s = { ...readStore(name) }; let changed = false;
    for (const k of Object.keys(s)) {
      if (k === from || k.startsWith(from + path.sep)) { s[to + k.slice(from.length)] = s[k]; delete s[k]; changed = true; }
    }
    if (changed) writeStore(name, s);
  }
  const a = aiFile(from), b = aiFile(to);
  if (fs.existsSync(a)) { fs.mkdirSync(path.dirname(b), { recursive: true }); try { fs.renameSync(a, b); } catch {} }
  const ad = aiDir(from), bd = aiDir(to);
  if (fs.existsSync(ad)) { try { fs.renameSync(ad, bd); } catch {} }
}
async function writeAtomic(file, bytes) {
  const tmp = file + '.tmp-' + process.pid;
  await fsp.writeFile(tmp, Buffer.from(bytes));
  try { await fsp.rename(tmp, file); }
  catch { await fsp.copyFile(tmp, file); await fsp.unlink(tmp).catch(() => {}); }
}

// ---------- AI chat store (one per PDF) ----------
const hash = (s) => crypto.createHash('sha1').update(s).digest('hex');
const aiFile = (pdf) => path.join(dataDir(), 'ai', hash(path.resolve(pdf)) + '.json');
const aiDir = (pdf) => path.join(dataDir(), 'ai', hash(path.resolve(pdf)) + '-img');

// ---------- window ----------
let win = null;
let pendingOpen = null;

function fileArg(argv) {
  return argv.slice(1).find((a) => isPdf(a) && fs.existsSync(a)) || null;
}

function createWindow() {
  const s = readStore('window');
  win = new BrowserWindow({
    width: s.width || 1360, height: s.height || 880, x: s.x, y: s.y,
    minWidth: 760, minHeight: 520,
    title: 'PDF Folio',
    backgroundColor: '#f6f4f1',
    icon: path.join(__dirname, 'renderer', 'icon.png'),
    show: !isTest || !!process.env.PDFFOLIO_SHOW,
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false, spellcheck: true },
  });
  if (s.maximized) win.maximize();
  Menu.setApplicationMenu(null);
  win.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  const saveBounds = () => {
    if (!win || win.isDestroyed()) return;
    const b = win.getNormalBounds();
    writeStore('window', { ...b, maximized: win.isMaximized() });
  };
  win.on('resize', saveBounds); win.on('move', saveBounds);
  win.on('close', (e) => {
    if (win.__canClose) return;
    e.preventDefault();
    win.webContents.send('app:close-request');
  });
  win.webContents.setWindowOpenHandler(({ url }) => { if (/^https?:/.test(url)) shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', (e, url) => { if (!url.startsWith('file:')) { e.preventDefault(); if (/^https?:/.test(url)) shell.openExternal(url); } });
}

const gotLock = isTest ? true : app.requestSingleInstanceLock();
if (!gotLock) app.quit();
else {
  app.on('second-instance', (_e, argv) => {
    const f = fileArg(argv);
    if (win) { if (win.isMinimized()) win.restore(); win.focus(); if (f) win.webContents.send('app:open-file', f); }
  });
  app.whenReady().then(() => {
    pendingOpen = fileArg(process.argv);
    createWindow();
  });
  app.on('window-all-closed', () => { flushStores(); app.quit(); });
  app.on('before-quit', flushStores);
}

// ---------- IPC ----------
const h = (name, fn) => ipcMain.handle(name, async (_e, ...args) => fn(...args));

h('app:info', () => ({ version: app.getVersion(), platform: process.platform, hasAi: !!KEYS.gemini, hasNutrient: !!KEYS.nutrient,
  fontsUrl: pathToFileURL(path.join(__dirname, 'renderer', 'fonts')).href, pendingOpen: (() => { const p = pendingOpen; pendingOpen = null; return p; })() }));
h('app:close-ok', () => { if (win) { win.__canClose = true; flushStores(); win.close(); } });
h('app:set-title', (t) => { if (win) win.setTitle(t); });

h('settings:get', () => settings());
h('settings:set', (patch) => { writeStore('settings', { ...readStore('settings'), ...patch }); return settings(); });
h('store:get', (name) => readStore(name));
h('store:set', (name, value) => { writeStore(name, value); return true; });

h('lib:list', async (root, tab) => {
  const top = await listDir(root);
  const folders = await Promise.all(top.folders.map(async (f) => ({ ...f, count: await countPdfs(f.path) })));
  const cur = tab && tab !== root && fs.existsSync(tab) ? await listDir(tab) : top;
  return { exists: top.exists, folders, pdfs: cur.pdfs, unsorted: top.pdfs.length, tab: tab && fs.existsSync(tab) ? tab : root };
});
h('lib:allFolders', async (root) => {
  const out = [];
  async function walk(dir, depth) {
    out.push({ path: dir, name: path.basename(dir), depth });
    if (depth >= 5) return;
    const l = await listDir(dir);
    for (const f of l.folders) await walk(f.path, depth + 1);
  }
  await walk(root, 0);
  return out;
});
h('fs:read', async (p) => new Uint8Array(await fsp.readFile(p)));
h('fs:write', async (p, bytes) => { await writeAtomic(p, bytes); return true; });
h('fs:exists', (p) => fs.existsSync(p));
h('fs:stat', async (p) => { try { const s = await fsp.stat(p); return { size: s.size, mtime: s.mtimeMs, dir: s.isDirectory() }; } catch { return null; } });
h('fs:unique', (dir, base, ext) => uniqueFile(dir, base, ext));
h('fs:mkdir', async (parent, name) => {
  const clean = sanitize(name);
  if (!clean) throw new Error('Please enter a folder name');
  const f = path.join(parent, clean);
  if (fs.existsSync(f)) throw new Error(`"${clean}" already exists`);
  await fsp.mkdir(f, { recursive: true });
  return f;
});
h('fs:rename', async (p, newName) => {
  let clean = sanitize(newName);
  if (!clean) throw new Error('Please enter a name');
  const st = await fsp.stat(p);
  if (st.isFile() && !/\.pdf$/i.test(clean)) clean += '.pdf';
  const dest = path.join(path.dirname(p), clean);
  if (dest.toLowerCase() !== p.toLowerCase() && fs.existsSync(dest)) throw new Error(`"${clean}" already exists`);
  await fsp.rename(p, dest);
  moveKeys(p, dest);
  return dest;
});
h('fs:move', (p, destDir) => moveFile(p, destDir));
h('fs:copyInto', async (src, destDir) => {
  const dest = uniqueFile(destDir, path.basename(src, path.extname(src)), path.extname(src).slice(1) || 'pdf');
  await fsp.copyFile(src, dest);
  return dest;
});
h('fs:trash', async (p) => {
  try { await shell.trashItem(p); } catch { await fsp.rm(p, { recursive: true, force: true }); }
  for (const name of ['progress', 'bookmarks', 'recent']) {
    const s = { ...readStore(name) }; let c = false;
    for (const k of Object.keys(s)) if (k === p || k.startsWith(p + path.sep)) { delete s[k]; c = true; }
    if (c) writeStore(name, s);
  }
  return true;
});
h('fs:tmp', (name) => path.join(os.tmpdir(), 'pdffolio-' + Date.now() + '-' + sanitize(name || 'file')));
h('path:info', (p) => ({ dir: path.dirname(p), base: path.basename(p), name: path.basename(p, path.extname(p)), ext: path.extname(p), sep: path.sep }));

h('dialog:folder', async (start) => {
  const r = await dialog.showOpenDialog(win, { title: 'Choose your PDF folder', defaultPath: start, properties: ['openDirectory', 'createDirectory'] });
  return r.canceled ? null : r.filePaths[0];
});
h('dialog:open', async (opts) => {
  const r = await dialog.showOpenDialog(win, { title: opts.title, defaultPath: opts.defaultPath, filters: opts.filters,
    properties: ['openFile', ...(opts.multi ? ['multiSelections'] : [])] });
  return r.canceled ? [] : r.filePaths;
});
h('dialog:save', async (opts) => {
  const r = await dialog.showSaveDialog(win, { title: opts.title, defaultPath: opts.defaultPath, filters: opts.filters || [{ name: 'PDF', extensions: ['pdf'] }] });
  return r.canceled ? null : r.filePath;
});
h('dialog:message', async (opts) => (await dialog.showMessageBox(win, opts)).response);

// Clipboard (Electron's async clipboard): text, pictures (also screenshots) and files copied in Explorer.
const blobBytes = async (b) => (b && b.arrayBuffer ? Buffer.from(await b.arrayBuffer()) : Buffer.from(String(b || ''), 'utf8'));
function filesFromRaw(type, buf) {
  if (/FileNameW/i.test(type)) return buf.toString('utf16le').split('\0').filter(Boolean);
  if (/FileName"/i.test(type)) return buf.toString('latin1').split('\0').filter(Boolean);
  if (/HDROP/i.test(type) && buf.length > 20) { // DROPFILES header, then a list of paths
    const off = buf.readUInt32LE(0), wide = buf.readUInt32LE(16);
    const body = buf.slice(off);
    return (wide ? body.toString('utf16le') : body.toString('latin1')).split('\0').filter(Boolean);
  }
  if (/uri-list/i.test(type)) return buf.toString('utf8').split(/\r?\n/).filter((u) => u.startsWith('file:')).map((u) => { try { return require('url').fileURLToPath(u); } catch { return null; } }).filter(Boolean);
  return [];
}
async function readClipboard() {
  const out = { text: '', image: null, files: [], types: [] };
  let items = [];
  try { items = await clipboard.read(); } catch { items = []; }
  for (const it of items) {
    out.types.push(...it.types);
    for (const t of it.types) {
      try {
        if (t === 'text/plain' && !out.text) out.text = (await blobBytes(await it.getType(t))).toString('utf8');
        else if (/^image\//.test(t) && !out.image) {
          const buf = await blobBytes(await it.getType(t));
          const ni = nativeImage.createFromBuffer(buf);
          if (!ni.isEmpty()) out.image = new Uint8Array(t === 'image/png' ? buf : ni.toPNG());
        } else if (/FileName|HDROP|uri-list/i.test(t) && !out.files.length) out.files = filesFromRaw(t, await blobBytes(await it.getType(t)));
      } catch { /* format we cannot read */ }
    }
  }
  if (!out.text) { try { out.text = await clipboard.readText(); } catch {} }
  if (!out.image && out.files.length === 1 && /\.(png|jpe?g|gif|bmp|webp)$/i.test(out.files[0])) {
    const ni = nativeImage.createFromPath(out.files[0]);
    if (!ni.isEmpty()) out.image = new Uint8Array(ni.toPNG());
  }
  return out;
}
h('clip:read', readClipboard);
h('clip:writeText', async (t) => { await clipboard.writeText(String(t)); lastCopied = null; return true; });
h('clip:writeImage', async (png) => {
  await clipboard.write([new ClipboardItem({ 'image/png': new Blob([Buffer.from(png)], { type: 'image/png' }) })]);
  lastCopied = null; return true;
});
// Copying editor items: the text and a picture go on the clipboard (so Word, Paint, etc. can paste them),
// and the items themselves are remembered here, as long as the clipboard still holds that copy.
let lastCopied = null;
async function clipSig() {
  try { const items = await clipboard.read(); return (await clipboard.readText()) + '|' + items.map((i) => i.types.join(',')).join(';'); } catch { return ''; }
}
h('clip:writeItems', async (payload) => {
  const entry = {};
  if (payload.png) entry['image/png'] = new Blob([Buffer.from(payload.png)], { type: 'image/png' });
  entry['text/plain'] = payload.text || ' ';
  await clipboard.write([new ClipboardItem(entry)]);
  lastCopied = { json: payload.json, sig: await clipSig() };
  return true;
});
h('clip:readItems', async () => (lastCopied && (await clipSig()) === lastCopied.sig ? lastCopied.json : null));

h('shell:show', (p) => { shell.showItemInFolder(p); return true; });
h('shell:open', (p) => shell.openPath(p));
h('shell:external', (u) => { if (/^https:\/\//.test(u)) shell.openExternal(u); return true; });

h('thumb:get', async (key) => {
  try { return new Uint8Array(await fsp.readFile(path.join(dataDir(), 'thumbs', hash(key) + '.jpg'))); } catch { return null; }
});
h('thumb:put', async (key, bytes) => {
  const d = path.join(dataDir(), 'thumbs'); await fsp.mkdir(d, { recursive: true });
  await fsp.writeFile(path.join(d, hash(key) + '.jpg'), Buffer.from(bytes)); return true;
});

// ---------- AI ----------
h('ai:load', async (pdf) => {
  try { return JSON.parse(await fsp.readFile(aiFile(pdf), 'utf8')); } catch { return null; }
});
h('ai:save', async (pdf, data) => {
  await fsp.mkdir(path.dirname(aiFile(pdf)), { recursive: true });
  await fsp.writeFile(aiFile(pdf), JSON.stringify(data));
  return true;
});
h('ai:has', (pdf) => fs.existsSync(aiFile(pdf)));
h('ai:putImage', async (pdf, bytes, mime) => {
  const d = aiDir(pdf); await fsp.mkdir(d, { recursive: true });
  const n = (await fsp.readdir(d)).length + 1;
  const ext = mime === 'image/jpeg' ? 'jpg' : 'png';
  const name = `img${n}.${ext}`;
  await fsp.writeFile(path.join(d, name), Buffer.from(bytes));
  return name;
});
h('ai:imageUrl', (pdf, name) => pathToFileURL(path.join(aiDir(pdf), name)).href);
h('ai:chat', async (req) => {
  const s = settings();
  const images = [];
  for (const im of req.images || []) {
    try { images.push({ name: im.name, mime: im.name.endsWith('.jpg') ? 'image/jpeg' : 'image/png', data: (await fsp.readFile(path.join(aiDir(req.pdf), im.name))).toString('base64'), fresh: im.fresh }); } catch {}
  }
  return ai.chat({ key: KEYS.gemini, model: req.model || s.aiModel, history: req.history, html: req.html, images, sourceText: req.sourceText,
    fetch: (u, o) => net.fetch(u, o) });
});
h('ai:render', async (req) => renderHtmlToPdf(req));

async function renderHtmlToPdf({ html, pdf, pageNumbers, fitOnePage, pageSize }) {
  const imgBase = pdf ? pathToFileURL(aiDir(pdf) + path.sep).href : '';
  const fontsUrl = pathToFileURL(path.join(__dirname, 'renderer', 'fonts') + path.sep).href;
  const doc = ai.prepareHtml(html, { imgBase, fontsUrl, pageSize });
  const tmp = path.join(os.tmpdir(), `pdffolio-ai-${Date.now()}-${Math.random().toString(36).slice(2)}.html`);
  await fsp.writeFile(tmp, doc, 'utf8');
  const ses = session.fromPartition('pdffolio-render');
  if (!ses.__guard) {
    ses.__guard = true;
    // The AI page may only load local files and data: URLs (no internet), and runs no scripts of its own.
    ses.webRequest.onBeforeRequest((d, cb) => cb({ cancel: !/^(file|data|blob|devtools):/.test(d.url) }));
  }
  const w = new BrowserWindow({ show: false, width: 900, height: 1200,
    webPreferences: { session: ses, javascript: true, sandbox: true, contextIsolation: true, offscreen: false } });
  try {
    await w.loadFile(tmp);
    await w.webContents.executeJavaScript('document.fonts ? document.fonts.ready.then(()=>1) : 1');
    await w.webContents.executeJavaScript(ai.FIT_SCRIPT(!!fitOnePage));
    const opts = { printBackground: true, preferCSSPageSize: true, margins: { marginType: 'none' } };
    if (pageNumbers) {
      opts.displayHeaderFooter = true;
      opts.headerTemplate = '<span></span>';
      opts.footerTemplate = '<div style="width:100%;font-family:Segoe UI,Arial,sans-serif;font-size:8px;color:#888;text-align:center;padding-bottom:4px"><span class="pageNumber"></span> / <span class="totalPages"></span></div>';
    }
    const buf = await w.webContents.printToPDF(opts);
    return new Uint8Array(buf);
  } finally {
    w.destroy();
    fsp.unlink(tmp).catch(() => {});
  }
}

// ---------- Nutrient (OCR and Office → PDF) ----------
async function nutrientBuild(instructions, file, fileName) {
  if (!KEYS.nutrient) throw new Error('Nutrient is not set up in this version of the app');
  const form = new FormData();
  form.append('instructions', JSON.stringify(instructions));
  form.append('document', new Blob([await fsp.readFile(file)]), fileName.replace(/"/g, ''));
  const res = await net.fetch('https://api.nutrient.io/build', { method: 'POST', headers: { Authorization: 'Bearer ' + KEYS.nutrient }, body: form });
  if (!res.ok) {
    let msg = '';
    try { const j = await res.json(); msg = j.details || j.message || ''; if (typeof msg !== 'string') msg = JSON.stringify(msg); } catch {}
    throw new Error(res.status === 401 || res.status === 403 ? 'Nutrient did not accept the key.'
      : res.status === 402 ? 'The Nutrient account has run out of credits.'
      : res.status === 413 ? 'That file is too big.' : `Nutrient error ${res.status}${msg ? ': ' + msg : ''}`);
  }
  return new Uint8Array(await res.arrayBuffer());
}
h('nutrient:ocr', async (input, out) => {
  const bytes = await nutrientBuild({ parts: [{ file: 'document' }], actions: [{ type: 'ocr', language: ['dutch', 'english'] }] }, input, path.basename(input));
  await writeAtomic(out, bytes); return out;
});
h('nutrient:convert', async (input, out) => {
  const bytes = await nutrientBuild({ parts: [{ file: 'document' }] }, input, path.basename(input));
  await writeAtomic(out, bytes); return out;
});

// ---------- natural voices: Piper (free, open source), run on this PC by sherpa-onnx ----------
// Each voice is a one-time download (from the sherpa-onnx releases on GitHub); after that reading works offline.
// The made sentences are cached as WAV files.
const PIPER_URL = 'https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-';
const PIPER = [ // the same voices, in the same order, as the Android app; the first one of a language is its default
  { id: 'nl_NL-pim-medium', name: 'Pim', lang: 'nl', desc: 'Dutch, male' },
  { id: 'nl_NL-ronnie-medium', name: 'Ronnie', lang: 'nl', desc: 'Dutch, male' },
  { id: 'nl_BE-nathalie-medium', name: 'Nathalie', lang: 'nl', desc: 'Flemish, female' },
  { id: 'nl_BE-rdh-medium', name: 'Rdh', lang: 'nl', desc: 'Flemish, male' },
  { id: 'en_US-lessac-medium', name: 'Lessac', lang: 'en', desc: 'American English, female' },
  { id: 'en_US-amy-medium', name: 'Amy', lang: 'en', desc: 'American English, female' },
  { id: 'en_US-ryan-medium', name: 'Ryan', lang: 'en', desc: 'American English, male' },
  { id: 'en_US-joe-medium', name: 'Joe', lang: 'en', desc: 'American English, male' },
  { id: 'en_US-hfc_female-medium', name: 'Hannah', lang: 'en', desc: 'American English, female' },
  { id: 'en_GB-cori-medium', name: 'Cori', lang: 'en', desc: 'British English, female' },
  { id: 'en_GB-alba-medium', name: 'Alba', lang: 'en', desc: 'British English (Scottish), female' },
  { id: 'en_GB-northern_english_male-medium', name: 'Northern', lang: 'en', desc: 'British English, male' },
  { id: 'de_DE-thorsten-medium', name: 'Thorsten', lang: 'de', desc: 'German, male' },
  { id: 'fr_FR-siwis-medium', name: 'Siwis', lang: 'fr', desc: 'French, female' },
  { id: 'es_ES-davefx-medium', name: 'Davefx', lang: 'es', desc: 'Spanish, male' },
];
const piperDir = (id) => path.join(dataDir(), 'piper', 'vits-piper-' + id);
const piperModel = (id) => path.join(piperDir(id), id + '.onnx');
const piperOk = (id) => PIPER.some((v) => v.id === id) && fs.existsSync(piperModel(id)) && fs.existsSync(path.join(piperDir(id), 'tokens.txt'));
/** inside the packed app the native parts live in app.asar.unpacked */
const unpacked = (p) => p.replace(/app\.asar([\\/])/, 'app.asar.unpacked$1');
let sherpa = null;
function loadSherpa() { if (!sherpa) sherpa = require('sherpa-onnx-node'); return sherpa; }

h('voice:list', () => PIPER.map((v) => ({ ...v, installed: piperOk(v.id) })));
const installing = new Map();
h('voice:install', (id, e) => {
  if (!PIPER.some((v) => v.id === id)) throw new Error('Unknown voice');
  if (piperOk(id)) return true;
  if (!installing.has(id)) installing.set(id, installVoice(id).finally(() => installing.delete(id)));
  return installing.get(id);
});
async function installVoice(id) {
  const send = (info) => BrowserWindow.getAllWindows().forEach((w) => w.webContents.send('voice:progress', { id, ...info }));
  const res = await net.fetch(PIPER_URL + id + '.tar.bz2');
  if (!res.ok) throw new Error('Download failed (HTTP ' + res.status + ')');
  const total = +res.headers.get('content-length') || 0;
  const chunks = []; let got = 0, lastSent = 0;
  const reader = res.body.getReader();
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value); got += value.length;
    if (Date.now() - lastSent > 250) { lastSent = Date.now(); send({ phase: 'download', got, total }); }
  }
  send({ phase: 'unpack', got, total });
  const base = path.join(dataDir(), 'piper'); await fsp.mkdir(base, { recursive: true });
  const tmp = path.join(base, '.tmp-' + id + '-' + Date.now());
  // unpacking .tar.bz2 takes some seconds: done in a worker so the window stays responsive
  const { Worker } = require('worker_threads');
  await new Promise((resolve, reject) => {
    const w = new Worker(path.join(__dirname, 'lib', 'untarbz2.js').replace(/app\.asar([\\/])/, 'app.asar.unpacked$1'),
      { workerData: { data: Buffer.concat(chunks), dest: tmp, bzip: unpacked(require.resolve('seek-bzip')) } });
    w.on('message', resolve); w.on('error', reject);
    w.on('exit', (c) => c && reject(new Error('Unpacking failed')));
  });
  await fsp.rm(piperDir(id), { recursive: true, force: true });
  await fsp.rename(path.join(tmp, 'vits-piper-' + id), piperDir(id));
  await fsp.rm(tmp, { recursive: true, force: true });
  if (!piperOk(id)) throw new Error('The voice files are incomplete');
  send({ phase: 'done', got, total });
  return true;
}
h('voice:remove', async (id) => {
  if (!PIPER.some((v) => v.id === id)) return false;
  for (const [k, t] of ttsEngines) if (k === id) { ttsEngines.delete(k); }
  await fsp.rm(piperDir(id), { recursive: true, force: true });
  return true;
});

const ttsEngines = new Map(); // voice id → Promise<OfflineTts> (last two voices kept)
function engine(id) {
  if (!ttsEngines.has(id)) {
    const d = piperDir(id);
    const p = loadSherpa().OfflineTts.createAsync({
      model: { vits: { model: piperModel(id), tokens: path.join(d, 'tokens.txt'), dataDir: path.join(d, 'espeak-ng-data') }, numThreads: Math.max(1, Math.min(4, os.cpus().length - 1)), provider: 'cpu', debug: false },
      maxNumSentences: 1, silenceScale: 0.3,
    });
    p.catch(() => ttsEngines.delete(id));
    ttsEngines.set(id, p);
    while (ttsEngines.size > 2) ttsEngines.delete(ttsEngines.keys().next().value);
  }
  return ttsEngines.get(id);
}
let ttsQueue = Promise.resolve();
h('tts:speak', async (text, voice, heading) => {
  if (!piperOk(voice)) throw new Error('This voice is not downloaded');
  const dir = path.join(dataDir(), 'voice'); await fsp.mkdir(dir, { recursive: true });
  const speed = heading ? 0.85 : 1;
  const out = path.join(dir, hash(`piper|${voice}|${speed}|${text}`) + '.wav');
  if (fs.existsSync(out) && fs.statSync(out).size > 44) return pathToFileURL(out).href;
  const job = ttsQueue.then(async () => {
    const tts = await engine(voice);
    const a = await tts.generateAsync({ text, sid: 0, speed, enableExternalBuffer: false });
    if (!a || !a.samples || !a.samples.length) throw new Error('No sound was made for this text');
    await fsp.writeFile(out + '.tmp', wavFromFloat(a.samples, a.sampleRate)); await fsp.rename(out + '.tmp', out);
  });
  ttsQueue = job.catch(() => {});
  await job;
  trimVoiceCache(dir);
  return pathToFileURL(out).href;
});
function wavFromFloat(samples, rate) {
  const b = Buffer.alloc(44 + samples.length * 2);
  b.write('RIFF', 0); b.writeUInt32LE(36 + samples.length * 2, 4); b.write('WAVE', 8); b.write('fmt ', 12); b.writeUInt32LE(16, 16);
  b.writeUInt16LE(1, 20); b.writeUInt16LE(1, 22); b.writeUInt32LE(rate, 24); b.writeUInt32LE(rate * 2, 28); b.writeUInt16LE(2, 32); b.writeUInt16LE(16, 34);
  b.write('data', 36); b.writeUInt32LE(samples.length * 2, 40);
  for (let i = 0; i < samples.length; i++) b.writeInt16LE(Math.max(-32768, Math.min(32767, Math.round(samples[i] * 32767))), 44 + i * 2);
  return b;
}
let trimming = false;
async function trimVoiceCache(dir) {
  if (trimming) return; trimming = true;
  try {
    const files = await Promise.all((await fsp.readdir(dir)).map(async (n) => { const p = path.join(dir, n); const s = await fsp.stat(p); return { p, s }; }));
    files.sort((a, b) => a.s.mtimeMs - b.s.mtimeMs);
    let total = files.reduce((t, f) => t + f.s.size, 0);
    for (const f of files) { if (total < 150 * 1024 * 1024) break; total -= f.s.size; await fsp.unlink(f.p).catch(() => {}); }
  } finally { trimming = false; }
}
