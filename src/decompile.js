import { mkdirSync, readFileSync, writeFileSync, copyFileSync, existsSync, readdirSync, statSync, rmSync, lstatSync } from 'node:fs';
import { join, relative, sep } from 'node:path';
import { createHash } from 'node:crypto';
import { run, have, safeEntryNames } from './tools.js';
import { decodeAxml } from './axml.js';

export const sha = (buf) => createHash('sha256').update(buf).digest('hex');

/** Entries that are NOT copied as plain files: signatures, compiled code and compiled resources. */
export const isGenerated = (name) => name.startsWith('META-INF/') || name === 'AndroidManifest.xml' || /^classes\d*\.dex$/.test(name) || name === 'resources.arsc' || name.startsWith('res/');

export function walk(dir, base = dir, out = []) {
  for (const d of readdirSync(dir, { withFileTypes: true })) {
    const f = join(dir, d.name);
    if (d.isSymbolicLink()) continue;
    if (d.isDirectory()) walk(f, base, out);
    else out.push(relative(base, f).split(sep).join('/'));
  }
  return out;
}

export async function listApk(apk) {
  const r = await run('unzip', ['-Z1', apk]);
  if (r.code !== 0) throw new Error('This file is not a valid APK/ZIP');
  return safeEntryNames(r.out.split('\n').map((s) => s.trim()).filter(Boolean));
}

/** Package prefixes that belong to the app itself (so Android libraries are not dumped into the output). */
export function appPrefixes(manifestXml) {
  const set = new Set();
  const take = (cls) => { const p = cls.replace(/^\./, '').split('.'); if (p.length >= 3) set.add(p.slice(0, 3).join('/')); };
  const pkg = /<manifest[^>]*\spackage="([^"]+)"/.exec(manifestXml)?.[1];
  if (pkg) take(pkg + '.x');
  for (const m of manifestXml.matchAll(/android:name="([\w.$]+\.[\w.$]+)"/g)) if (!m[1].startsWith('android.') && !m[1].startsWith('androidx.')) take(m[1].startsWith('.') ? (pkg || '') + m[1] : m[1]);
  return [...set];
}

/**
 * APK → project folder:
 *   AndroidManifest.xml   decoded, readable
 *   java/                 decompiled app source (JADX), libraries left out
 *   assets/, lib/, …      the original files, byte-for-byte
 *   .jan/                 original.apk + hashes, used by compile
 */
export async function decompile({ apk, outDir, name, log = () => {}, opts = {}, signal }) {
  const names = await listApk(apk);
  if (!names.includes('AndroidManifest.xml')) throw new Error('No AndroidManifest.xml — this is not an Android app');
  const root = join(outDir, name);
  rmSync(root, { recursive: true, force: true });
  mkdirSync(join(root, '.jan'), { recursive: true });
  const meta = { tool: 'JAN Manager 1.0', name, originalSha256: sha(readFileSync(apk)), files: {}, generated: {}, created: new Date().toISOString() };
  const warnings = [];

  log('Reading manifest…');
  const manifest = decodeAxml((await extractOne(apk, 'AndroidManifest.xml')));
  writeFileSync(join(root, 'AndroidManifest.xml'), manifest);
  meta.generated['AndroidManifest.xml'] = sha(manifest);

  const plain = names.filter((n) => !n.endsWith('/') && !isGenerated(n));
  log(`Extracting ${plain.length} original files…`);
  if (plain.length) {
    const r = await run('unzip', ['-q', '-o', apk, '-x', 'META-INF/*', 'AndroidManifest.xml', 'classes*.dex', 'resources.arsc', 'res/*', '-d', root]);
    if (r.code > 1) throw new Error('Could not extract files: ' + r.out.slice(0, 200));
  }
  for (const f of walk(root)) {
    if (f.startsWith('.jan/') || f === 'AndroidManifest.xml') continue;
    meta.files[f] = sha(readFileSync(join(root, f)));
  }

  if (opts.skipJava) { log('Skipping Java as requested'); warnings.push('Java decompiling was skipped as requested.'); }
  else if (have('jadx') || opts.jadxBin) {
    log('Decompiling code to Java (this can take a minute)…');
    const tmp = join(outDir, name + '.jadx');
    rmSync(tmp, { recursive: true, force: true });
    const r = await run(opts.jadxBin || 'jadx', ['--no-res', '--threads-count', '1', '-d', tmp, apk], { signal, timeoutMs: 420000, env: { JAVA_OPTS: process.env.JAVA_OPTS || '-Xmx256m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m' } });
    if (/OutOfMemoryError|GC overhead/.test(r.out) || r.code === 137 || r.code === -2) warnings.push(r.code === -2 ? 'Java decompiling took too long and was stopped; the files and manifest are still included.' : 'This app is too big for the server memory, so Java decompiling stopped early. Manifest and files are still included. A bigger server would decompile it fully.');
    if (signal?.aborted) throw new Error('Cancelled');
    const src = join(tmp, 'sources');
    if (!existsSync(src)) warnings.push(`JADX produced no Java source (${r.out.split('\n').slice(-3).join(' ').slice(0, 200)})`);
    else {
      const prefixes = opts.includeLibs ? null : appPrefixes(manifest);
      let kept = 0;
      for (const f of walk(src)) {
        if (prefixes && !prefixes.some((p) => f.startsWith(p + '/'))) continue;
        const dest = join(root, 'java', f);
        mkdirSync(join(dest, '..'), { recursive: true });
        copyFileSync(join(src, f), dest);
        meta.generated['java/' + f] = sha(readFileSync(dest));
        kept++;
      }
      log(`Java files: ${kept}${prefixes ? ` (app code only: ${prefixes.join(', ')})` : ''}`);
      if (r.code !== 0) warnings.push('JADX reported some methods it could not fully decompile; look for "JADX WARN" comments in the Java.');
      if (!kept) warnings.push('No app classes matched the package name, so java/ is empty. Re-run with “include libraries”.');
    }
    rmSync(tmp, { recursive: true, force: true });
  } else warnings.push('Java decompiler (JADX) is not installed on this server, so java/ was skipped.');

  copyFileSync(apk, join(root, '.jan', 'original.apk'));
  writeFileSync(join(root, '.jan', 'meta.json'), JSON.stringify(meta, null, 1));
  writeFileSync(join(root, 'README.txt'), `Decompiled by JAN Manager\n\nAndroidManifest.xml  readable manifest (edits are NOT applied when compiling yet)\njava/                decompiled Java — close to the original, not identical (names/comments are lost when an app is compiled)\nassets/, lib/, …     original files; edit/add/delete them freely, then Compile\n.jan/                keep this folder — Compile needs it\n`);
  log('Packing zip…');
  const zipPath = join(outDir, `${name}-project.zip`);
  rmSync(zipPath, { force: true });
  const z = await run('zip', ['-q', '-r', '-X', zipPath, name], { cwd: outDir });
  if (z.code !== 0) throw new Error('Could not create zip: ' + z.out.slice(0, 200));
  return { file: zipPath, downloadName: `${name}-project.zip`, warnings, stats: { files: Object.keys(meta.files).length, java: Object.keys(meta.generated).filter((k) => k.startsWith('java/')).length } };
}

async function extractOne(apk, entry) {
  const { spawn } = await import('node:child_process');
  return new Promise((res, rej) => {
    const p = spawn('unzip', ['-p', apk, entry]); const chunks = [];
    p.stdout.on('data', (c) => chunks.push(c)); p.on('error', rej);
    p.on('close', (c) => (c === 0 ? res(Buffer.concat(chunks)) : rej(new Error(`Cannot read ${entry}`))));
  });
}
void statSync; void lstatSync;
