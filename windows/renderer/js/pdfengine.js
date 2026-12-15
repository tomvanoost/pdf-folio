// PDF engine: reads the text drawing commands of a page (to find editable lines with their own font,
// size and colour), removes original text exactly where it was changed, and writes editor items
// into the PDF with pdf-lib. Coordinates given to/returned from this module are "display points":
// origin at the top-left of the page as the user sees it (rotation and crop box handled).

const { PDFDocument, PDFName, PDFArray, PDFDict, PDFRef, PDFNumber, PDFString, PDFHexString, PDFRawStream,
  PDFStream, decodePDFRawStream, rgb, degrees } = window.PDFLib;

// ---------------- content stream lexer ----------------
const WS = new Set([0, 9, 10, 12, 13, 32]);
const DELIM = new Set([40, 41, 60, 62, 91, 93, 123, 125, 47, 37]);

export function lex(bytes) {
  const toks = [];
  const n = bytes.length;
  let i = 0;
  const stack = []; // for arrays
  const push = (t) => { if (stack.length) stack[stack.length - 1].items.push(t); else toks.push(t); };
  while (i < n) {
    const c = bytes[i];
    if (WS.has(c)) { i++; continue; }
    if (c === 37) { while (i < n && bytes[i] !== 10 && bytes[i] !== 13) i++; continue; } // comment
    const start = i;
    if (c === 40) { // (literal string)
      let depth = 1; i++;
      const out = [];
      while (i < n && depth > 0) {
        let b = bytes[i];
        if (b === 92) { // backslash
          i++; b = bytes[i];
          if (b === 110) out.push(10); else if (b === 114) out.push(13); else if (b === 116) out.push(9);
          else if (b === 98) out.push(8); else if (b === 102) out.push(12);
          else if (b === 13) { if (bytes[i + 1] === 10) i++; }
          else if (b === 10) { /* line continuation */ }
          else if (b >= 48 && b <= 55) {
            let v = b - 48, k = 0;
            while (k < 2 && bytes[i + 1] >= 48 && bytes[i + 1] <= 55) { i++; v = v * 8 + bytes[i] - 48; k++; }
            out.push(v & 255);
          } else out.push(b);
          i++; continue;
        }
        if (b === 40) depth++;
        if (b === 41) { depth--; if (depth === 0) { i++; break; } }
        out.push(b); i++;
      }
      push({ t: 's', v: Uint8Array.from(out), start, end: i });
      continue;
    }
    if (c === 60 && bytes[i + 1] === 60) { // << dict >> : skip as raw (only used in BDC/inline image params)
      let depth = 0;
      while (i < n) {
        if (bytes[i] === 60 && bytes[i + 1] === 60) { depth++; i += 2; continue; }
        if (bytes[i] === 62 && bytes[i + 1] === 62) { depth--; i += 2; if (depth === 0) break; continue; }
        if (bytes[i] === 40) { // skip strings inside dicts
          let d = 1; i++;
          while (i < n && d > 0) { if (bytes[i] === 92) { i += 2; continue; } if (bytes[i] === 40) d++; else if (bytes[i] === 41) d--; i++; }
          continue;
        }
        i++;
      }
      push({ t: 'd', start, end: i });
      continue;
    }
    if (c === 60) { // <hex>
      i++;
      const hex = [];
      while (i < n && bytes[i] !== 62) { const b = bytes[i]; if (!WS.has(b)) hex.push(b); i++; }
      i++;
      let s = String.fromCharCode(...hex);
      if (s.length % 2) s += '0';
      const v = new Uint8Array(s.length / 2);
      for (let k = 0; k < v.length; k++) v[k] = parseInt(s.substr(k * 2, 2), 16) || 0;
      push({ t: 's', v, hex: true, start, end: i });
      continue;
    }
    if (c === 91) { stack.push({ t: 'a', items: [], start }); i++; continue; }
    if (c === 93) { i++; const a = stack.pop(); if (a) { a.end = i; push(a); } continue; }
    if (c === 47) { // /Name
      i++;
      while (i < n && !WS.has(bytes[i]) && !DELIM.has(bytes[i])) i++;
      let name = '';
      for (let k = start + 1; k < i; k++) name += String.fromCharCode(bytes[k]);
      name = name.replace(/#([0-9a-fA-F]{2})/g, (_m, h) => String.fromCharCode(parseInt(h, 16)));
      push({ t: 'n', v: name, start, end: i });
      continue;
    }
    // number or operator
    while (i < n && !WS.has(bytes[i]) && !DELIM.has(bytes[i])) i++;
    if (i === start) { i++; continue; } // stray delimiter like } or >
    let word = '';
    for (let k = start; k < i; k++) word += String.fromCharCode(bytes[k]);
    if (/^[+-]?(\d+\.?\d*|\.\d+)$/.test(word)) push({ t: 'num', v: parseFloat(word), start, end: i });
    else if (word === 'true' || word === 'false') push({ t: 'b', v: word === 'true', start, end: i });
    else if (word === 'null') push({ t: 'null', start, end: i });
    else {
      push({ t: 'op', v: word, start, end: i });
      if (word === 'ID') { // inline image data: skip to EI
        i++;
        while (i < n) {
          if (bytes[i] === 69 && bytes[i + 1] === 73 && (i + 2 >= n || WS.has(bytes[i + 2])) && WS.has(bytes[i - 1])) { i += 2; break; }
          i++;
        }
        toks.push({ t: 'op', v: 'EI', start: i - 2, end: i });
      }
    }
  }
  return toks;
}

// ---------------- encodings ----------------
const WIN_ANSI_EXTRA = { 128: 0x20ac, 130: 0x201a, 131: 0x0192, 132: 0x201e, 133: 0x2026, 134: 0x2020, 135: 0x2021, 136: 0x02c6, 137: 0x2030,
  138: 0x0160, 139: 0x2039, 140: 0x0152, 142: 0x017d, 145: 0x2018, 146: 0x2019, 147: 0x201c, 148: 0x201d, 149: 0x2022, 150: 0x2013,
  151: 0x2014, 152: 0x02dc, 153: 0x2122, 154: 0x0161, 155: 0x203a, 156: 0x0153, 158: 0x017e, 159: 0x0178 };
function winAnsi(code) { return WIN_ANSI_EXTRA[code] || (code >= 32 ? code : 0); }
const MAC_EXTRA = { 128: 0xc4, 129: 0xc5, 130: 0xc7, 131: 0xc9, 132: 0xd1, 133: 0xd6, 134: 0xdc, 135: 0xe1, 136: 0xe0, 137: 0xe2, 138: 0xe4, 139: 0xe3,
  140: 0xe5, 141: 0xe7, 142: 0xe9, 143: 0xe8, 144: 0xea, 145: 0xeb, 146: 0xed, 147: 0xec, 148: 0xee, 149: 0xef, 150: 0xf1, 151: 0xf3, 152: 0xf2,
  153: 0xf4, 154: 0xf6, 155: 0xf5, 156: 0xfa, 157: 0xf9, 158: 0xfb, 159: 0xfc, 160: 0x2020, 165: 0x2022, 167: 0xdf, 169: 0xa9, 170: 0x2122,
  208: 0x2013, 209: 0x2014, 210: 0x201c, 211: 0x201d, 212: 0x2018, 213: 0x2019, 201: 0x2026, 202: 0xa0 };
function macRoman(code) { return code < 128 ? code : (MAC_EXTRA[code] || code); }

const GLYPHS = {
  space: 32, exclam: 33, quotedbl: 34, numbersign: 35, dollar: 36, percent: 37, ampersand: 38, quotesingle: 39, quoteright: 0x2019,
  parenleft: 40, parenright: 41, asterisk: 42, plus: 43, comma: 44, hyphen: 45, minus: 0x2212, period: 46, slash: 47,
  zero: 48, one: 49, two: 50, three: 51, four: 52, five: 53, six: 54, seven: 55, eight: 56, nine: 57,
  colon: 58, semicolon: 59, less: 60, equal: 61, greater: 62, question: 63, at: 64, bracketleft: 91, backslash: 92,
  bracketright: 93, asciicircum: 94, underscore: 95, grave: 96, quoteleft: 0x2018, braceleft: 123, bar: 124, braceright: 125,
  asciitilde: 126, bullet: 0x2022, endash: 0x2013, emdash: 0x2014, quotedblleft: 0x201c, quotedblright: 0x201d,
  quotesinglbase: 0x201a, quotedblbase: 0x201e, ellipsis: 0x2026, Euro: 0x20ac, trademark: 0x2122, copyright: 0xa9,
  registered: 0xae, degree: 0xb0, section: 0xa7, paragraph: 0xb6, germandbls: 0xdf, fi: 0xfb01, fl: 0xfb02, ff: 0xfb00,
  ffi: 0xfb03, ffl: 0xfb04, dagger: 0x2020, daggerdbl: 0x2021, periodcentered: 0xb7, guillemotleft: 0xab, guillemotright: 0xbb,
  guilsinglleft: 0x2039, guilsinglright: 0x203a, exclamdown: 0xa1, questiondown: 0xbf, cent: 0xa2, sterling: 0xa3, yen: 0xa5,
  florin: 0x192, currency: 0xa4, brokenbar: 0xa6, dieresis: 0xa8, ordfeminine: 0xaa, logicalnot: 0xac, macron: 0xaf,
  plusminus: 0xb1, acute: 0xb4, mu: 0xb5, cedilla: 0xb8, ordmasculine: 0xba, onequarter: 0xbc, onehalf: 0xbd, threequarters: 0xbe,
  multiply: 0xd7, divide: 0xf7, AE: 0xc6, ae: 0xe6, OE: 0x152, oe: 0x153, Oslash: 0xd8, oslash: 0xf8, Eth: 0xd0, eth: 0xf0,
  Thorn: 0xde, thorn: 0xfe, dotlessi: 0x131, nbspace: 0xa0, uni00A0: 0xa0, figuredash: 0x2012, perthousand: 0x2030,
};
const ACCENTS = { acute: 0x301, grave: 0x300, circumflex: 0x302, dieresis: 0x308, tilde: 0x303, ring: 0x30a, cedilla: 0x327, caron: 0x30c };
function glyphToUnicode(name) {
  if (!name) return '';
  if (GLYPHS[name] != null) return String.fromCodePoint(GLYPHS[name]);
  if (/^[A-Za-z]$/.test(name)) return name;
  let m = name.match(/^uni([0-9A-Fa-f]{4,})$/); if (m) return String.fromCodePoint(parseInt(m[1].slice(0, 4), 16));
  m = name.match(/^u([0-9A-Fa-f]{4,6})$/); if (m) return String.fromCodePoint(parseInt(m[1], 16));
  m = name.match(/^([A-Za-z])(acute|grave|circumflex|dieresis|tilde|ring|cedilla|caron)$/);
  if (m) return (m[1] + String.fromCodePoint(ACCENTS[m[2]])).normalize('NFC');
  const base = name.split('.')[0].split('_')[0];
  if (base !== name) return glyphToUnicode(base);
  return '';
}

// ---------------- small PDF object helpers ----------------
const N = (s) => PDFName.of(s);
function look(ctx, o) { return o instanceof PDFRef ? ctx.lookup(o) : o; }
function num(o, d = 0) { return o instanceof PDFNumber ? o.asNumber() : d; }
function nameOf(o) { return o instanceof PDFName ? o.decodeText() : ''; }
function arr(ctx, o) { o = look(ctx, o); return o instanceof PDFArray ? o.asArray().map((x) => look(ctx, x)) : []; }
function streamBytes(ctx, s) {
  s = look(ctx, s);
  if (!s) return new Uint8Array(0);
  if (s instanceof PDFRawStream) return decodePDFRawStream(s).decode();
  if (s.getUnencodedContents) return s.getUnencodedContents();
  if (s.getContents) return s.getContents();
  return new Uint8Array(0);
}
function latin1(bytes) { let s = ''; for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]); return s; }

function parseCMap(text) {
  // ToUnicode CMap: code (as hex string) → unicode string
  const map = new Map();
  let codeBytes = 1;
  const hexToStr = (h) => { let s = ''; for (let i = 0; i + 4 <= h.length; i += 4) s += String.fromCharCode(parseInt(h.substr(i, 4), 16)); if (h.length === 2) s = String.fromCharCode(parseInt(h, 16)); return s; };
  const csr = text.match(/begincodespacerange([\s\S]*?)endcodespacerange/);
  if (csr) { const m = csr[1].match(/<([0-9a-fA-F]+)>/); if (m) codeBytes = m[1].length / 2; }
  for (const block of text.matchAll(/beginbfchar([\s\S]*?)endbfchar/g)) {
    for (const m of block[1].matchAll(/<([0-9a-fA-F]+)>\s*<([0-9a-fA-F]*)>/g)) map.set(parseInt(m[1], 16), hexToStr(m[2]));
  }
  for (const block of text.matchAll(/beginbfrange([\s\S]*?)endbfrange/g)) {
    for (const m of block[1].matchAll(/<([0-9a-fA-F]+)>\s*<([0-9a-fA-F]+)>\s*(<[0-9a-fA-F]*>|\[[^\]]*\])/g)) {
      const lo = parseInt(m[1], 16), hi = parseInt(m[2], 16);
      if (hi - lo > 65535) continue;
      if (m[3].startsWith('[')) {
        const items = [...m[3].matchAll(/<([0-9a-fA-F]*)>/g)].map((x) => hexToStr(x[1]));
        for (let c = lo; c <= hi && c - lo < items.length; c++) map.set(c, items[c - lo]);
      } else {
        const h = m[3].slice(1, -1);
        const base = hexToStr(h);
        if (!base) continue;
        const first = base.charCodeAt(base.length - 1);
        for (let c = lo; c <= hi; c++) map.set(c, base.slice(0, -1) + String.fromCharCode(first + (c - lo)));
      }
    }
  }
  return { map, codeBytes };
}

/** Everything we need to know about one font resource of a page. */
function fontInfo(ctx, resName, fontDict) {
  const d = look(ctx, fontDict);
  const sub = nameOf(d.get(N('Subtype')));
  const baseFont = nameOf(d.get(N('BaseFont'))) || resName;
  const info = { res: resName, name: baseFont.replace(/^[A-Z]{6}\+/, ''), subtype: sub, twoByte: false, widths: new Map(), dw: 0,
    toUni: new Map(), fromUni: new Map(), embedded: false, bold: false, italic: false, ok: true };
  let desc = null;
  if (sub === 'Type0') {
    const enc = d.get(N('Encoding'));
    info.twoByte = !(enc instanceof PDFName) || /Identity|UCS2|UTF16/.test(nameOf(enc)) || true;
    const df = arr(ctx, d.get(N('DescendantFonts')))[0];
    if (df instanceof PDFDict) {
      desc = look(ctx, df.get(N('FontDescriptor')));
      info.dw = num(look(ctx, df.get(N('DW'))), 1000);
      const w = arr(ctx, df.get(N('W')));
      for (let i = 0; i < w.length;) {
        const a = num(w[i]);
        if (w[i + 1] instanceof PDFArray) { const list = w[i + 1].asArray().map((x) => num(look(ctx, x))); list.forEach((v, k) => info.widths.set(a + k, v)); i += 2; }
        else { const b = num(w[i + 1]), v = num(w[i + 2]); if (b - a < 70000) for (let c = a; c <= b; c++) info.widths.set(c, v); i += 3; }
      }
    }
  } else {
    desc = look(ctx, d.get(N('FontDescriptor')));
    const first = num(look(ctx, d.get(N('FirstChar'))), 0);
    arr(ctx, d.get(N('Widths'))).forEach((v, k) => info.widths.set(first + k, num(v)));
    info.dw = desc instanceof PDFDict ? num(look(ctx, desc.get(N('MissingWidth'))), 0) : 0;
    if (!info.widths.size) info.dw = 500; // standard 14 fonts: rough average
    // simple encoding
    let base = /Symbol|Zapf|Dingbat/i.test(baseFont) ? null : 'win';
    const enc = look(ctx, d.get(N('Encoding')));
    const diffs = new Map();
    if (enc instanceof PDFName) base = /MacRoman/.test(nameOf(enc)) ? 'mac' : 'win';
    else if (enc instanceof PDFDict) {
      const be = nameOf(enc.get(N('BaseEncoding'))); if (/MacRoman/.test(be)) base = 'mac';
      let code = 0;
      for (const x of arr(ctx, enc.get(N('Differences')))) {
        if (x instanceof PDFNumber) code = x.asNumber(); else if (x instanceof PDFName) { diffs.set(code, x.decodeText()); code++; }
      }
    }
    for (let c = 0; c < 256; c++) {
      let u = '';
      if (diffs.has(c)) u = glyphToUnicode(diffs.get(c));
      else if (base === 'win') { const cp = winAnsi(c); u = cp ? String.fromCodePoint(cp) : ''; }
      else if (base === 'mac') { const cp = macRoman(c); u = cp >= 32 ? String.fromCodePoint(cp) : ''; }
      if (u) info.toUni.set(c, u);
    }
  }
  if (desc instanceof PDFDict) {
    info.embedded = !!(desc.get(N('FontFile')) || desc.get(N('FontFile2')) || desc.get(N('FontFile3')));
    const fw = num(look(ctx, desc.get(N('FontWeight'))), 0);
    const flags = num(look(ctx, desc.get(N('Flags'))), 0);
    info.bold = fw >= 600 || !!(flags & (1 << 18));
    info.italic = !!(flags & 64) || num(look(ctx, desc.get(N('ItalicAngle'))), 0) !== 0;
  }
  if (/bold|black|heavy|semibold|demi/i.test(info.name)) info.bold = true;
  if (/italic|oblique/i.test(info.name)) info.italic = true;
  const tu = look(ctx, d.get(N('ToUnicode')));
  if (tu instanceof PDFStream || tu instanceof PDFRawStream) {
    try { const cm = parseCMap(latin1(streamBytes(ctx, tu))); for (const [k, v] of cm.map) info.toUni.set(k, v); } catch {}
  }
  if (sub === 'Type3') info.ok = false;
  // reverse map for writing new text in this font
  for (const [code, u] of info.toUni) {
    if (u.length !== 1 && !(u.length === 2 && /[\ud800-\udbff]/.test(u[0]))) continue;
    if (info.embedded && info.widths.has(code) && !(info.widths.get(code) > 0) && u !== ' ') continue; // not in the subset
    if (!info.fromUni.has(u)) info.fromUni.set(u, code);
  }
  return info;
}

function pageFonts(ctx, resources) {
  const fonts = {};
  if (!(resources instanceof PDFDict)) return fonts;
  const fd = look(ctx, resources.get(N('Font')));
  if (!(fd instanceof PDFDict)) return fonts;
  for (const [k, v] of fd.entries()) {
    try { fonts[k.decodeText()] = fontInfo(ctx, k.decodeText(), v); } catch { /* skip broken font */ }
  }
  return fonts;
}

// ---------------- matrices ----------------
const mul = (a, b) => [a[0] * b[0] + a[1] * b[2], a[0] * b[1] + a[1] * b[3], a[2] * b[0] + a[3] * b[2], a[2] * b[1] + a[3] * b[3],
  a[4] * b[0] + a[5] * b[2] + b[4], a[4] * b[1] + a[5] * b[3] + b[5]];
const apply = (m, x, y) => [m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5]];
function invert(m) {
  const det = m[0] * m[3] - m[1] * m[2];
  return [m[3] / det, -m[1] / det, -m[2] / det, m[0] / det, (m[2] * m[5] - m[3] * m[4]) / det, (m[1] * m[4] - m[0] * m[5]) / det];
}

/** Matrix from "display space" (x right, y up, origin bottom-left as seen) to PDF user space, and the display size. */
export function displaySpace(page) {
  const box = page.getCropBox ? page.getCropBox() : page.getMediaBox();
  const { x: llx, y: lly, width: w, height: h } = box;
  const rot = (((page.getRotation().angle || 0) % 360) + 360) % 360;
  let m;
  if (rot === 90) m = [0, 1, -1, 0, w + llx, lly];
  else if (rot === 180) m = [-1, 0, 0, -1, w + llx, h + lly];
  else if (rot === 270) m = [0, -1, 1, 0, llx, h + lly];
  else m = [1, 0, 0, 1, llx, lly];
  const dw = rot === 90 || rot === 270 ? h : w, dh = rot === 90 || rot === 270 ? w : h;
  return { m, dw, dh, rot };
}

// ---------------- interpreter: glyphs with positions ----------------
function pageContentBytes(ctx, page) {
  const c = look(ctx, page.node.get(N('Contents')));
  const parts = c instanceof PDFArray ? c.asArray() : c ? [c] : [];
  const chunks = parts.map((p) => streamBytes(ctx, p));
  const total = chunks.reduce((s, b) => s + b.length + 1, 0);
  const out = new Uint8Array(total);
  let o = 0;
  for (const b of chunks) { out.set(b, o); o += b.length; out[o++] = 10; }
  return out;
}

function colorFrom(nums) {
  const c = (v) => Math.max(0, Math.min(255, Math.round(v * 255)));
  if (nums.length === 1) { const g = c(nums[0]); return (g << 16) | (g << 8) | g; }
  if (nums.length === 3) return (c(nums[0]) << 16) | (c(nums[1]) << 8) | c(nums[2]);
  if (nums.length === 4) { const [C, M, Y, K] = nums; return (c((1 - C) * (1 - K)) << 16) | (c((1 - M) * (1 - K)) << 8) | c((1 - Y) * (1 - K)); }
  return 0;
}

/**
 * Walks the page's drawing commands. Returns the glyphs (display coordinates) and the show-text
 * operations with their byte ranges, so text can later be removed glyph by glyph.
 */
function interpret(ctx, page, bytes) {
  const fonts = pageFonts(ctx, page.node.Resources());
  const toks = lex(bytes);
  const ds = displaySpace(page);
  const toDisp = invert(ds.m);
  const glyphs = [];
  const ops = [];
  let gs = { ctm: [1, 0, 0, 1, 0, 0], fill: 0, font: null, size: 0, tc: 0, tw: 0, tz: 1, tl: 0, rise: 0 };
  const stack = [];
  let tm = [1, 0, 0, 1, 0, 0], tlm = [1, 0, 0, 1, 0, 0];
  let operands = [];
  let opStart = -1;
  const show = (opTok, items) => {
    const f = gs.font;
    const op = { index: ops.length, start: opStart, end: opTok.end, kind: opTok.v, items: [], font: f, size: gs.size, tc: gs.tc, tw: gs.tw, tz: gs.tz, prefix: '' };
    ops.push(op);
    if (!f) return;
    const fs = gs.size;
    for (const it of items) {
      if (typeof it === 'number') { tm = mul([1, 0, 0, 1, -it / 1000 * fs * gs.tz, 0], tm); op.items.push({ adj: it }); continue; }
      const b = it;
      const step = f.twoByte ? 2 : 1;
      for (let i = 0; i + step <= b.length; i += step) {
        const code = step === 2 ? (b[i] << 8) | b[i + 1] : b[i];
        const w0 = f.widths.has(code) ? f.widths.get(code) : f.dw;
        const isSpace = step === 1 && code === 32;
        const adv = (w0 / 1000 * fs + gs.tc + (isSpace ? gs.tw : 0)) * gs.tz;
        const trm = mul([fs * gs.tz, 0, 0, fs, 0, gs.rise], mul(tm, gs.ctm));
        const user0 = apply(trm, 0, 0);
        const userAdv = apply(mul([1, 0, 0, 1, 0, 0], mul(tm, gs.ctm)), adv, 0);
        const userOrig = apply(mul(tm, gs.ctm), 0, 0);
        const [x0, y0] = apply(toDisp, user0[0], user0[1]);
        const [xa, ya] = apply(toDisp, user0[0] + userAdv[0] - userOrig[0], user0[1] + userAdv[1] - userOrig[1]);
        const up = apply(trm, 0, 1);
        const [xu, yu] = apply(toDisp, up[0], up[1]);
        const sizeDisp = Math.hypot(xu - x0, yu - y0);
        const g = { op: op.index, code, bytes: b.slice(i, i + step), u: f.toUni.get(code) ?? '', x: x0, y: ds.dh - y0, x2: xa, y2: ds.dh - ya,
          size: sizeDisp, color: gs.fill, font: f, horizontal: Math.abs(ya - y0) < 0.2 * sizeDisp && xa >= x0 - 0.01, adv1000: fs ? adv / gs.tz / fs * 1000 : 0 };
        glyphs.push(g);
        op.items.push({ glyph: g });
        tm = mul([1, 0, 0, 1, adv, 0], tm);
      }
    }
  };
  for (const tok of toks) {
    if (tok.t !== 'op') { if (opStart < 0) opStart = tok.start; operands.push(tok); continue; }
    const o = tok.v;
    const nums = operands.filter((x) => x.t === 'num').map((x) => x.v);
    if (opStart < 0) opStart = tok.start;
    switch (o) {
      case 'q': stack.push({ ...gs }); break;
      case 'Q': if (stack.length) gs = stack.pop(); break;
      case 'cm': if (nums.length === 6) gs.ctm = mul(nums, gs.ctm); break;
      case 'BT': tm = [1, 0, 0, 1, 0, 0]; tlm = [1, 0, 0, 1, 0, 0]; break;
      case 'Tf': { const n = operands.find((x) => x.t === 'n'); gs.font = n ? fonts[n.v] || null : null; gs.size = nums[0] || 0; break; }
      case 'Tc': gs.tc = nums[0] || 0; break;
      case 'Tw': gs.tw = nums[0] || 0; break;
      case 'Tz': gs.tz = (nums[0] ?? 100) / 100; break;
      case 'TL': gs.tl = nums[0] || 0; break;
      case 'Ts': gs.rise = nums[0] || 0; break;
      case 'Td': tlm = mul([1, 0, 0, 1, nums[0] || 0, nums[1] || 0], tlm); tm = tlm.slice(); break;
      case 'TD': gs.tl = -(nums[1] || 0); tlm = mul([1, 0, 0, 1, nums[0] || 0, nums[1] || 0], tlm); tm = tlm.slice(); break;
      case 'Tm': if (nums.length === 6) { tlm = nums.slice(); tm = nums.slice(); } break;
      case 'T*': tlm = mul([1, 0, 0, 1, 0, -gs.tl], tlm); tm = tlm.slice(); break;
      case 'Tj': { const s = operands.find((x) => x.t === 's'); if (s) show(tok, [s.v]); break; }
      case "'": { tlm = mul([1, 0, 0, 1, 0, -gs.tl], tlm); tm = tlm.slice(); const s = operands.find((x) => x.t === 's'); if (s) show(tok, [s.v]); break; }
      case '"': { gs.tw = nums[0] || 0; gs.tc = nums[1] || 0; tlm = mul([1, 0, 0, 1, 0, -gs.tl], tlm); tm = tlm.slice();
        const s = operands.find((x) => x.t === 's'); if (s) show(tok, [s.v]); ops[ops.length - 1].prefix = `${nums[0] || 0} Tw ${nums[1] || 0} Tc `; break; }
      case 'TJ': { const a = operands.find((x) => x.t === 'a'); if (a) show(tok, a.items.map((x) => (x.t === 'num' ? x.v : x.t === 's' ? x.v : 0))); break; }
      case 'g': case 'rg': case 'k': gs.fill = colorFrom(nums); break;
      case 'sc': case 'scn': if (nums.length === 1 || nums.length === 3 || nums.length === 4) gs.fill = colorFrom(nums); break;
      case 'cs': gs.fill = 0; break;
      default: break;
    }
    operands = []; opStart = -1;
  }
  return { glyphs, ops, fonts, ds };
}

// ---------------- lines of text ----------------
/** Groups glyphs into lines (left to right, top to bottom), like the Android app's line finder. */
function buildLines(glyphs) {
  const hs = glyphs.filter((g) => g.horizontal && g.size > 0.5 && g.u !== undefined);
  hs.sort((a, b) => a.y - b.y || a.x - b.x);
  const rows = [];
  for (const g of hs) {
    let row = null;
    for (let k = rows.length - 1; k >= 0 && k >= rows.length - 6; k--) {
      const r = rows[k];
      if (Math.abs(r.y - g.y) <= Math.max(1, Math.min(r.size, g.size) * 0.45)) { row = r; break; }
    }
    if (!row) { row = { y: g.y, size: g.size, gl: [] }; rows.push(row); }
    row.gl.push(g);
  }
  const lines = [];
  for (const r of rows) {
    r.gl.sort((a, b) => a.x - b.x);
    let cur = [];
    const flush = () => {
      const t = cur.filter((g) => g.u !== '');
      if (t.length && t.some((g) => g.u.trim())) lines.push(makeLine(cur));
      cur = [];
    };
    for (const g of r.gl) {
      if (cur.length) {
        const last = cur[cur.length - 1];
        const gap = g.x - last.x2;
        if (gap > Math.max(last.size, g.size) * 1.5 || gap < -Math.max(last.size, 2)) flush();
      }
      cur.push(g);
    }
    flush();
  }
  return lines;
}

function mostCommon(list, key) {
  const m = new Map();
  for (const x of list) { const k = key(x); m.set(k, (m.get(k) || 0) + 1); }
  let best = null, n = -1;
  for (const [k, v] of m) if (v > n) { best = k; n = v; }
  return best;
}

function makeLine(gl) {
  let text = '';
  for (let i = 0; i < gl.length; i++) {
    const g = gl[i];
    if (i > 0) {
      const p = gl[i - 1];
      const gap = g.x - p.x2;
      if (gap > g.size * 0.18 && !text.endsWith(' ') && g.u !== ' ') text += ' ';
    }
    text += g.u;
  }
  text = text.replace(/\s+/g, ' ').trim();
  const size = mostCommon(gl, (g) => Math.round(g.size * 2) / 2);
  const baseline = mostCommon(gl, (g) => Math.round(g.y * 4) / 4);
  const font = mostCommon(gl, (g) => g.font);
  const left = Math.min(...gl.map((g) => g.x)), right = Math.max(...gl.map((g) => g.x2));
  return {
    text, left, right, baseline, fontSize: size, top: baseline - size * 0.92, bottom: baseline + size * 0.26,
    color: mostCommon(gl, (g) => g.color), bold: !!(font && font.bold), italic: !!(font && font.italic),
    fontName: font ? font.name : null, fontRes: font && font.ok ? font.res : null,
  };
}

// ---------------- document wrapper ----------------
export class PdfFile {
  static async open(bytes) {
    const doc = await PDFDocument.load(bytes, { ignoreEncryption: true, updateMetadata: false, throwOnInvalidObject: false });
    return new PdfFile(doc);
  }
  constructor(doc) { this.doc = doc; this.cache = new Map(); }
  get pageCount() { return this.doc.getPageCount(); }
  analyze(i) {
    if (this.cache.has(i)) return this.cache.get(i);
    const page = this.doc.getPage(i);
    let res;
    try {
      const bytes = pageContentBytes(this.doc.context, page);
      res = interpret(this.doc.context, page, bytes);
      res.bytes = bytes;
    } catch (e) { console.warn('analyze failed', i, e); res = { glyphs: [], ops: [], fonts: {}, ds: displaySpace(page), bytes: null }; }
    this.cache.set(i, res);
    return res;
  }
  /** Text lines of a page, with font, size, colour and position (display points). */
  lines(i) {
    const a = this.analyze(i);
    if (!a.lines) a.lines = buildLines(a.glyphs);
    return a.lines;
  }
  pageSize(i) { const d = displaySpace(this.doc.getPage(i)); return { width: d.dw, height: d.dh }; }
  /** Can this text be written with the PDF's own font (all letters present)? */
  canUseFont(i, res, text) {
    const f = this.analyze(i).fonts[res];
    if (!f || !f.ok) return false;
    for (const ch of text.replace(/\n/g, '')) {
      if (f.fromUni.has(ch) || ch === ' ') continue;
      if (!f.embedded && f.subtype !== 'Type0' && ch.codePointAt(0) < 256) continue;
      return false;
    }
    return true;
  }
  title() { try { return this.doc.getTitle() || null; } catch { return null; } }
}

// ---------------- removing original text ----------------
const hex = (b) => '<' + Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('') + '>';

/**
 * Removes the original glyphs whose centres lie inside the rectangles (display points) by rewriting
 * just those show-text commands; the remaining letters keep their exact positions.
 * Returns the new content bytes, or null when nothing changed.
 */
function removeGlyphs(analysis, rects) {
  if (!analysis.bytes || !rects.length) return null;
  const inside = (g) => {
    const cx = (g.x + g.x2) / 2, cy = g.y - g.size * 0.3;
    return rects.some((r) => cx >= r.left - 0.5 && cx <= r.right + 0.5 && cy >= r.top - 0.5 && cy <= r.bottom + 0.5 &&
      (r.baseline == null || Math.abs(g.y - r.baseline) <= Math.max(1.5, r.size * 0.35)));
  };
  const edits = [];
  const hitRects = new Set();
  const which = (g) => rects.findIndex((r) => { const cx = (g.x + g.x2) / 2, cy = g.y - g.size * 0.3;
    return cx >= r.left - 0.5 && cx <= r.right + 0.5 && cy >= r.top - 0.5 && cy <= r.bottom + 0.5; });
  for (const op of analysis.ops) {
    const gl = op.items.filter((x) => x.glyph);
    if (!gl.length) continue;
    const hit = gl.filter((x) => inside(x.glyph));
    if (!hit.length) continue;
    for (const h of hit) hitRects.add(which(h.glyph));
    let text;
    if (hit.length === gl.length && op.kind === 'Tj') text = '() Tj';
    else {
      // rebuild as TJ: kept glyphs stay, removed ones become an equal shift
      const parts = [];
      let run = [];
      const flushRun = () => { if (run.length) { const b = new Uint8Array(run.reduce((s, x) => s + x.length, 0)); let o = 0; for (const x of run) { b.set(x, o); o += x.length; } parts.push(hex(b)); run = []; } };
      let shift = 0;
      const flushShift = () => { if (Math.abs(shift) > 1e-6) { parts.push((+shift.toFixed(3)).toString()); shift = 0; } };
      for (const it of op.items) {
        if (it.adj != null) { flushRun(); shift += it.adj; continue; }
        if (inside(it.glyph)) { flushRun(); shift -= it.glyph.adv1000; }
        else { flushShift(); run.push(it.glyph.bytes); }
      }
      flushRun(); flushShift();
      text = `[${parts.join(' ')}] TJ`;
    }
    const pre = op.kind === "'" ? 'T* ' : op.kind === '"' ? op.prefix + 'T* ' : '';
    edits.push({ start: op.start, end: op.end, text: pre + text });
  }
  if (!edits.length) return { bytes: null, hitRects };
  edits.sort((a, b) => a.start - b.start);
  const enc = new TextEncoder();
  const chunks = [];
  let pos = 0;
  for (const e of edits) {
    chunks.push(analysis.bytes.subarray(pos, e.start));
    chunks.push(enc.encode(' ' + e.text + ' '));
    pos = e.end;
  }
  chunks.push(analysis.bytes.subarray(pos));
  const total = chunks.reduce((s, c) => s + c.length, 0);
  const out = new Uint8Array(total);
  let o = 0;
  for (const c of chunks) { out.set(c, o); o += c.length; }
  return { bytes: out, hitRects };
}

// ---------------- writing editor items ----------------
const f2 = (v) => (Math.round(v * 1000) / 1000).toString();
const rgbOps = (c, stroke) => {
  const r = ((c >> 16) & 255) / 255, g = ((c >> 8) & 255) / 255, b = (c & 255) / 255;
  return `${f2(r)} ${f2(g)} ${f2(b)} ${stroke ? 'RG' : 'rg'}`;
};

/** Text in the PDF's own font, as a TJ array. A missing space glyph (common in subset fonts) becomes a shift. */
function encodeWithPdfFont(info, text) {
  const parts = [];
  let cur = [];
  const flush = () => { if (cur.length) { parts.push(hex(Uint8Array.from(cur))); cur = []; } };
  const spaceW = info.fromUni.has(' ') ? null : Math.round(avgSpace(info));
  for (const ch of text) {
    let code = info.fromUni.get(ch);
    if (code == null && ch === ' ' && spaceW) { flush(); parts.push(String(-spaceW)); continue; }
    if (code == null && !info.embedded && info.subtype !== 'Type0') {
      const cp = ch.codePointAt(0);
      const back = Object.entries(WIN_ANSI_EXTRA).find(([, v]) => v === cp);
      code = back ? +back[0] : cp < 256 ? cp : null;
    }
    if (code == null) continue;
    if (info.twoByte) cur.push((code >> 8) & 255, code & 255); else cur.push(code & 255);
  }
  flush();
  return '[' + parts.join(' ') + ']';
}
function avgSpace(info) {
  const ws = [...info.widths.values()].filter((v) => v > 0);
  const avg = ws.length ? ws.reduce((a, b) => a + b, 0) / ws.length : 500;
  return Math.max(200, Math.min(350, avg * 0.5));
}

/**
 * Writes all editor items into the PDF and returns the new bytes.
 * fonts: { get(fontKey) → Uint8Array of a TTF }, metrics: { ascent(fontKey) }.
 */
export async function saveItems(pdfBytes, items, { fontBytes, ascentOf, lineHeight = 1.2, imageBytes }) {
  const pf = await PdfFile.open(pdfBytes);
  const doc = pf.doc;
  doc.registerFontkit(window.fontkit);
  const ctx = doc.context;
  const embedded = new Map();
  const byPage = new Map();
  for (const it of items) { if (!byPage.has(it.page)) byPage.set(it.page, []); byPage.get(it.page).push(it); }
  for (const [pi, list] of byPage) {
    if (pi < 0 || pi >= doc.getPageCount()) continue;
    const page = doc.getPage(pi);
    const a = pf.analyze(pi);
    // 1. take the replaced original text out of the page
    const covered = list.filter((t) => t.type === 'text' && t.cover);
    const rects = covered.map((t) => t.cover);
    let hits = new Set();
    if (rects.length) {
      const r = removeGlyphs(a, rects);
      if (r && r.bytes) {
        hits = r.hitRects;
        const enc = new TextEncoder();
        const ref = ctx.register(ctx.flateStream(r.bytes));
        page.node.set(N('Contents'), ctx.obj([ctx.register(ctx.flateStream(enc.encode('q\n'))), ref, ctx.register(ctx.flateStream(enc.encode('\nQ\n')))]));
      }
    }
    page.node.normalize();
    const { m, dh } = displaySpace(page);
    let ops = `q ${m.map(f2).join(' ')} cm\n`;
    // 2. where the old text could not be taken out (e.g. scanned text), paint over it in the background colour
    covered.forEach((t, k) => {
      if (hits.has(k)) return;
      const r = t.cover;
      ops += `q ${rgbOps(r.bg ?? 0xffffff)} ${f2(r.left)} ${f2(dh - r.bottom)} ${f2(r.right - r.left)} ${f2(r.bottom - r.top)} re f Q\n`;
    });
    // 3. items, in their stacking order
    for (const it of list) {
      ops += 'q\n';
      if (it.type === 'text') {
        const lines = it.text.split('\n');
        const own = it.pdfFontRes && pf.canUseFont(pi, it.pdfFontRes, it.text) ? a.fonts[it.pdfFontRes] : null;
        let fontKey, enc;
        if (own) { fontKey = '/' + it.pdfFontRes; enc = (s) => encodeWithPdfFont(own, s); }
        else {
          const key = it.font + (it.bold ? '-B' : '');
          if (!embedded.has(key)) embedded.set(key, await doc.embedFont(await fontBytes(it.font, it.bold), { subset: true }));
          const font = embedded.get(key);
          fontKey = '/' + page.node.newFontDictionary('PF', font.ref).decodeText();
          const fk = font.embedder && font.embedder.font;
          enc = (s) => { const clean = Array.from(s).filter((ch) => !fk || ch === ' ' || fk.hasGlyphForCodePoint(ch.codePointAt(0))).join(''); return '[' + font.encodeText(clean).toString() + ']'; };
        }
        const asc = own ? 0.92 : ascentOf(it.font, it.bold);
        const fake = !own && it.bold && !hasRealBold(it.font);
        ops += `${rgbOps(it.color)} ${fake ? rgbOps(it.color, true) + ` ${f2(it.size * 0.035)} w 2 Tr` : ''} BT ${fontKey} ${f2(it.size)} Tf\n`;
        lines.forEach((ln, k) => {
          const base = it.y + asc * it.size + k * lineHeight * it.size;
          if (ln) ops += `1 0 0 1 ${f2(it.x)} ${f2(dh - base)} Tm ${enc(ln)} TJ\n`;
        });
        ops += 'ET\n';
      } else if (it.type === 'box') {
        if (it.alpha < 1) ops += gsAlpha(doc, page, it.alpha) + '\n';
        ops += `${rgbOps(it.color)} ${f2(it.x)} ${f2(dh - it.y - it.h)} ${f2(it.w)} ${f2(it.h)} re f\n`;
      } else if (it.type === 'ink') {
        if (!it.points.length) { ops += 'Q\n'; continue; }
        if ((it.alpha ?? 1) < 1) ops += gsAlpha(doc, page, it.alpha) + '\n';
        ops += `${rgbOps(it.color, true)} ${f2(it.width)} w 1 J 1 j `;
        const p0 = it.points[0];
        ops += `${f2(p0[0])} ${f2(dh - p0[1])} m `;
        if (it.points.length === 1) ops += `${f2(p0[0] + 0.1)} ${f2(dh - p0[1])} l `;
        for (const p of it.points.slice(1)) ops += `${f2(p[0])} ${f2(dh - p[1])} l `;
        ops += 'S\n';
      } else if (it.type === 'shape') {
        ops += shapeOps(it, dh, doc, page);
      } else if (it.type === 'image') {
        const bytes = await imageBytes(it);
        const isJpg = bytes[0] === 0xff && bytes[1] === 0xd8;
        const img = isJpg ? await doc.embedJpg(bytes) : await doc.embedPng(bytes);
        const key = page.node.newXObject('Im', img.ref).decodeText();
        if ((it.alpha ?? 1) < 1) ops += gsAlpha(doc, page, it.alpha) + '\n';
        ops += `${f2(it.w)} 0 0 ${f2(it.h)} ${f2(it.x)} ${f2(dh - it.y - it.h)} cm /${key} Do\n`;
      }
      ops += 'Q\n';
    }
    ops += 'Q\n';
    const ref = ctx.register(ctx.flateStream(new TextEncoder().encode(ops)));
    const contents = look(ctx, page.node.get(N('Contents')));
    if (contents instanceof PDFArray) contents.push(ref);
    else page.node.set(N('Contents'), ctx.obj(contents ? [page.node.get(N('Contents')), ref] : [ref]));
  }
  return doc.save({ useObjectStreams: false });
}

function hasRealBold(font) { return ['SANS', 'SERIF', 'MONO'].includes(font); }

function gsAlpha(doc, page, alpha) {
  const ctx = doc.context;
  const gs = ctx.obj({ Type: 'ExtGState', ca: alpha, CA: alpha });
  const key = page.node.newExtGState('GSa', ctx.register(gs)).decodeText();
  return `/${key} gs`;
}

function shapeOps(it, dh, doc, page) {
  let s = '';
  const x = it.x, y = dh - it.y - it.h, w = it.w, h = it.h;
  if ((it.alpha ?? 1) < 1) s += gsAlpha(doc, page, it.alpha) + '\n';
  s += `${rgbOps(it.color, true)} ${f2(it.width)} w 1 J 1 j `;
  if (it.fill != null) s += rgbOps(it.fill) + ' ';
  const paint = it.fill != null ? 'B' : 'S';
  if (it.kind === 'rect') s += `${f2(x)} ${f2(y)} ${f2(w)} ${f2(h)} re ${paint}\n`;
  else if (it.kind === 'ellipse') {
    const k = 0.5523, cx = x + w / 2, cy = y + h / 2, rx = w / 2, ry = h / 2;
    s += `${f2(cx + rx)} ${f2(cy)} m ${f2(cx + rx)} ${f2(cy + ry * k)} ${f2(cx + rx * k)} ${f2(cy + ry)} ${f2(cx)} ${f2(cy + ry)} c ` +
      `${f2(cx - rx * k)} ${f2(cy + ry)} ${f2(cx - rx)} ${f2(cy + ry * k)} ${f2(cx - rx)} ${f2(cy)} c ` +
      `${f2(cx - rx)} ${f2(cy - ry * k)} ${f2(cx - rx * k)} ${f2(cy - ry)} ${f2(cx)} ${f2(cy - ry)} c ` +
      `${f2(cx + rx * k)} ${f2(cy - ry)} ${f2(cx + rx)} ${f2(cy - ry * k)} ${f2(cx + rx)} ${f2(cy)} c h ${paint}\n`;
  } else { // line / arrow: from (x1,y1) to (x2,y2) in display coords
    const x1 = it.x1, y1 = dh - it.y1, x2 = it.x2, y2 = dh - it.y2;
    s += `${f2(x1)} ${f2(y1)} m ${f2(x2)} ${f2(y2)} l S\n`;
    if (it.kind === 'arrow') {
      const ang = Math.atan2(y2 - y1, x2 - x1), L = Math.max(6, it.width * 4);
      const a1 = ang + Math.PI * 0.85, a2 = ang - Math.PI * 0.85;
      s += `${rgbOps(it.color)} ${f2(x2)} ${f2(y2)} m ${f2(x2 + L * Math.cos(a1))} ${f2(y2 + L * Math.sin(a1))} l ${f2(x2 + L * Math.cos(a2))} ${f2(y2 + L * Math.sin(a2))} l h f\n`;
    }
  }
  return s;
}

// ---------------- page operations ----------------
export async function modifyPages(pdfBytes, fn) {
  const doc = await PDFDocument.load(pdfBytes, { ignoreEncryption: true, updateMetadata: false });
  await fn(doc, { degrees, PDFDocument });
  return doc.save({ useObjectStreams: false });
}

export async function blankPdf(width = 595.28, height = 841.89, count = 1) {
  const doc = await PDFDocument.create();
  for (let i = 0; i < count; i++) doc.addPage([width, height]);
  return doc.save();
}

/** A PDF with one picture per page (A4, landscape for wide pictures). */
export async function imagesToPdf(list) {
  const doc = await PDFDocument.create();
  for (const bytes of list) {
    const isJpg = bytes[0] === 0xff && bytes[1] === 0xd8;
    const img = isJpg ? await doc.embedJpg(bytes) : await doc.embedPng(bytes);
    const land = img.width > img.height;
    const W = land ? 841.89 : 595.28, H = land ? 595.28 : 841.89, mg = 18;
    const s = Math.min((W - 2 * mg) / img.width, (H - 2 * mg) / img.height);
    const page = doc.addPage([W, H]);
    page.drawImage(img, { x: (W - img.width * s) / 2, y: (H - img.height * s) / 2, width: img.width * s, height: img.height * s });
  }
  return doc.save();
}

export async function mergePdfs(list) {
  const doc = await PDFDocument.create();
  for (const bytes of list) {
    const src = await PDFDocument.load(bytes, { ignoreEncryption: true });
    const pages = await doc.copyPages(src, src.getPageIndices());
    pages.forEach((p) => doc.addPage(p));
  }
  return doc.save();
}

export { buildLines, removeGlyphs, interpret, pageContentBytes };
