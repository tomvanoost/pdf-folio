// Builds keys.json from local.properties (which is never shared). The keys are lightly scrambled
// so they are not plain strings inside the app, like the Android version.
const fs = require('fs'), path = require('path');
const root = path.join(__dirname, '..');
const props = {};
const f = path.join(root, 'local.properties');
if (fs.existsSync(f)) for (const line of fs.readFileSync(f, 'utf8').split(/\r?\n/)) {
  const m = line.match(/^\s*([\w.]+)\s*=\s*(.*)\s*$/); if (m) props[m[1]] = m[2];
}
const scramble = (k) => [...Buffer.from(k || '', 'utf8')].map((b, i) => (b ^ (0x5a + i * 7)) & 0xff);
fs.writeFileSync(path.join(root, 'keys.json'), JSON.stringify({ g: scramble(props['gemini.key']), n: scramble(props['nutrient.key']) }));
console.log('keys.json written', props['gemini.key'] ? '(gemini ok)' : '(no gemini key)', props['nutrient.key'] ? '(nutrient ok)' : '(no nutrient key)');
