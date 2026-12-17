import { mkdirSync, readFileSync, copyFileSync, existsSync, readdirSync, rmSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { run, have, safeEntryNames } from './tools.js';
import { sha, walk } from './decompile.js';

/**
 * Project folder (zip) → signed APK.
 * Starts from .jan/original.apk and applies every change made to the original files
 * (assets/, lib/, kotlin/, …): modified, added and deleted. Then removes the old signature,
 * zip-aligns and signs. Manifest/Java edits are detected and reported, not compiled (yet).
 */
export async function compile({ zip, workDir, signer, log = () => {}, signal }) {
  const list = await run('unzip', ['-Z1', zip]);
  if (list.code !== 0) throw new Error('This is not a valid zip file');
  safeEntryNames(list.out.split('\n').map((s) => s.trim()).filter(Boolean));
  const proj = join(workDir, 'project');
  rmSync(proj, { recursive: true, force: true });
  mkdirSync(proj, { recursive: true });
  const x = await run('unzip', ['-q', '-o', zip, '-d', proj]);
  if (x.code > 1) throw new Error('Could not unzip: ' + x.out.slice(0, 200));
  // the project may be wrapped in one folder
  let root = proj;
  const kids = readdirSync(proj);
  if (!existsSync(join(proj, '.jan')) && kids.length === 1 && statSync(join(proj, kids[0])).isDirectory()) root = join(proj, kids[0]);
  if (!existsSync(join(root, '.jan', 'original.apk')) || !existsSync(join(root, '.jan', 'meta.json'))) throw new Error('The .jan folder is missing. Compile needs the project exactly as JAN Manager decompiled it (keep the .jan folder).');
  const meta = JSON.parse(readFileSync(join(root, '.jan', 'meta.json'), 'utf8'));
  const warnings = [];

  const now = {};
  for (const f of walk(root)) {
    if (f.startsWith('.jan/') || f === 'AndroidManifest.xml' || f.startsWith('java/') || f === 'README.txt') continue;
    now[f] = sha(readFileSync(join(root, f)));
  }
  const modified = [], added = [], deleted = [];
  for (const [f, h] of Object.entries(now)) { if (!(f in meta.files)) added.push(f); else if (meta.files[f] !== h) modified.push(f); }
  for (const f of Object.keys(meta.files)) if (!(f in now)) deleted.push(f);

  // generated parts: warn when edited (they are not compiled in this version)
  const gen = { manifest: false, java: false };
  for (const [f, h] of Object.entries(meta.generated || {})) {
    const p = join(root, f);
    if (!existsSync(p)) { gen[f === 'AndroidManifest.xml' ? 'manifest' : 'java'] = true; continue; }
    if (sha(readFileSync(p)) !== h) gen[f === 'AndroidManifest.xml' ? 'manifest' : 'java'] = true;
  }
  if (gen.manifest) warnings.push('AndroidManifest.xml was edited, but manifest edits are not compiled yet — the original manifest is kept.');
  if (gen.java) warnings.push('Java files were edited, but Java is not recompiled yet — the original code is kept. (Edit assets/web files instead.)');

  log(`Changes: ${modified.length} modified, ${added.length} added, ${deleted.length} deleted`);
  const work = join(workDir, 'work.apk');
  copyFileSync(join(root, '.jan', 'original.apk'), work);

  const strip = await run('zip', ['-q', '-d', work, 'META-INF/*.SF', 'META-INF/*.RSA', 'META-INF/*.DSA', 'META-INF/*.EC', 'META-INF/MANIFEST.MF']);
  if (strip.code !== 0 && strip.code !== 12) throw new Error('Could not remove the old signature: ' + strip.out.slice(0, 200));
  if (deleted.length) {
    const d = await run('zip', ['-q', '-d', work, '-@'], { input: deleted.join('\n') + '\n' });
    if (d.code !== 0 && d.code !== 12) throw new Error('Could not delete files: ' + d.out.slice(0, 200));
  }
  const upd = [...modified, ...added];
  const stored = upd.filter((f) => f.startsWith('lib/') || /\.(so)$/.test(f));
  const packed = upd.filter((f) => !stored.includes(f));
  for (const [names, level] of [[packed, '-6'], [stored, '-0']]) {
    if (!names.length) continue;
    const a = await run('zip', ['-q', '-X', level, work, '-@'], { cwd: root, input: names.join('\n') + '\n' });
    if (a.code !== 0) throw new Error('Could not add files: ' + a.out.slice(0, 200));
  }

  let current = work;
  if (have('zipalign')) {
    const aligned = join(workDir, 'aligned.apk');
    rmSync(aligned, { force: true });
    const za = await run('zipalign', ['-p', '-f', '4', current, aligned]);
    if (za.code === 0) current = aligned; else warnings.push('zipalign failed: ' + za.out.slice(0, 120));
  } else warnings.push('zipalign is not installed on this server; the APK is not aligned.');

  log('Signing…');
  const out = join(workDir, `${meta.name}-rebuilt.apk`);
  rmSync(out, { force: true });
  await signer(current, out);
  log('Done');
  return { file: out, downloadName: `${meta.name}-rebuilt.apk`, warnings, stats: { modified: modified.length, added: added.length, deleted: deleted.length }, changes: { modified, added, deleted } };
}
