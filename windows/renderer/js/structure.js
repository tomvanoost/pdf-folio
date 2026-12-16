// Book parts (Part 2, Deel 3, Book II, …) and document structure (headings, paragraphs, chapters),
// ported from the Android app.

const NUMW = '(\\d{1,3}|[ivxlc]{1,7}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|' +
  'thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|een|twee|drie|vier|vijf|zes|zeven|acht|negen|tien|' +
  'elf|twaalf|dertien|veertien|vijftien|zestien|zeventien|achttien|negentien|twintig|first|second|third|eerste|tweede|derde)';
const WORDS = 'chapter|hoofdstuk|chapitre|kapitel|cap[ií]tulo|capitolo|part|deel|book|boek|section|sectie|act|episode|aflevering';
export const chapterStart = new RegExp(`^(${WORDS})\\s+${NUMW}\\b[.:\\-–—]?`, 'i');
const namedSection = new RegExp('^(prologue|proloog|prolog|epilogue|epiloog|epilog|introduction|inleiding|preface|voorwoord|foreword|afterword|nawoord|' +
  'contents|inhoud|inhoudsopgave|table of contents|appendix|bijlage|acknowledg(e)?ments|dankwoord|conclusion|conclusie|summary|samenvatting)\\b.{0,50}$', 'i');
const pageNumber = /^(page|pagina|p\.)?\s*\d{1,4}(\s*(of|\/|van)\s*\d{1,4})?$|^[-–—]\s*\d{1,4}\s*[-–—]$|^[ivxlc]{1,6}$/i;

const norm = (s) => s.toLowerCase().replace(/[0-9ivxlc]+$|^[0-9]+/g, '').replace(/[^\p{L}]+/gu, ' ').trim();

export function bodySize(all) {
  const by = new Map();
  for (const l of all) { const k = Math.floor(l.fontSize * 2) / 2; by.set(k, (by.get(k) || 0) + l.text.length); }
  let best = 11, n = -1;
  for (const [k, v] of by) if (v > n) { best = k; n = v; }
  return Math.max(4, best);
}

function runningHeaders(lines) {
  const pages = Object.values(lines);
  if (pages.length < 4) return new Set();
  const seen = new Map();
  for (const ls of pages) {
    const s = [...ls].sort((a, b) => a.top - b.top);
    new Set([...s.slice(0, 2), ...s.slice(-2)].map((l) => norm(l.text)).filter(Boolean)).forEach((k) => seen.set(k, (seen.get(k) || 0) + 1));
  }
  return new Set([...seen].filter(([, v]) => v >= 3 && v >= pages.length * 0.3).map(([k]) => k));
}

const speakerRe = /^\p{Lu}[\p{Lu}'’\-]{1,19}(?: \p{Lu}[\p{Lu}'’\-]{0,19}){0,2}$/u; // 1 to 3 words in capitals
const SAYS = { nl: 'zegt', en: 'says', de: 'sagt', fr: 'dit', es: 'dice' };
/** Speech bubble: the message first, then who says it ("… kan dat! zegt De verkoper."). */
function withSpeaker(text, name, verb) {
  if (/[!?…]+["”’)\]]*$/.test(text)) return `${text} ${verb} ${name}.`;
  return `${text.replace(/[.,;:]+$/, '')}, ${verb} ${name}.`;
}
/** lines: { pageIndex: [line] } → { pages: { pageIndex: [{heading, text}] }, chapters: [{title, page, level}] } */
export function analyze(lines) {
  const all = Object.values(lines).flat();
  if (!all.length) return { pages: {}, chapters: [] };
  const body = bodySize(all);
  const boldBody = all.reduce((s, l) => s + (l.bold ? l.text.length : 0), 0) > all.reduce((s, l) => s + l.text.length, 0) / 2;
  const furniture = runningHeaders(lines);
  const says = SAYS[language(all.slice(0, 3000).map((l) => l.text).join(' '))] || 'says';
  const pages = {}, chapters = [];
  for (const p of Object.keys(lines).map(Number).sort((a, b) => a - b)) {
    const ls = [...lines[p]].sort((a, b) => a.top - b.top || a.left - b.left);
    const blocks = [];
    let para = '', heading = '', prev = null, speaker = '';
    const maxRight = Math.max(0, ...ls.map((l) => l.right));
    const flushPara = () => { if (para.trim()) { blocks.push({ heading: false, text: speaker ? withSpeaker(para.trim(), speaker, says) : para.trim() }); speaker = ''; } para = ''; };
    const flushHeading = () => {
      const h = heading.trim();
      if (h) { blocks.push({ heading: true, text: h }); chapters.push({ title: h.slice(0, 90), page: p, level: chapterStart.test(h) || namedSection.test(h) ? 0 : 1 }); }
      heading = '';
    };
    ls.forEach((l, i) => {
      const t = l.text.trim();
      if (!t) return;
      const big = l.fontSize >= body * 1.25;
      const edge = i < 2 || i >= ls.length - 2;
      if (edge && !big && (pageNumber.test(t) || furniture.has(norm(t)))) return;
      // a name in capitals (1 to 3 words) above a speech bubble: read after the message ("…, zegt Naam."), not as a heading
      const nx = ls[i + 1];
      if (speakerRe.test(t) && l.fontSize < body * 1.6 && nx && nx.text.trim() && !chapterStart.test(t) && !namedSection.test(t) &&
          nx.top - l.bottom < l.fontSize * 1.5 &&
          (/\p{Ll}/u.test(nx.text) || !!nx.bold !== !!l.bold || Math.abs(nx.fontSize - l.fontSize) > 0.5)) {
        flushPara(); flushHeading();
        speaker = t.charAt(0) + t.slice(1).toLowerCase();
        prev = l; return;
      }
      const short = t.length <= 90;
      const isHeading = short && (
        (big && ((t.match(/[\p{L}\p{N}]/gu) || []).length >= 2 || /^\d+$/.test(t))) ||
        new RegExp(chapterStart.source + '$', 'i').test(t) || (chapterStart.test(t) && t.length <= 60 && !t.endsWith(',')) ||
        (namedSection.test(t) && t.length <= 40) ||
        (l.bold && !boldBody && t.length <= 70 && !t.endsWith('.') && !t.endsWith(',') && t.split(' ').length <= 10 &&
          (!prev || l.top - prev.bottom > l.fontSize * 0.4)));
      const inline = !isHeading && t.length > 60 ? t.match(chapterStart) : null;
      if (isHeading) {
        flushPara();
        if (heading) heading += /[\p{L}\p{N}]$/u.test(heading) ? '. ' : ' ';
        heading += t;
      } else if (inline && inline.index === 0) {
        flushPara(); flushHeading();
        heading = inline[0].replace(/[.:\-–—]+$/, ''); flushHeading();
        para = t.slice(inline[0].length).trim();
      } else {
        flushHeading();
        const pv = prev;
        const newPara = pv && para && (speaker ? l.top - pv.bottom > l.fontSize * 0.9 : (
          l.top - pv.bottom > l.fontSize * 0.9 ||
          ('.!?"”:'.includes(pv.text.trimEnd().slice(-1)) && pv.right < maxRight - body * 4) ||
          (l.left - pv.left > body * 1.2 && '.!?"”'.includes(pv.text.trimEnd().slice(-1)))));
        if (newPara) flushPara();
        if (para.endsWith('-') && /^\p{Ll}/u.test(t)) para = para.slice(0, -1);
        else if (para) para += ' ';
        para += t;
      }
      prev = l;
    });
    flushHeading(); flushPara();
    pages[p] = blocks;
  }
  const counts = new Map();
  for (const c of chapters) counts.set(norm(c.title), (counts.get(norm(c.title)) || 0) + 1);
  const pc = Object.keys(lines).length;
  return { pages, chapters: chapters.filter((c) => (counts.get(norm(c.title)) || 0) <= Math.max(2, pc / 4)) };
}

export function language(text) {
  const words = text.toLowerCase().split(/[^\p{L}]+/u).slice(0, 4000);
  const sets = {
    nl: 'de het een en van ik niet dat is op je zijn met voor maar wat naar ook', en: 'the and of to a is i that it was you he she with for but what this',
    de: 'der die das und ist nicht ich ein eine zu mit auf sie es', fr: 'le la les et est un une je pas que des du dans il elle',
    es: 'el la los las y es un una que no de en por con',
  };
  let best = 'en', n = 3;
  for (const [k, v] of Object.entries(sets)) { const s = new Set(v.split(' ')); const c = words.filter((w) => s.has(w)).length; if (c > n) { best = k; n = c; } }
  return best;
}

// ---------------- book parts ----------------
const PW = { one: 1, two: 2, three: 3, four: 4, five: 5, six: 6, seven: 7, eight: 8, nine: 9, ten: 10, eleven: 11, twelve: 12, first: 1, second: 2, third: 3,
  fourth: 4, fifth: 5, sixth: 6, een: 1, twee: 2, drie: 3, vier: 4, vijf: 5, zes: 6, zeven: 7, acht: 8, negen: 9, tien: 10, elf: 11, twaalf: 12,
  eerste: 1, tweede: 2, derde: 3, vierde: 4, vijfde: 5 };
const PNUM = '(\\d{1,3}|[ivxlc]{1,7}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|een|twee|drie|vier|vijf|zes|zeven|acht|negen|tien|elf|twaalf)';
const labelled = new RegExp(`(?:^|[\\s_\\-.(\\[#,])(?:part|pt|deel|dl|volume|vol|book|boek|tome|tomo|band|bd|episode|ep|nr|no|number|nummer|#)\\.?\\s*${PNUM}(?=$|[\\s_\\-.)\\]:,])`, 'i');
const ordinal = /(?:^|[\s_\-(])(first|second|third|fourth|fifth|eerste|tweede|derde|vierde|vijfde)\s+(?:part|book|volume|deel|boek)\b/i;
const trailing = /[\s_\-(#]+(\d{1,2}|[ivx]{1,4})\)?$/i;
const leading = /^(\d{1,2})\s*[-._)]\s+/;

function roman(s) {
  const v = { i: 1, v: 5, x: 10, l: 50, c: 100 };
  let t = 0;
  for (let i = 0; i < s.length; i++) { const a = v[s[i]], b = v[s[i + 1]] || 0; if (!a) return null; t += a < b ? -a : a; }
  return t >= 1 && t <= 399 ? t : null;
}
export function toNumber(s) {
  const l = s.toLowerCase();
  if (/^\d+$/.test(l)) { const n = +l; return n >= 1 && n <= 999 ? n : null; }
  if (PW[l]) return PW[l];
  if (/^[ivxlc]+$/.test(l)) return roman(l);
  return null;
}
export function seriesKey(s) {
  return s.normalize('NFD').replace(/\p{M}+/gu, '').toLowerCase().replace(/\b(the|de|het|een|a|an)\b/g, ' ').replace(/[^a-z0-9]+/g, ' ').trim();
}
const cut = (t, m) => t.slice(0, m.index) + t.slice(m.index + m[0].length);
export function fromTitle(title) {
  const t = title.replace(/_/g, ' ').trim();
  // the series name is what comes before the part number ("Wings of Fire 2 - The Lost Heir" → "wings of fire")
  const key = (m) => seriesKey(t.slice(0, m.index)) || seriesKey(cut(t, m));
  let m = t.match(labelled); if (m) { const n = toNumber(m[1]); if (n) return [key(m), n]; }
  m = t.match(ordinal); if (m && PW[m[1].toLowerCase()]) return [key(m), PW[m[1].toLowerCase()]];
  m = t.match(trailing); if (m) { const n = toNumber(m[1]); if (n) return [key(m), n]; }
  m = t.match(/\s(\d{1,2})\s*[-–—:]\s/); if (m) { const n = toNumber(m[1]); if (n) return [key(m), n]; }
  m = t.match(leading); if (m) { const n = toNumber(m[1]); if (n) return [seriesKey(cut(t, m)), n]; }
  return [seriesKey(t), null];
}
export function fromText(firstLines) {
  const re = new RegExp(`^(?:part|deel|book|boek|volume|tome|band)\\s+${PNUM}$`, 'i');
  for (const l of firstLines) {
    const t = l.trim().replace(/[.:]+$/, '');
    if (t.length > 30) continue;
    let m = t.match(re); if (m) { const n = toNumber(m[1]); if (n) return n; }
    m = (' ' + t).match(ordinal); if (m && PW[m[1].toLowerCase()]) return PW[m[1].toLowerCase()];
  }
  return null;
}

/** Part info from the file name and the cached look inside the PDF. cache: { key → number (0 = none) } */
export function partInfo(file, cache) {
  const name = file.name.replace(/\.pdf$/i, '');
  const [series, n] = fromTitle(name);
  if (n) return { series, part: n, found: true };
  const c = cache[file.path + '|' + Math.round(file.mtime)];
  return c > 0 ? { series, part: c, found: true } : { series, part: 1, found: false };
}
export function needsScan(file, cache) {
  return fromTitle(file.name.replace(/\.pdf$/i, ''))[1] == null && cache[file.path + '|' + Math.round(file.mtime)] == null;
}
/** Which series each PDF belongs to. A PDF without a number joins a series when its name starts with that series' name. */
export function groups(files, cache) {
  const info = new Map(files.map((f) => [f, partInfo(f, cache)]));
  const names = new Set([...info.values()].filter((i) => i.found && i.series).map((i) => i.series));
  const out = new Map();
  for (const f of files) {
    const i = info.get(f);
    const key = i.series || seriesKey(f.name.replace(/\.pdf$/i, ''));
    const match = [...names].filter((n) => key === n || key.startsWith(n + ' ')).sort((a, b) => a.length - b.length)[0];
    out.set(f, match || key || f.name.toLowerCase());
  }
  return out;
}
export function sortByPart(files, cache, latestFirst) {
  const info = new Map(files.map((f) => [f, partInfo(f, cache)]));
  const g = groups(files, cache);
  return [...files].sort((a, b) => {
    const sa = g.get(a), sb = g.get(b);
    if (sa !== sb) return sa.localeCompare(sb);
    const d = info.get(a).part - info.get(b).part;
    if (d) return latestFirst ? -d : d;
    return a.name.toLowerCase().localeCompare(b.name.toLowerCase());
  });
}
export function inSeries(f, siblings, cache, g) {
  if (partInfo(f, cache).found) return true;
  g = g || groups(siblings.includes(f) ? siblings : [...siblings, f], cache);
  const k = g.get(f);
  return !!k && siblings.some((o) => o !== f && g.get(o) === k && partInfo(o, cache).found);
}
