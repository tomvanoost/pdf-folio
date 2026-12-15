// Settings and the keyboard shortcuts overview.
import { S, setSettings } from './state.js';
import { h, modal, btn } from './ui.js';
import { voices, sampleVoice, NATURAL, refreshVoices } from './tts.js';
import { voicesDialog } from './voices.js';

export const VIEW_MODES = [['SINGLE', 'Single page'], ['DOUBLE', 'Two pages side by side'], ['AUTO', 'Auto: two pages when the window is wide'], ['SCROLL', 'Continuous scroll']];
export const THEMES = [['NORMAL', 'Normal'], ['SEPIA', 'Sepia'], ['NIGHT', 'Night']];

const select = (opts, value, onChange) => {
  const s = h('select.field', { onchange: () => onChange(s.value) }, opts.map(([v, l]) => h('option', { value: v, selected: v === value }, l)));
  return s;
};

export async function openSettings() {
  const st = { ...S.settings };
  const rootEl = h('input.field', { type: 'text', value: st.root, readOnly: true });
  const voiceSel = h('select.field');
  const fillVoices = () => {
    const vs = voices(), nat = NATURAL.filter((v) => v.installed);
    voiceSel.replaceChildren(h('option', { value: '' }, 'Automatic (a natural voice for the book’s language if downloaded, else the best Windows voice)'),
      nat.length ? h('optgroup', { label: 'Natural voices (downloaded)' }, nat.map((v) => h('option', { value: 'piper:' + v.id, selected: 'piper:' + v.id === st.ttsVoice }, `${v.name}: ${v.desc}`))) : null,
      h('optgroup', { label: 'Windows voices' }, vs.map((v) => h('option', { value: v.name, selected: v.name === st.ttsVoice }, `${v.name} (${v.lang})`))));
  };
  await refreshVoices();
  fillVoices();
  speechSynthesis.onvoiceschanged = fillVoices;
  voiceSel.onchange = () => { st.ttsVoice = voiceSel.value; };
  const rate = h('input', { type: 'range', min: 0.5, max: 1.6, step: 0.05, value: st.ttsRate, oninput: () => { st.ttsRate = +rate.value; rateLbl.textContent = rate.value + '×'; } });
  const rateLbl = h('span', {}, st.ttsRate + '×');
  const pitch = h('input', { type: 'range', min: 0.6, max: 1.5, step: 0.05, value: st.ttsPitch, oninput: () => { st.ttsPitch = +pitch.value; } });
  const content = h('div', { style: { minWidth: '520px' } },
    h('div.settings-section', {}, h('h3', {}, 'Library'),
      h('label.lbl', {}, 'PDF folder (Unsorted = PDFs directly in it; every folder inside gets a tab)',
        h('div.row', {}, rootEl, btn('Change…', async () => { const p = await window.folio.dialogFolder(st.root); if (p) { st.root = p; rootEl.value = p; } })))),
    h('div.settings-section', {}, h('h3', {}, 'Look'),
      h('div.row', {}, h('label.lbl.grow', {}, 'App colours', select([['light', 'Light'], ['dark', 'Dark']], st.appTheme, (v) => { st.appTheme = v; })),
        h('label.lbl.grow', {}, 'Page colours when reading', select(THEMES, st.theme, (v) => { st.theme = v; })))),
    h('div.settings-section', {}, h('h3', {}, 'Reading'),
      h('label.lbl', {}, 'Page layout', select(VIEW_MODES, st.viewMode, (v) => { st.viewMode = v; })),
      h('label.lbl', {}, 'Read-aloud voice', h('div.row', {}, voiceSel, btn('Play sample', () => sampleVoice(voiceSel.value, st.ttsRate, st.ttsPitch)))),
      h('div.row', {}, h('label.lbl.grow', {}, h('span', {}, 'Speed ', rateLbl), rate), h('label.lbl.grow', {}, 'Pitch', pitch)),
      h('div.row', { style: { alignItems: 'center' } }, btn('Natural voices…', async () => { await voicesDialog(); fillVoices(); }),
        h('span.muted', { style: { fontSize: '12.5px' } }, 'Free Piper voices: download once, then they read without internet.'))),
    h('div.settings-section', {}, h('h3', {}, 'AI (Google Gemini)'),
      h('label.lbl', {}, 'Model', select([['gemini-3-flash-preview', 'Smart: Gemini 3 Flash (recommended)'], ['gemini-flash-lite-latest', 'Fast: Gemini Flash-Lite']], st.aiModel, (v) => { st.aiModel = v; })),
      h('div.muted', { style: { fontSize: '12.5px' } }, S.info.hasAi ? 'The AI key is built in.' : 'No AI key is built into this version.')),
    h('div.settings-section', {}, h('h3', {}, 'About'),
      h('div.muted', {}, `PDF Folio for Windows ${S.info.version}. OCR and Office conversion by Nutrient ${S.info.hasNutrient ? '(on)' : '(not set up)'}. PDF display by pdf.js, editing by pdf-lib. Voices: Piper via sherpa-onnx (open source). Icons: Material Design Icons. Fonts: Lato, PT Serif, Courier Prime, Patrick Hand, Pacifico, Liberation Sans (SIL Open Font License).`)));
  const ok = await modal({ title: 'Settings', content, width: 620, buttons: [{ label: 'Cancel', value: false }, { label: 'Save', primary: true, value: true }] });
  speechSynthesis.cancel();
  if (!ok) return false;
  await setSettings({ root: st.root, appTheme: st.appTheme, theme: st.theme, viewMode: st.viewMode, ttsVoice: st.ttsVoice, ttsRate: st.ttsRate, ttsPitch: st.ttsPitch, aiModel: st.aiModel });
  return true;
}

const KEYS = [
  ['Everywhere', [['Ctrl+V', 'Paste: a picture or PDF file (library), a picture or text onto the page (editor), a picture into the AI chat'], ['Ctrl+C', 'Copy selected text, or the selected item in the editor'], ['F1', 'This list'], ['Esc', 'Back / close']]],
  ['Library', [['Ctrl+N', 'New PDF'], ['Ctrl+Shift+N', 'New folder'], ['Ctrl+O', 'Open a PDF from anywhere'], ['Ctrl+F', 'Search'], ['Arrows, Enter', 'Pick and open a PDF'], ['E', 'Edit the selected PDF'], ['F2', 'Rename'], ['M', 'Move to folder'], ['Ctrl+D', 'Duplicate'], ['Delete', 'Delete (Recycle Bin)'], ['Ctrl+Tab', 'Next folder tab']]],
  ['Reader', [['→ ← PgDn PgUp Space', 'Next / previous page'], ['Home / End', 'First / last page'], ['Ctrl+G', 'Go to page'], ['Ctrl+F, F3', 'Search, next result'], ['Ctrl+D', 'Bookmark this page'], ['Ctrl + / Ctrl −, Ctrl+wheel', 'Zoom'], ['Ctrl+0', 'Fit page'], ['1 / 2 / 3', 'Single / two pages / scroll'], ['R', 'Read aloud (space pauses)'], ['Ctrl+E', 'Edit'], ['F11', 'Full screen']]],
  ['Editor', [['Ctrl+S', 'Save'], ['Ctrl+Shift+S', 'Save as'], ['Ctrl+Z / Ctrl+Y', 'Undo / redo'], ['Delete', 'Delete the selected item'], ['Ctrl+C / Ctrl+X / Ctrl+V', 'Copy / cut / paste items, pictures and text'], ['Ctrl+D', 'Duplicate item'], ['Arrows (Shift = 10×)', 'Nudge the selected item'], ['V T E I P H U S W R', 'Tools: select, text, edit text, image, pen, highlight, underline, strike, whiteout, shapes'], ['Ctrl+J', 'AI panel'], ['Enter / Esc', 'Finish / cancel text editing (Shift+Enter: new line)']]],
];
export function shortcutsDialog() {
  const content = h('div', { style: { columns: 2, columnGap: '28px' } }, KEYS.map(([t, rows]) => h('div', { style: { breakInside: 'avoid', marginBottom: '14px' } },
    h('h3', { style: { fontSize: '13px', margin: '0 0 6px', color: 'var(--accent)' } }, t),
    h('table.keys-table', {}, rows.map(([k, d]) => h('tr', {}, h('td', {}, h('span.kbd', {}, k)), h('td', {}, d)))))));
  return modal({ title: 'Keyboard shortcuts', content, width: 900, buttons: [{ label: 'Close', primary: true }] });
}
