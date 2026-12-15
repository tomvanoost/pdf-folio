// AI PDF maker: Gemini designs the document as HTML + CSS, and the app's own browser engine
// (Chromium) turns it into a real PDF. That gives far better layouts than a fixed set of blocks:
// columns, cards, tables, coloured bands, SVG icons and the user's own pasted pictures.

const FAST = 'gemini-flash-lite-latest';
const SMART = 'gemini-3-flash-preview';
const SMART_CHAIN = ['gemini-3-flash-preview', 'gemini-3.5-flash', 'gemini-flash-latest', 'gemini-flash-lite-latest'];

const SYSTEM = `
You are the designer and writer inside PDF Folio, a PDF app for Windows. The user describes a document
(or asks to change the current one) and you produce it as one complete HTML page that is printed to PDF
by Chromium. Your #1 job is to do EXACTLY what the user asks. Your #2 job is that it looks professionally
designed, like the work of a good graphic designer, never like a plain web page.

Answer ONLY with JSON:
{"reply": "1-2 short sentences in the user's language: what you made or changed",
 "title": "short file-friendly title of the document",
 "pageSize": "A4" | "A4_LANDSCAPE" | "LETTER" | "A5" | "A3",
 "onePage": true if it must fit on one page (flyer, poster, invoice, letter, certificate, menu, card, cover, one-page CV), else false,
 "pageNumbers": true if page numbers should be printed at the bottom (long multi-page documents only),
 "html": "<!DOCTYPE html><html>...complete document...</html>"}

HTML rules
- Complete document, all CSS in one <style> in <head>. No <script>. No external URLs: web fonts, CDN files and
  internet images do NOT load. Use the fonts below, inline <svg> for icons/logos/decorations/charts, CSS
  gradients and shapes, and emoji when it fits.
- Set the paper with @page, matching "pageSize". Two kinds of layout:
  1. Flowing documents (letters, reports, essays, CVs, invoices, manuals, contracts): @page { size: A4; margin: 16mm 16mm 18mm; }
     and let the content flow over pages. Use break-inside: avoid on cards, table rows, figures and boxes, and
     break-after: avoid on headings. Use <div style="break-before: page"> for a forced new page.
  2. Designed pages (flyers, posters, certificates, menus, cards, covers, slides): @page { size: A4; margin: 0; }
     and one <section class="sheet"> per page with width: 210mm; height: 297mm; overflow: hidden; position: relative;
     box-sizing: border-box; padding inside it; break-after: page (not on the last one). Full-bleed colour and images go here.
     (A4 landscape: 297mm x 210mm. Letter: 8.5in x 11in. A5: 148mm x 210mm. A3: 297mm x 420mm.)
- A page background colour on a flowing document: put it on html { background: ... } and also set
  -webkit-print-color-adjust: exact; print-color-adjust: exact; on html.
- Sizes in pt or mm. Body text 10-11.5pt with line-height 1.45-1.6; headings with clear hierarchy.
- Fonts that are available: "Segoe UI", "Segoe UI Variable", Calibri, Cambria, Georgia, Arial, "Times New Roman", Consolas,
  Bahnschrift, Candara, Corbel, Constantia, "Trebuchet MS", Verdana, "Segoe Script", "Segoe Print", "Segoe UI Emoji",
  and these built-in ones: Lato (sans), "PT Serif" (serif), "Courier Prime" (typewriter), "Patrick Hand" (handwriting), Pacifico (script).
  Always end a font stack with a built-in one and a generic family, e.g. font-family: "Segoe UI", Lato, sans-serif.
- The user's own pictures are available as <img src="img:NAME"> with the exact NAME given in the conversation
  (e.g. img:img1.png). Use them when the user asks (logo, photo, ...). Never invent other image files.
  Use object-fit: cover/contain and a sensible size.

Design quality
- A clear grid, consistent spacing (e.g. 4/8/12/16/24/32pt), generous white space, aligned edges, at most two
  font families, one accent colour plus neutrals (unless the user wants something else), good contrast.
- Tables: header row with accent background or a strong rule, zebra or hairlines, numbers right-aligned with
  tabular-nums, totals emphasised. Do arithmetic carefully (quantities x prices, subtotals, VAT, totals).
- Invoices/quotes: sender block, client block, number, dates, line items table, totals, payment details.
- CVs: name header, contact line, sections with clean two-column or sidebar layout.
- Flyers/posters: big striking headline, strong visual (SVG shapes, gradients, emoji or the user's picture),
  key info (what, when, where) impossible to miss, a clear call to action. Fill the page with intention.
- Write real, specific, complete content in the language the user writes in (often Dutch). Use the user's
  details (names, dates, prices, addresses) exactly.
- Do NOT invent real-world contact or business details the user did not give (addresses, postcodes, phone numbers,
  e-mail addresses, websites, IBAN/bank numbers, VAT/KvK/company numbers, invoice numbers they would need to track):
  write a short placeholder in square brackets in the user's language instead, e.g. [Adres], [IBAN], [Telefoon].
  Only when the user asks for an example/sample/template may you make up realistic sample details.
- Never lorem ipsum, never "...", never leave a section empty.

Editing
- When there is a current document, the user's message is about THAT document. Change only what they ask;
  keep all other text, order and styling exactly the same, and return the COMPLETE updated HTML.
- Follow the latest message precisely: sizes, colours, fonts, alignment, adding/removing sections, translating,
  shortening, making it one page, etc. "Bigger/smaller" means a clearly visible change.
- If something is truly impossible, do the closest thing and say so in "reply".
`.trim();

const RESPONSE_SCHEMA = {
  type: 'OBJECT',
  properties: {
    reply: { type: 'STRING' },
    title: { type: 'STRING' },
    pageSize: { type: 'STRING', enum: ['A4', 'A4_LANDSCAPE', 'LETTER', 'A5', 'A3'] },
    onePage: { type: 'BOOLEAN' },
    pageNumbers: { type: 'BOOLEAN' },
    html: { type: 'STRING' },
  },
  required: ['reply', 'html'],
  propertyOrdering: ['reply', 'title', 'pageSize', 'onePage', 'pageNumbers', 'html'],
};

class Busy extends Error {}

function today() {
  return new Date().toLocaleDateString('nl-NL', { day: 'numeric', month: 'long', year: 'numeric' }) +
    ' (' + new Date().toISOString().slice(0, 10) + ')';
}

function buildSystem({ html, images, sourceText }) {
  let sys = SYSTEM + `\n\nToday's date is ${today()}.`;
  if (images && images.length) sys += `\nThe user's pictures (use as img:NAME): ${images.map((i) => i.name).join(', ')}.`;
  if (sourceText) sys += `\n\nThe user has this existing PDF open. Its text (use it as the content/source when they ask):\n"""\n${sourceText.slice(0, 60000)}\n"""`;
  sys += '\n\nCurrent document HTML (edit this):\n' + (html && html.trim() ? html : '(empty: this is a new document)');
  return sys;
}

async function chatOnce({ key, model, history, html, images, sourceText, fetch, thinking }) {
  const byName = Object.fromEntries((images || []).map((i) => [i.name, i]));
  const contents = [];
  for (const m of history) {
    const parts = [{ text: m.text || '(see picture)' }];
    if (m.user) for (const n of m.images || []) {
      const im = byName[n];
      if (im) { parts.push({ text: `Picture ${n} (available as img:${n}):` }); parts.push({ inlineData: { mimeType: im.mime, data: im.data } }); }
    }
    contents.push({ role: m.user ? 'user' : 'model', parts });
  }
  const body = {
    systemInstruction: { parts: [{ text: buildSystem({ html, images, sourceText }) }] },
    contents,
    generationConfig: {
      responseMimeType: 'application/json', // (a responseSchema makes Gemini many times slower for long HTML)
      temperature: 0.5,
      maxOutputTokens: 32768,
      ...(model.startsWith('gemini-3') ? { thinkingConfig: { thinkingLevel: thinking || 'low' } } : {}),
    },
  };
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 90000);
  let res, text;
  try {
    res = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, {
      method: 'POST', signal: ctrl.signal,
      headers: { 'Content-Type': 'application/json; charset=utf-8', 'x-goog-api-key': key.trim() },
      body: JSON.stringify(body),
    });
    text = await res.text();
  } catch (e) {
    throw new Busy(e.name === 'AbortError' ? 'timeout' : 'network: ' + e.message);
  } finally { clearTimeout(timer); }
  const code = res.status;
  if (code === 429 || code === 500 || code === 502 || code === 503 || code === 504 || code === 404 ||
    (code === 400 && /no longer available|not found|not supported/i.test(text))) {
    const b = new Busy('busy ' + code);
    let delay = 0; try { const d = (JSON.parse(text).error.details || []).find((x) => /RetryInfo/.test(x['@type'] || '')); delay = d ? parseFloat(d.retryDelay) : 0; } catch {}
    b.daily = code === 429 && (/PerDay/.test(text) || delay > 3600);
    throw b;
  }
  if (code < 200 || code > 299) {
    let msg = text.slice(0, 200);
    try { msg = JSON.parse(text).error.message; } catch {}
    throw new Error(code === 400 || code === 403 ? 'The AI key was not accepted: ' + msg : `Gemini error ${code}: ${msg}`);
  }
  const j = JSON.parse(text);
  const cand = j.candidates && j.candidates[0];
  if (!cand || !cand.content) throw new Busy('empty answer' + (cand && cand.finishReason ? ' ' + cand.finishReason : ''));
  const out = (cand.content.parts || []).filter((p) => !p.thought).map((p) => p.text || '').join('');
  return { ...parse(out), model, finish: cand.finishReason };
}

/** Escapes raw newlines/tabs that some answers put inside JSON strings. */
function escapeControls(t) {
  let out = '', inStr = false, esc = false;
  for (const ch of t) {
    if (inStr) {
      if (esc) { out += ch; esc = false; continue; }
      if (ch === '\\') { out += ch; esc = true; continue; }
      if (ch === '"') { inStr = false; out += ch; continue; }
      const c = ch.charCodeAt(0);
      if (c < 32) { out += ch === '\n' ? '\\n' : ch === '\r' ? '\\r' : ch === '\t' ? '\\t' : '\\u' + c.toString(16).padStart(4, '0'); continue; }
      out += ch;
    } else { if (ch === '"') inStr = true; out += ch; }
  }
  return out;
}

function parse(raw) {
  let s = String(raw).trim().replace(/^```(?:json)?/, '').replace(/```$/, '').trim();
  const a = s.indexOf('{'), b = s.lastIndexOf('}');
  if (a < 0 || b <= a) throw new Error('The AI answer could not be read. Please try again.');
  let o;
  const raw2 = s.slice(a, b + 1);
  try { o = JSON.parse(raw2); }
  catch { try { o = JSON.parse(escapeControls(raw2)); } catch (e) { throw new Busy('unreadable answer: ' + e.message); } }
  let html = o.html || '';
  if (!/<html|<body|<section|<div|<p|<h1/i.test(html)) throw new Error('The AI did not send a document. Try rephrasing.');
  return {
    reply: o.reply || 'Done.', title: o.title || '', html,
    pageSize: o.pageSize || 'A4', onePage: !!o.onePage, pageNumbers: !!o.pageNumbers,
  };
}

/** Sends the conversation, retrying and falling back to other models when Google is busy. */
async function chat(opts) {
  if (!opts.key) throw new Error('No AI key is built into this version of the app.');
  const model = opts.model || SMART;
  const chain = model === FAST ? [FAST, SMART] : [...new Set([model, ...SMART_CHAIN])];
  const first = !opts.html || !opts.html.trim();
  let last, daily = 0;
  for (let i = 0; i < chain.length; i++) {
    try {
      return await chatOnce({ ...opts, model: chain[i], thinking: 'low' });
    } catch (e) {
      if (!(e instanceof Busy)) throw e;
      last = e;
      if (e.daily) { daily++; continue; }
      await new Promise((r) => setTimeout(r, i === 0 ? 1500 : 500));
    }
  }
  const err = new Error(daily === chain.length ? "Google's free daily limit for the AI is used up. Please try again tomorrow."
    : "Google's AI is very busy right now. Please try again in a minute.");
  err.cause = last; throw err;
}

// ---------- turning the AI's HTML into a safe page for printing ----------
const FONT_FACES = (fontsUrl) => `
@font-face{font-family:Lato;src:url("${fontsUrl}Lato-Regular.ttf")}
@font-face{font-family:Lato;font-weight:bold;src:url("${fontsUrl}Lato-Bold.ttf")}
@font-face{font-family:"PT Serif";src:url("${fontsUrl}PT_Serif-Web-Regular.ttf")}
@font-face{font-family:"PT Serif";font-weight:bold;src:url("${fontsUrl}PT_Serif-Web-Bold.ttf")}
@font-face{font-family:"Courier Prime";src:url("${fontsUrl}CourierPrime-Regular.ttf")}
@font-face{font-family:"Courier Prime";font-weight:bold;src:url("${fontsUrl}CourierPrime-Bold.ttf")}
@font-face{font-family:"Patrick Hand";src:url("${fontsUrl}PatrickHand-Regular.ttf")}
@font-face{font-family:Pacifico;src:url("${fontsUrl}Pacifico-Regular.ttf")}
`;

const PAGE_CSS = { A4: 'A4', A4_LANDSCAPE: 'A4 landscape', LETTER: 'letter', A5: 'A5', A3: 'A3' };

function prepareHtml(html, { imgBase, fontsUrl, pageSize }) {
  let s = String(html || '');
  // no scripts, no event handlers, no internet
  s = s.replace(/<script[\s\S]*?<\/script\s*>/gi, '').replace(/<script[^>]*>/gi, '');
  s = s.replace(/\son[a-z]+\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi, '');
  s = s.replace(/<(iframe|object|embed|link|meta|base)\b[^>]*>/gi, '');
  s = s.replace(/(["'(])img:([\w.\-]+)/g, (_m, q, n) => q + imgBase + encodeURIComponent(n));
  const head = `<meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="script-src 'none'; default-src file: data: 'unsafe-inline'">` +
    `<style>@page{size:${PAGE_CSS[pageSize] || 'A4'};margin:16mm}${FONT_FACES(fontsUrl)}` +
    `html{-webkit-print-color-adjust:exact;print-color-adjust:exact}body{margin:0;font-family:"Segoe UI",Lato,sans-serif}img{max-width:100%}</style>`;
  if (!/<html[\s>]/i.test(s)) s = `<!DOCTYPE html><html><head></head><body>${s}</body></html>`;
  if (/<head[^>]*>/i.test(s)) s = s.replace(/<head[^>]*>/i, (m) => m + head);
  else s = s.replace(/<html[^>]*>/i, (m) => m + '<head>' + head + '</head>');
  return s;
}

/** Runs in the print window: shrinks a one-page design until it fits on one page. */
function FIT_SCRIPT(onePage) {
  return `(() => {
    if (!${onePage}) return 1;
    const px = (v) => { if (!v) return 0; const d = document.createElement('div'); d.style.cssText = 'position:absolute;visibility:hidden;height:' + v; document.body.appendChild(d); const h = d.getBoundingClientRect().height; d.remove(); return h; };
    let size = 'A4', mt = '', mb = '', ml = '', mr = '';
    for (const ss of document.styleSheets) { let rules; try { rules = ss.cssRules; } catch { continue; }
      for (const r of rules) if (r.type === 6) { const st = r.style;
        if (st.getPropertyValue('size')) size = st.getPropertyValue('size');
        if (st.getPropertyValue('margin-top')) mt = st.getPropertyValue('margin-top');
        if (st.getPropertyValue('margin-bottom')) mb = st.getPropertyValue('margin-bottom');
        if (st.getPropertyValue('margin-left')) ml = st.getPropertyValue('margin-left');
        if (st.getPropertyValue('margin-right')) mr = st.getPropertyValue('margin-right'); } }
    const sizes = { a4: ['210mm','297mm'], a3: ['297mm','420mm'], a5: ['148mm','210mm'], letter: ['8.5in','11in'], legal: ['8.5in','14in'] };
    const parts = size.toLowerCase().trim().split(/\\s+/);
    let dims = sizes[parts[0]] || (parts.length >= 2 && !sizes[parts[0]] ? [parts[0], parts[1]] : sizes.a4);
    if (parts.includes('landscape')) dims = [dims[1], dims[0]];
    const W = px(dims[0]) - px(ml) - px(mr), H = px(dims[1]) - px(mt) - px(mb);
    const root = document.documentElement;
    root.style.width = W + 'px';
    const height = () => Math.max(document.body.scrollHeight, root.scrollHeight);
    if (height() <= H + 2) { root.style.width = ''; return 1; }
    let lo = 0.5, hi = 1;
    for (let i = 0; i < 9; i++) { const z = (lo + hi) / 2; root.style.zoom = z; root.style.width = (W / z) + 'px'; if (height() * z <= H) lo = z; else hi = z; }
    root.style.zoom = lo; root.style.width = (W / lo) + 'px';
    document.body.style.overflow = 'hidden';
    return lo;
  })()`;
}

module.exports = { chat, parse, prepareHtml, FIT_SCRIPT, FAST, SMART, SYSTEM };
