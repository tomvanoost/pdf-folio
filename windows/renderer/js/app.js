// PDF Folio for Windows: app shell, navigation, global keyboard, clipboard and drag & drop.
import { S, applyTheme, reloadStores } from './state.js';
import { toast, closeMenus, h } from './ui.js';
import { loadMetrics } from './fonts.js';
import { Library } from './library.js';
import { Viewer } from './viewer.js';
import { Editor } from './editor.js';

const root = document.getElementById('app');

async function show(screen) {
  if (S.screen) {
    if (S.screen.canLeave && !(await S.screen.canLeave())) return false;
    closeMenus();
    S.screen.unmount && S.screen.unmount();
  }
  root.replaceChildren();
  S.screen = screen;
  await screen.mount(root);
  return true;
}

S.nav = {
  library: () => show(new Library()),
  viewer: (path, opts = {}) => show(new Viewer(path, opts)),
  editor: (path, opts = {}) => show(new Editor(path, opts)),
};

const isTyping = (t) => t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT' || t.isContentEditable);

document.addEventListener('keydown', async (e) => {
  if (document.querySelector('.modal-back')) return; // dialogs handle their own keys
  const k = (e.ctrlKey ? 'Ctrl+' : '') + (e.shiftKey ? 'Shift+' : '') + (e.altKey ? 'Alt+' : '') + (e.key.length === 1 ? e.key.toUpperCase() : e.key);
  const typing = isTyping(e.target);
  if (k === 'Ctrl+V' && !typing && S.screen && S.screen.onPaste) {
    e.preventDefault();
    const clip = await window.folio.clipRead();
    const items = await window.folio.clipReadItems();
    S.screen.onPaste({ ...clip, items: items ? JSON.parse(items) : null });
    return;
  }
  if (k === 'Ctrl+C' && !typing) {
    const sel = window.getSelection();
    if (sel && String(sel).trim()) return; // normal copy of selected text
  }
  if (S.screen && S.screen.onKey && S.screen.onKey(e, k, typing)) { e.preventDefault(); e.stopPropagation(); }
}, false);

// Drag PDFs or pictures from Explorer into the window
let dz = null, dzTimer;
window.addEventListener('dragover', (e) => {
  if (![...(e.dataTransfer.types || [])].includes('Files')) return;
  e.preventDefault();
  if (!dz && S.screen && S.screen.onDropFiles) { dz = h('div.dropzone', {}, S.screen.dropLabel ? S.screen.dropLabel() : 'Drop to add'); document.body.append(dz); }
  clearTimeout(dzTimer); dzTimer = setTimeout(() => { dz && dz.remove(); dz = null; }, 150);
});
window.addEventListener('drop', (e) => {
  if (![...(e.dataTransfer.types || [])].includes('Files')) return;
  e.preventDefault();
  dz && dz.remove(); dz = null;
  const paths = [...e.dataTransfer.files].map((f) => window.folio.pathForFile(f)).filter(Boolean);
  if (paths.length && S.screen && S.screen.onDropFiles) S.screen.onDropFiles(paths, e);
});

window.folio.on('app:close-request', async () => {
  if (S.screen && S.screen.canLeave && !(await S.screen.canLeave(true))) return;
  window.folio.appCloseOk();
});
window.folio.on('app:open-file', (p) => S.nav.viewer(p));

window.addEventListener('unhandledrejection', (e) => { console.error(e.reason); toast((e.reason && e.reason.message) || 'Something went wrong'); });
window.addEventListener('error', (e) => { console.error(e.error || e.message); });

(async function start() {
  S.info = await window.folio.appInfo();
  S.settings = await window.folio.settingsGet();
  applyTheme();
  await reloadStores();
  await loadMetrics();
  if (S.info.pendingOpen) await S.nav.viewer(S.info.pendingOpen);
  else await S.nav.library();
  window.__S = S;
  window.__ready = true;
})();
