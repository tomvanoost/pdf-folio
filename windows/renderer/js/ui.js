// Small UI toolkit: elements, icons, toasts, dialogs, menus, busy overlay.
import { ICONS } from './icons.js';

export function h(tag, attrs = {}, ...kids) {
  const [t, ...cls] = tag.split('.');
  const e = document.createElement(t || 'div');
  if (cls.length) e.className = cls.join(' ');
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v == null || v === false) continue;
    if (k === 'class') e.className += (e.className ? ' ' : '') + v;
    else if (k === 'style' && typeof v === 'object') Object.assign(e.style, v);
    else if (k.startsWith('on') && typeof v === 'function') e.addEventListener(k.slice(2).toLowerCase(), v);
    else if (k === 'html') e.innerHTML = v;
    else if (k in e && typeof v !== 'string') e[k] = v;
    else e.setAttribute(k, v === true ? '' : v);
  }
  for (const k of kids.flat(Infinity)) if (k != null && k !== false) e.append(k instanceof Node ? k : document.createTextNode(String(k)));
  return e;
}

export function icon(name, size = 20) {
  const ns = 'http://www.w3.org/2000/svg';
  const s = document.createElementNS(ns, 'svg');
  s.setAttribute('viewBox', '0 0 24 24'); s.setAttribute('width', size); s.setAttribute('height', size); s.setAttribute('class', 'ic');
  const p = document.createElementNS(ns, 'path'); p.setAttribute('d', ICONS[name] || ''); p.setAttribute('fill', 'currentColor');
  s.append(p);
  return s;
}

/** Icon button with tooltip (and the keyboard shortcut in the tooltip). */
export function ibtn(name, title, onClick, opts = {}) {
  const b = h('button.ibtn', { title: title + (opts.key ? `  (${opts.key})` : ''), onclick: onClick, class: opts.class, 'aria-label': title }, icon(name, opts.size || 20));
  if (opts.label) { b.classList.add('with-label'); b.append(h('span', {}, opts.label)); }
  return b;
}
export function btn(label, onClick, opts = {}) {
  return h('button.btn', { onclick: onClick, class: opts.primary ? 'primary' : opts.tonal ? 'tonal' : opts.danger ? 'danger' : opts.class, title: opts.title, disabled: opts.disabled },
    opts.icon ? icon(opts.icon, 18) : null, label ? h('span', {}, label) : null);
}

let toastBox;
export function toast(msg, ms = 2600) {
  if (!toastBox) { toastBox = h('div.toasts'); document.body.append(toastBox); }
  const t = h('div.toast', {}, msg);
  toastBox.append(t);
  requestAnimationFrame(() => t.classList.add('show'));
  setTimeout(() => { t.classList.remove('show'); setTimeout(() => t.remove(), 300); }, ms);
}

let busyEl = null, busyCount = 0;
export function busy(msg) {
  busyCount++;
  if (!busyEl) { busyEl = h('div.busy', {}, h('div.busy-card', {}, h('div.spinner'), h('span.busy-msg', {}, msg))); document.body.append(busyEl); }
  else busyEl.querySelector('.busy-msg').textContent = msg;
  return () => { busyCount--; if (busyCount <= 0 && busyEl) { busyEl.remove(); busyEl = null; busyCount = 0; } };
}
export async function withBusy(msg, fn) {
  const done = busy(msg);
  try { return await fn(); } finally { done(); }
}

/** Modal dialog. content: Node; buttons: [{label, primary, danger, value, onClick}] — resolves with the value. */
export function modal({ title, content, buttons = [], width = 440, onOpen, dismissValue = null, cls }) {
  return new Promise((resolve) => {
    const prevFocus = document.activeElement;
    const close = (v) => { back.remove(); document.removeEventListener('keydown', onKey, true); prevFocus && prevFocus.focus && prevFocus.focus(); resolve(v); };
    const card = h('div.modal', { style: { width: width + 'px' }, class: cls, role: 'dialog' },
      title ? h('h2', {}, title) : null,
      h('div.modal-body', {}, content),
      buttons.length ? h('div.modal-actions', {}, buttons.map((b) => btn(b.label, async () => {
        if (b.onClick) { const r = await b.onClick(); if (r === false) return; close(r === undefined ? b.value : r); } else close(b.value);
      }, { primary: b.primary, danger: b.danger, tonal: b.tonal }))) : null);
    const back = h('div.modal-back', { onmousedown: (e) => { if (e.target === back) close(dismissValue); } }, card);
    const onKey = (e) => {
      if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); close(dismissValue); }
      else if (e.key === 'Enter' && !e.shiftKey && e.target.tagName !== 'TEXTAREA' && e.target.tagName !== 'BUTTON') {
        const p = card.querySelector('.modal-actions .primary'); if (p) { e.preventDefault(); e.stopPropagation(); p.click(); }
      }
      e.stopPropagation();
    };
    document.addEventListener('keydown', onKey, true);
    document.body.append(back);
    card.__close = close;
    setTimeout(() => { const f = card.querySelector('[autofocus], input, textarea, select'); if (f) { f.focus(); if (f.select && f.type === 'text') f.select(); } else card.querySelector('.modal-actions .primary')?.focus(); onOpen && onOpen(card, close); }, 0);
  });
}

export async function prompt(title, label, initial = '', confirm = 'OK') {
  const inp = h('input.field', { type: 'text', value: initial, placeholder: label, autofocus: true });
  const r = await modal({ title, content: h('label.lbl', {}, label, inp), buttons: [{ label: 'Cancel', value: null }, { label: confirm, primary: true, onClick: () => inp.value.trim() || false }] });
  return r;
}
export async function confirmBox(title, text, confirm = 'OK', danger = false) {
  return modal({ title, content: h('p.muted', {}, text), buttons: [{ label: 'Cancel', value: false }, { label: confirm, primary: !danger, danger, value: true }] });
}

/** Context / dropdown menu at a position or under an element. items: [{label, icon, onClick, key, checked, disabled} | '-'] */
export function menu(items, at) {
  closeMenus();
  const m = h('div.menu', { role: 'menu' });
  for (const it of items) {
    if (!it) continue;
    if (it === '-') { m.append(h('div.menu-sep')); continue; }
    if (it.header) { m.append(h('div.menu-head', {}, it.header)); continue; }
    m.append(h('button.menu-item', { disabled: it.disabled, onclick: () => { closeMenus(); it.onClick && it.onClick(); } },
      it.checked != null ? h('span.menu-check', {}, it.checked ? icon('check', 18) : null) : it.icon ? icon(it.icon, 18) : h('span.menu-check'),
      h('span.menu-label', {}, it.label), it.key ? h('span.menu-key', {}, it.key) : null));
  }
  document.body.append(m);
  let x, y;
  if (at instanceof Element) { const r = at.getBoundingClientRect(); x = r.left; y = r.bottom + 4; if (x + m.offsetWidth > innerWidth - 8) x = r.right - m.offsetWidth; }
  else { x = at.x; y = at.y; }
  x = Math.max(8, Math.min(x, innerWidth - m.offsetWidth - 8));
  if (y + m.offsetHeight > innerHeight - 8) y = Math.max(8, (at instanceof Element ? at.getBoundingClientRect().top - m.offsetHeight - 4 : innerHeight - m.offsetHeight - 8));
  m.style.left = x + 'px'; m.style.top = y + 'px';
  setTimeout(() => {
    const off = (e) => { if (!m.contains(e.target)) closeMenus(); };
    m.__off = off;
    document.addEventListener('mousedown', off, true);
  }, 0);
  const keys = (e) => {
    const btns = [...m.querySelectorAll('.menu-item:not([disabled])')];
    const i = btns.indexOf(document.activeElement);
    if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); closeMenus(); }
    else if (e.key === 'ArrowDown') { e.preventDefault(); e.stopPropagation(); btns[(i + 1) % btns.length]?.focus(); }
    else if (e.key === 'ArrowUp') { e.preventDefault(); e.stopPropagation(); btns[(i - 1 + btns.length) % btns.length]?.focus(); }
  };
  m.__keys = keys;
  document.addEventListener('keydown', keys, true);
  return m;
}
export function closeMenus() {
  document.querySelectorAll('.menu').forEach((m) => { if (m.__off) document.removeEventListener('mousedown', m.__off, true); if (m.__keys) document.removeEventListener('keydown', m.__keys, true); m.remove(); });
}

export const hexColor = (c) => '#' + (c & 0xffffff).toString(16).padStart(6, '0');
export const parseHex = (s) => parseInt(String(s).replace('#', ''), 16) & 0xffffff;

export const SWATCHES = [0x000000, 0x424242, 0x9e9e9e, 0xffffff, 0xd32f2f, 0xf57c00, 0xfbc02d, 0x388e3c, 0x1976d2, 0x7b1fa2, 0xc2185b, 0x00897b];

/** Colour picker button: swatches + custom colour. */
export function colorButton(value, onChange, title = 'Colour') {
  const dot = h('span.color-dot', { style: { background: hexColor(value) } });
  const b = h('button.ibtn.color-btn', { title }, dot);
  b.onclick = () => {
    const m = menu([], b);
    m.classList.add('swatches');
    for (const c of SWATCHES) m.append(h('button.swatch', { style: { background: hexColor(c) }, title: hexColor(c), onclick: () => { closeMenus(); set(c); } }));
    const inp = h('input', { type: 'color', value: hexColor(value), oninput: (e) => set(parseHex(e.target.value)) });
    m.append(h('label.swatch.custom', { title: 'Custom colour' }, icon('palette', 18), inp));
  };
  const set = (c) => { value = c; dot.style.background = hexColor(c); onChange(c); };
  b.setValue = (c) => { value = c; dot.style.background = hexColor(c); };
  return b;
}

export function fmtSize(b) { return b < 1024 ? b + ' B' : b < 1048576 ? Math.round(b / 1024) + ' KB' : (b / 1048576).toFixed(1) + ' MB'; }
export function fmtDate(ms) { return new Date(ms).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' }); }
export const isMac = false;
export const debounce = (fn, ms) => { let t; return (...a) => { clearTimeout(t); t = setTimeout(() => fn(...a), ms); }; };
