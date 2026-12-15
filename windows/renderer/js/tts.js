// Read aloud with free natural Piper voices or the Windows voices: sentence by sentence, calm pauses, slower chapter titles,
// page numbers and running headers skipped (that is done by the document structure).
import { S } from './state.js';

/** Natural voices (Piper, free and open source, made on this PC once downloaded). Filled by refreshVoices(). */
export let NATURAL = [];
export async function refreshVoices() { try { NATURAL = await window.folio.voiceList(); } catch { NATURAL = []; } return NATURAL; }
let naturalFailed = false;
/**
 * The natural voice to read a book in this language, or null for a Windows voice.
 * Setting "piper:<id>" = that voice; "" (automatic) = the first downloaded voice of the book's language.
 */
export function naturalVoice(lang) {
  if (naturalFailed) return null;
  let v = S.settings.ttsVoice || '';
  if (v.startsWith('ai:')) v = ''; // old Google voice setting
  if (v.startsWith('piper:')) { const x = NATURAL.find((n) => n.id === v.slice(6) && n.installed); if (x) return x.id; }
  else if (v) return null; // a Windows voice was chosen
  const same = NATURAL.find((n) => n.installed && n.lang === lang);
  return same ? same.id : null;
}
/** The default natural voice of a language (first in the list), installed or not. */
export const defaultNatural = (lang) => NATURAL.find((n) => n.lang === lang) || null;

export function voices() {
  return speechSynthesis.getVoices().slice().sort((a, b) => a.lang.localeCompare(b.lang) || a.name.localeCompare(b.name));
}
function score(v) {
  const n = v.name.toLowerCase();
  return (n.includes('natural') ? 40 : 0) + (n.includes('neural') ? 30 : 0) + (n.includes('online') ? 10 : 0) + (v.localService ? 5 : 0) + (n.includes('microsoft') ? 3 : 0);
}
export function bestVoice(lang) {
  const vs = speechSynthesis.getVoices();
  if (S.settings.ttsVoice) { const v = vs.find((x) => x.name === S.settings.ttsVoice); if (v) return v; }
  const same = vs.filter((v) => v.lang.toLowerCase().startsWith(lang));
  return same.sort((a, b) => score(b) - score(a))[0] || vs.find((v) => v.default) || vs[0] || null;
}
let sampleAudio = null;
export async function sampleVoice(name, rate, pitch) {
  speechSynthesis.cancel();
  if (sampleAudio) sampleAudio.pause();
  const nl = 'Hallo! Zo klink ik als ik je boek voorlees.', en = 'Hello! This is how I sound when I read your book.';
  if (name.startsWith('piper:')) {
    const v = NATURAL.find((n) => n.id === name.slice(6));
    try {
      const url = await window.folio.ttsSpeak(v && v.lang === 'nl' ? nl : v && v.lang !== 'en' ? ({ de: 'Hallo! So klinge ich, wenn ich dein Buch vorlese.', fr: 'Bonjour ! Voici ma voix quand je lis ton livre.', es: '¡Hola! Así sueno cuando leo tu libro.' })[v.lang] || en : en, name.slice(6), false);
      sampleAudio = new Audio(url); sampleAudio.playbackRate = rate / 0.95; sampleAudio.play();
    } catch (e) { const { toast } = await import('./ui.js'); toast('This voice could not be played: ' + String(e.message || e).replace(/^Error invoking remote method '[^']+': (Error: )?/, '')); }
    return;
  }
  const v = speechSynthesis.getVoices().find((x) => x.name === name) || bestVoice('nl');
  const u = new SpeechSynthesisUtterance(v && v.lang.startsWith('nl') ? nl : en);
  if (v) { u.voice = v; u.lang = v.lang; }
  u.rate = rate; u.pitch = pitch;
  speechSynthesis.speak(u);
}

export function sentences(text) {
  const out = [];
  const re = /[^.!?…]+(?:[.!?…]+["”’)\]]*|$)\s*/g;
  let m;
  while ((m = re.exec(text))) {
    const s = m[0].trim();
    if (!s) { if (re.lastIndex >= text.length) break; continue; }
    // keep abbreviations like "Mr." "dr." "e.g." together with the next part
    if (out.length && /\b(mr|mrs|ms|dr|st|nr|vs|e\.g|i\.e|bijv|dhr|mevr|blz|ca|o\.a)\.$/i.test(out[out.length - 1])) out[out.length - 1] += ' ' + s;
    else out.push(s);
    if (re.lastIndex >= text.length) break;
  }
  return out.flatMap((s) => (s.length > 260 ? s.split(/(?<=[,;:])\s+/) : [s]));
}

/**
 * Blocks of a page → what is read. With a natural voice the text goes in pieces of up to about 300 characters
 * (over paragraph ends, which the voice pauses at by itself); the first piece of a page is one sentence,
 * so reading starts quickly. Windows voices read sentence by sentence.
 */
export function buildParts(blocks, ai) {
  const parts = [];
  if (!ai) {
    for (const b of blocks) {
      if (b.heading) parts.push({ pause: 500 }, { text: b.text, heading: true }, { pause: 700 });
      else { for (const s of sentences(b.text)) parts.push({ text: s }); parts.push({ pause: 450 }); }
    }
    return parts;
  }
  let chunk = '', first = true;
  const flush = () => { if (chunk.trim()) parts.push({ text: chunk.trim() }); chunk = ''; };
  for (const b of blocks) {
    if (b.heading) { flush(); parts.push({ pause: 300 }, { text: b.text, heading: true }, { pause: 500 }); first = false; continue; }
    if (chunk) chunk += '\n\n';
    for (const s of sentences(b.text)) {
      if (first) { parts.push({ text: s }); first = false; continue; }
      if (chunk.trim() && chunk.length + s.length + 1 > 300) flush();
      chunk += (chunk && !chunk.endsWith('\n\n') ? ' ' : '') + s;
    }
  }
  flush();
  return parts;
}

export class ReadAloud {
  /** getBlocks(page) → Promise<[{heading, text}]> */
  constructor({ getBlocks, pageCount, lang, onPage, onSentence, onState }) {
    Object.assign(this, { getBlocks, pageCount, lang, onPage, onSentence, onState });
    this.active = false; this.paused = false; this.page = 0; this.parts = []; this.i = 0; this.session = 0;
  }
  async start(page, at = 0) {
    speechSynthesis.cancel(); if (this.audio) this.audio.pause();
    this.session++;
    const sess = this.session;
    this.active = true; this.paused = false; this.page = page;
    this.onState && this.onState();
    const blocks = await this.getBlocks(page);
    if (sess !== this.session) return;
    this.ai = naturalVoice(this.lang);
    this.parts = buildParts(blocks, !!this.ai);
    this.i = Math.max(0, Math.min(at, this.parts.length));
    if (at < 0) { // from the end (previous sentence over a page boundary)
      let j = this.parts.length - 1; while (j > 0 && !this.parts[j].text) j--; this.i = j;
    }
    this.onPage && this.onPage(page);
    this.step(sess);
  }
  step(sess) {
    if (sess !== this.session || !this.active || this.paused) return;
    if (this.i >= this.parts.length) {
      if (this.page + 1 < this.pageCount) { setTimeout(() => sess === this.session && this.start(this.page + 1), 300); }
      else this.stop();
      return;
    }
    const p = this.parts[this.i];
    if (p.pause) { this.timer = setTimeout(() => { this.i++; this.step(sess); }, p.pause / (S.settings.ttsRate || 1)); return; }
    if (this.ai) return this.stepAi(sess, p);
    const u = new SpeechSynthesisUtterance(p.text);
    const v = bestVoice(this.lang);
    if (v) { u.voice = v; u.lang = v.lang; }
    u.rate = (S.settings.ttsRate || 0.95) * (p.heading ? 0.9 : 1);
    u.pitch = S.settings.ttsPitch || 1;
    u.onstart = () => { if (sess === this.session) this.onSentence && this.onSentence(p.text, !!p.heading, this.page); };
    u.onend = () => { if (sess === this.session && !this.paused) { this.i++; this.step(sess); } };
    u.onerror = (e) => { if (sess === this.session && e.error !== 'interrupted' && e.error !== 'canceled') { this.i++; this.step(sess); } };
    speechSynthesis.speak(u);
  }
  /** Natural AI voice: each sentence is made online (and cached); the next ones are prepared while this one plays. */
  /** Natural voice: each piece is made on this PC (and cached); the next ones are made while this one plays. */
  async stepAi(sess, p) {
    const voice = this.ai;
    this.audioCache = this.audioCache || new Map();
    const get = (k) => {
      const part = this.parts[k];
      if (!part || !part.text) return null;
      const key = voice + '|' + part.text + '|' + !!part.heading;
      if (!this.audioCache.has(key)) {
        const pr = window.folio.ttsSpeak(part.text, voice, !!part.heading);
        pr.catch(() => this.audioCache.get(key) === pr && this.audioCache.delete(key));
        this.audioCache.set(key, pr);
        while (this.audioCache.size > 40) this.audioCache.delete(this.audioCache.keys().next().value);
      }
      return this.audioCache.get(key);
    };
    let url;
    try { url = await get(this.i); }
    catch (e) {
      if (sess !== this.session) return;
      naturalFailed = true; this.ai = null;
      const { toast } = await import('./ui.js');
      toast('The natural voice did not work (' + String(e.message || e).replace(/^Error invoking remote method '[^']+': (Error: )?/, '').slice(0, 80) + '). Using a Windows voice.', 5000);
      return this.start(this.page, 0);
    }
    if (sess !== this.session || !this.active || this.paused) return;
    for (let k = this.i + 1, n = 0; k < this.parts.length && n < 2; k++) if (this.parts[k].text) { get(k).catch(() => {}); n++; }
    const a = this.audio = new Audio(url);
    a.playbackRate = (S.settings.ttsRate || 0.95) / 0.95;
    a.onplay = () => { if (sess === this.session) this.onSentence && this.onSentence(p.text, !!p.heading, this.page); };
    a.onended = () => { if (sess === this.session && !this.paused) { this.i++; this.step(sess); } };
    a.onerror = () => { if (sess === this.session) { this.i++; this.step(sess); } };
    a.play().catch(() => {});
  }
  pause() { if (!this.active) return; this.paused = true; clearTimeout(this.timer); speechSynthesis.cancel(); if (this.audio) this.audio.pause(); this.session++; this.onState && this.onState(); }
  resume() { if (!this.active) return; this.paused = false; const s = ++this.session; this.onState && this.onState(); this.step(s); }
  toggle() { this.paused ? this.resume() : this.pause(); }
  stop() { this.active = false; this.paused = false; this.session++; clearTimeout(this.timer); speechSynthesis.cancel(); if (this.audio) this.audio.pause(); this.onState && this.onState(); }
  next() { if (!this.active) return; const s = ++this.session; speechSynthesis.cancel(); if (this.audio) this.audio.pause(); clearTimeout(this.timer); this.paused = false;
    let j = this.i + 1; while (j < this.parts.length && !this.parts[j].text) j++; this.i = j; this.step(s); }
  prev() { if (!this.active) return; const s = ++this.session; speechSynthesis.cancel(); if (this.audio) this.audio.pause(); clearTimeout(this.timer); this.paused = false;
    let j = this.i - 1; while (j >= 0 && !this.parts[j].text) j--;
    if (j < 0) { if (this.page > 0) return this.start(this.page - 1, -1); j = 0; }
    this.i = j; this.step(s); }
}
