// Worker: unpacks a .tar.bz2 (a Piper voice) into a folder.
const { workerData, parentPort } = require('worker_threads');
const fs = require('fs'), path = require('path');
const bz = require(workerData.bzip);
const raw = bz.decode(Buffer.from(workerData.data));
const dest = path.resolve(workerData.dest);
let off = 0, longName = null;
while (off + 512 <= raw.length) {
  const hdr = raw.subarray(off, off + 512);
  if (hdr.every((b) => b === 0)) break;
  const str = (a, b) => hdr.subarray(a, b).toString('utf8').replace(/\0[\s\S]*$/, '');
  let name = str(0, 100); const prefix = str(345, 500); if (prefix && str(257, 263).startsWith('ustar')) name = prefix + '/' + name;
  const size = parseInt(str(124, 136).trim() || '0', 8) || 0;
  const type = String.fromCharCode(hdr[156] || 48);
  off += 512;
  const body = raw.subarray(off, off + size);
  off += Math.ceil(size / 512) * 512;
  if (type === 'L') { longName = body.toString('utf8').replace(/\0[\s\S]*$/, ''); continue; }
  if (longName) { name = longName; longName = null; }
  if (type === 'x' || type === 'g') continue;
  const out = path.resolve(dest, name);
  if (!out.startsWith(dest + path.sep)) continue; // never write outside the folder
  if (type === '5') fs.mkdirSync(out, { recursive: true });
  else if (type === '0' || type === '\0' || type === '7') { fs.mkdirSync(path.dirname(out), { recursive: true }); fs.writeFileSync(out, body); }
}
parentPort.postMessage(true);
