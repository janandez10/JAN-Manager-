/**
 * Android binary XML (AndroidManifest.xml inside an APK) → readable XML text. Dependency-free.
 * Resource references that point into resources.arsc are shown as @0x7f… (resources are not decoded).
 */
const CHUNK = { STRING_POOL: 0x0001, XML: 0x0003, START_NS: 0x0100, END_NS: 0x0101, START: 0x0102, END: 0x0103, CDATA: 0x0104, RESMAP: 0x0180 };
const ANDROID_NS = 'http://schemas.android.com/apk/res/android';

function readStringPool(buf, off) {
  const strCount = buf.readUInt32LE(off + 8);
  const flags = buf.readUInt32LE(off + 16);
  const strStart = buf.readUInt32LE(off + 20);
  const utf8 = (flags & 0x100) !== 0;
  const strings = [];
  for (let i = 0; i < strCount; i++) {
    let p = off + strStart + buf.readUInt32LE(off + 28 + i * 4);
    if (utf8) {
      const len16 = buf[p] & 0x80 ? ((buf[p] & 0x7f) << 8) | buf[p + 1] : buf[p]; p += buf[p] & 0x80 ? 2 : 1; void len16;
      let n = buf[p]; if (n & 0x80) { n = ((n & 0x7f) << 8) | buf[p + 1]; p += 2; } else p += 1;
      strings.push(buf.toString('utf8', p, p + n));
    } else {
      let n = buf.readUInt16LE(p); p += 2;
      if (n & 0x8000) { n = ((n & 0x7fff) << 16) | buf.readUInt16LE(p); p += 2; }
      strings.push(buf.toString('utf16le', p, p + n * 2));
    }
  }
  return strings;
}

const esc = (s) => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');

function value(type, data, raw, strings) {
  switch (type) {
    case 0x03: return strings[raw] ?? '';
    case 0x01: return `@${data >>> 0 === 0 ? 'null' : '0x' + (data >>> 0).toString(16)}`;
    case 0x02: return `?0x${(data >>> 0).toString(16)}`;
    case 0x04: { const b = Buffer.alloc(4); b.writeUInt32LE(data >>> 0); return String(b.readFloatLE(0)); }
    case 0x10: return String(data | 0);
    case 0x11: return '0x' + (data >>> 0).toString(16);
    case 0x12: return data ? 'true' : 'false';
    case 0x1c: case 0x1d: case 0x1e: case 0x1f: return '#' + (data >>> 0).toString(16).padStart(8, '0');
    default: return '0x' + (data >>> 0).toString(16);
  }
}

export function decodeAxml(buf) {
  if (buf.length < 8 || buf.readUInt16LE(0) !== CHUNK.XML) throw new Error('Not an Android binary XML file');
  let strings = [];
  const nsMap = new Map(); // uri -> prefix
  const pending = [];      // namespace declarations to print on the next element
  const out = ['<?xml version="1.0" encoding="utf-8"?>'];
  let depth = 0;
  let off = buf.readUInt16LE(2);
  while (off + 8 <= buf.length) {
    const type = buf.readUInt16LE(off), headerSize = buf.readUInt16LE(off + 2), size = buf.readUInt32LE(off + 4);
    if (size < 8) break;
    if (type === CHUNK.STRING_POOL) strings = readStringPool(buf, off);
    else if (type === CHUNK.START_NS) {
      const prefix = strings[buf.readInt32LE(off + 16)], uri = strings[buf.readInt32LE(off + 20)];
      nsMap.set(uri, prefix); pending.push([prefix, uri]);
    } else if (type === CHUNK.START) {
      const nsIdx = buf.readInt32LE(off + 16), nameIdx = buf.readInt32LE(off + 20);
      const attrStart = buf.readUInt16LE(off + 24), attrSize = buf.readUInt16LE(off + 26), attrCount = buf.readUInt16LE(off + 28);
      const attrs = pending.splice(0).map(([p, u]) => `xmlns:${p}="${esc(u)}"`);
      for (let i = 0; i < attrCount; i++) {
        const a = off + 16 + attrStart + i * attrSize;
        const ans = buf.readInt32LE(a), an = buf.readInt32LE(a + 4), raw = buf.readInt32LE(a + 8);
        const vtype = buf[a + 15], data = buf.readInt32LE(a + 16);
        const prefix = ans >= 0 ? nsMap.get(strings[ans]) || (strings[ans] === ANDROID_NS ? 'android' : 'ns') : '';
        attrs.push(`${prefix ? prefix + ':' : ''}${strings[an]}="${esc(value(vtype, data, raw, strings))}"`);
      }
      const tag = (nsIdx >= 0 ? (nsMap.get(strings[nsIdx]) || '') + ':' : '') + strings[nameIdx];
      const ind = '    '.repeat(depth);
      out.push(attrs.length > 3 ? `${ind}<${tag}\n${attrs.map((x) => `${ind}    ${x}`).join('\n')}>` : `${ind}<${tag}${attrs.length ? ' ' + attrs.join(' ') : ''}>`);
      depth++;
    } else if (type === CHUNK.END) {
      depth--;
      const nsIdx = buf.readInt32LE(off + 16), nameIdx = buf.readInt32LE(off + 20);
      const tag = (nsIdx >= 0 ? (nsMap.get(strings[nsIdx]) || '') + ':' : '') + strings[nameIdx];
      const last = out[out.length - 1];
      if (last.trimStart().startsWith('<' + tag) && !last.includes('</') && !last.endsWith('/>') && !last.endsWith('\n') && !last.includes('\n')) out[out.length - 1] = last.replace(/>$/, ' />');
      else out.push(`${'    '.repeat(depth)}</${tag}>`);
    } else if (type === CHUNK.CDATA) {
      out.push('    '.repeat(depth) + esc(strings[buf.readInt32LE(off + 16)] ?? ''));
    }
    off += size; void headerSize;
  }
  return out.join('\n') + '\n';
}
