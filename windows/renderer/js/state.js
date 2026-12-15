// Shared app state and navigation.
export const S = {
  settings: {},
  info: {},
  stores: { progress: {}, bookmarks: {}, parts: {}, recent: {}, voices: {} },
  screen: null,
  nav: null, // set by app.js: { library(), viewer(path, opts), editor(path, opts) }
};

const timers = {};
export function saveStore(name) {
  clearTimeout(timers[name]);
  timers[name] = setTimeout(() => window.folio.storeSet(name, S.stores[name]), 200);
}
export async function setSettings(patch) {
  S.settings = await window.folio.settingsSet(patch);
  applyTheme();
  return S.settings;
}
export function applyTheme() {
  document.documentElement.dataset.theme = S.settings.appTheme === 'dark' ? 'dark' : 'light';
}

// reading progress & bookmarks, per file path
export function progress(path) {
  const v = S.stores.progress[path];
  if (!v) return null;
  const [p, t] = String(v).split('/').map(Number);
  return Number.isFinite(p) && Number.isFinite(t) ? { page: p, total: t } : null;
}
export function saveProgress(path, page, total) {
  const v = `${page}/${total}`;
  if (S.stores.progress[path] === v) return;
  S.stores.progress[path] = v; saveStore('progress');
}
export function markOpened(path) { S.stores.recent[path] = Date.now(); saveStore('recent'); }
export function bookmarks(path) { return (S.stores.bookmarks[path] || []).slice().sort((a, b) => a - b); }
export function toggleBookmark(path, page) {
  const b = new Set(S.stores.bookmarks[path] || []);
  if (b.has(page)) b.delete(page); else b.add(page);
  S.stores.bookmarks[path] = [...b].sort((x, y) => x - y);
  saveStore('bookmarks');
  return b.has(page);
}
export async function reloadStores() {
  for (const n of ['progress', 'bookmarks', 'parts', 'recent', 'voices']) S.stores[n] = (await window.folio.storeGet(n)) || {};
}

export const fileName = (p) => p.split(/[\\/]/).pop();
export const baseName = (p) => fileName(p).replace(/\.pdf$/i, '');
export const dirName = (p) => p.replace(/[\\/][^\\/]*$/, '');
export const joinPath = (d, n) => d.replace(/[\\/]+$/, '') + (d.includes('\\') ? '\\' : '/') + n;
