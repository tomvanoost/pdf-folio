// Natural voices (Piper): download once, then read aloud offline. Same voices as the Android app.
import { S, setSettings } from './state.js';
import { h, btn, modal, toast } from './ui.js';
import { NATURAL, refreshVoices, sampleVoice } from './tts.js';

const LANGS = { nl: 'Dutch', en: 'English', de: 'German', fr: 'French', es: 'Spanish' };
const clean = (e) => String((e && e.message) || e).replace(/^Error invoking remote method '[^']+': (Error: )?/, '');

/** Downloads a voice with a progress line in `status`. Returns true when it is ready. */
export async function installVoice(id, status) {
  const off = window.folio.on('voice:progress', (p) => {
    if (p.id !== id || !status) return;
    status.textContent = p.phase === 'download' ? `Downloading… ${Math.round(p.got / 1048576)}${p.total ? ' of ' + Math.round(p.total / 1048576) : ''} MB`
      : p.phase === 'unpack' ? 'Unpacking…' : 'Ready';
  });
  try { await window.folio.voiceInstall(id); await refreshVoices(); return true; }
  catch (e) { toast('The voice could not be downloaded: ' + clean(e), 5000); return false; }
  finally { off(); }
}

/** The list of natural voices with Download / Listen / Remove. */
export async function voicesDialog() {
  await refreshVoices();
  const body = h('div.voice-list');
  const render = () => {
    body.replaceChildren(...Object.entries(LANGS).flatMap(([lang, label]) => {
      const vs = NATURAL.filter((v) => v.lang === lang);
      if (!vs.length) return [];
      return [h('h3', { style: { margin: '14px 0 6px', fontSize: '13px' } }, label), ...vs.map((v) => {
        const status = h('span.muted', { style: { fontSize: '12.5px' } }, v.installed ? 'Downloaded' : '');
        const actions = v.installed
          ? [btn('Listen', () => sampleVoice('piper:' + v.id, S.settings.ttsRate || 0.95, 1)),
            btn('Remove', async () => { await window.folio.voiceRemove(v.id); await refreshVoices(); render(); })]
          : [btn('Download', async (e) => { e.currentTarget.disabled = true; if (await installVoice(v.id, status)) render(); else e.currentTarget.disabled = false; }, { primary: true })];
        return h('div.row', { style: { alignItems: 'center', gap: '10px', padding: '4px 0' } },
          h('div.grow', {}, h('b', {}, v.name), h('span.muted', {}, ' · ' + v.desc), h('br'), status), ...actions);
      })];
    }));
  };
  render();
  await modal({ title: 'Natural voices', width: 560, content: h('div', {},
    h('p.muted', {}, 'Free, open-source Piper voices. Each voice is downloaded once (about 60 MB) and then reads on this PC, without internet. A book is read with the first downloaded voice of its language, unless you pick one voice in Settings.'),
    h('div', { style: { maxHeight: '420px', overflow: 'auto' } }, body)),
  buttons: [{ label: 'Close', primary: true, value: true }] });
}

/**
 * Before reading: if there is no natural voice for this language yet, offer the default one once.
 * Returns when the choice is made (download done, or Windows voice).
 */
export async function offerVoice(lang) {
  await refreshVoices();
  const chosen = (S.settings.ttsVoice || '').replace(/^ai:.*/, '');
  if (chosen) return; // the user picked a voice
  if (NATURAL.some((v) => v.lang === lang && v.installed)) return;
  const def = NATURAL.find((v) => v.lang === lang);
  const asked = S.settings.voiceOffered || {};
  if (!def || asked[lang]) return;
  await setSettings({ voiceOffered: { ...asked, [lang]: true } });
  const status = h('p.muted', {});
  const r = await modal({ title: 'A natural voice for reading', width: 460,
    content: h('div', {}, h('p', {}, `Read this ${LANGS[lang] || ''} book with the natural voice ${def.name} (${def.desc})? It is free and downloaded once (about 60 MB); after that it works without internet.`),
      h('p.muted', {}, 'Later: Settings → Read-aloud voice → Natural voices.'), status),
    buttons: [{ label: 'Use a Windows voice', value: false }, { label: 'Download ' + def.name, primary: true, onClick: async () => { status.textContent = 'Starting download…'; return await installVoice(def.id, status); } }] });
  return r;
}
