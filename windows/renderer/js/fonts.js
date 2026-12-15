// Fonts for text you add or change. The same files are drawn on screen and embedded in the saved PDF.
export const FONTS = {
  SANS: { label: 'Sans (Lato)', css: '"PF Sans"', file: 'Lato-Regular.ttf', bold: 'Lato-Bold.ttf' },
  CLASSIC: { label: 'Arial-like', css: '"PF Classic"', file: 'LiberationSans-Regular.ttf', bold: 'LiberationSans-Bold.ttf' },
  SERIF: { label: 'Serif', css: '"PF Serif"', file: 'PT_Serif-Web-Regular.ttf', bold: 'PT_Serif-Web-Bold.ttf' },
  MONO: { label: 'Typewriter', css: '"PF Mono"', file: 'CourierPrime-Regular.ttf', bold: 'CourierPrime-Bold.ttf' },
  HAND: { label: 'Handwriting', css: '"PF Hand"', file: 'PatrickHand-Regular.ttf', bold: null },
  SCRIPT: { label: 'Script', css: '"PF Script"', file: 'Pacifico-Regular.ttf', bold: null },
};
export const LINE = 1.2;
const bytesCache = new Map();
const ascCache = new Map();

export function fontFile(font, bold) { const f = FONTS[font] || FONTS.SANS; return bold && f.bold ? f.bold : f.file; }
export function realBold(font) { return !!(FONTS[font] || FONTS.SANS).bold; }

export async function fontBytes(font, bold) {
  const file = fontFile(font, bold);
  if (!bytesCache.has(file)) bytesCache.set(file, new Uint8Array(await (await fetch('fonts/' + file)).arrayBuffer()));
  return bytesCache.get(file);
}
/** Top of the line to baseline, as a fraction of the font size (from the font file itself). */
export async function loadMetrics() {
  for (const k of Object.keys(FONTS)) for (const b of [false, true]) {
    try {
      const f = window.fontkit.create(await fontBytes(k, b));
      ascCache.set(fontFile(k, b), Math.min(1.3, Math.max(0.6, f.ascent / f.unitsPerEm)));
    } catch { ascCache.set(fontFile(k, b), 0.95); }
  }
  await document.fonts.ready;
  await Promise.all(Object.values(FONTS).flatMap((f) => [document.fonts.load(`16px ${f.css}`), document.fonts.load(`bold 16px ${f.css}`)])).catch(() => {});
}
export function ascent(font, bold) { return ascCache.get(fontFile(font, bold)) ?? 0.95; }

const mctx = document.createElement('canvas').getContext('2d');
export function cssFont(font, bold, size, original) {
  const fam = original ? `${original}, ${(FONTS[font] || FONTS.SANS).css}` : (FONTS[font] || FONTS.SANS).css;
  return `${bold ? 'bold ' : ''}${size}px ${fam}`;
}
/** Width and height of (multi-line) text in points. */
export function measure(text, size, font, bold, original) {
  mctx.font = cssFont(font, bold, 100, original);
  const lines = String(text).split('\n');
  const w = Math.max(size * 0.5, ...lines.map((l) => mctx.measureText(l).width * size / 100));
  return { w, h: lines.length * size * LINE };
}

/** The bundled font that looks most like a PDF font name, and a CSS family for showing it on screen (Windows has many of these). */
export function closestFont(name) {
  const n = String(name || '').toLowerCase();
  if (['courier', 'mono', 'consol', 'typewriter'].some((x) => n.includes(x))) return 'MONO';
  if (['times', 'serif', 'georgia', 'garamond', 'cambria', 'minion', 'roman', 'book', 'palatino', 'baskerville', 'constantia'].some((x) => n.includes(x)) && !n.includes('sans')) return 'SERIF';
  if (['lato', 'calibri', 'segoe', 'roboto', 'open', 'source', 'noto', 'verdana', 'tahoma', 'candara', 'corbel'].some((x) => n.includes(x))) return 'SANS';
  return 'CLASSIC';
}
export function screenFamily(name) {
  if (!name) return null;
  const base = String(name).replace(/^[A-Z]{6}\+/, '').split(/[-,]/)[0].replace(/(MT|PS|Std|Pro)$/, '').replace(/([a-z])([A-Z])/g, '$1 $2').trim();
  return base ? `"${base}"` : null;
}
