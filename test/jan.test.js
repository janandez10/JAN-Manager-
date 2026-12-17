import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, readFileSync, mkdirSync, existsSync, rmSync, copyFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { decodeAxml } from '../src/axml.js';
import { decompile, appPrefixes } from '../src/decompile.js';
import { compile } from '../src/compile.js';
import { safeEntryNames } from '../src/tools.js';
import { createServer } from '../src/server.js';

const tmp = () => mkdtempSync(join(tmpdir(), 'janm-'));
const sh = (cmd, args, cwd) => { const r = spawnSync(cmd, args, { cwd, encoding: 'utf8' }); assert.equal(r.status, 0, r.stderr); return r.stdout; };
const manifestBin = readFileSync(new URL('./fixtures/ludo-manifest.bin', import.meta.url));

/** A tiny but structurally realistic APK. */
function fakeApk() {
  const d = tmp(); const src = join(d, 'src'); mkdirSync(join(src, 'assets/js'), { recursive: true }); mkdirSync(join(src, 'lib/arm64-v8a'), { recursive: true }); mkdirSync(join(src, 'META-INF'), { recursive: true }); mkdirSync(join(src, 'res/drawable'), { recursive: true });
  writeFileSync(join(src, 'AndroidManifest.xml'), manifestBin);
  writeFileSync(join(src, 'classes.dex'), 'dex\n035\0');
  writeFileSync(join(src, 'resources.arsc'), 'arsc');
  writeFileSync(join(src, 'res/drawable/icon.png'), 'png');
  writeFileSync(join(src, 'assets/index.html'), '<h1>Ludo</h1>');
  writeFileSync(join(src, 'assets/js/app.js'), 'console.log(1)');
  writeFileSync(join(src, 'assets/old.txt'), 'remove me');
  writeFileSync(join(src, 'lib/arm64-v8a/libx.so'), 'ELF');
  for (const f of ['CERT.SF', 'CERT.RSA', 'MANIFEST.MF']) writeFileSync(join(src, 'META-INF', f), 'sig');
  const apk = join(d, 'app.apk');
  sh('zip', ['-q', '-r', '-X', apk, '.'], src);
  return { apk, dir: d };
}

test('AXML decoder produces readable manifest XML', () => {
  const x = decodeAxml(manifestBin);
  assert.match(x, /package="com\.ludoleague\.app"/);
  assert.match(x, /<uses-permission android:name="android\.permission\.INTERNET" \/>/);
  assert.match(x, /android:name="com\.ludoleague\.app\.MainActivity"/);
  assert.match(x, /<\/application>/);
  assert.throws(() => decodeAxml(Buffer.from('not xml at all')), /binary XML/);
});

test('appPrefixes keeps app code and drops libraries', () => {
  assert.deepEqual(appPrefixes(decodeAxml(manifestBin)), ['com/ludoleague/app']);
});

test('unsafe archive paths are rejected', () => {
  assert.throws(() => safeEntryNames(['a/../../etc/passwd']));
  assert.throws(() => safeEntryNames(['/etc/passwd']));
  assert.throws(() => safeEntryNames(['a\\b']));
  assert.doesNotThrow(() => safeEntryNames(['assets/ok.txt', 'dir/']));
});

test('decompile → edit → compile round trip', async () => {
  const { apk, dir } = fakeApk();
  const out = join(dir, 'out'); mkdirSync(out);
  const logs = [];
  const r = await decompile({ apk, outDir: out, name: 'ludo', log: (l) => logs.push(l) });
  const root = join(out, 'ludo');
  // project layout: manifest + original files; no res/ no smali/ no dex
  assert.ok(existsSync(join(root, 'AndroidManifest.xml')));
  assert.equal(readFileSync(join(root, 'assets/index.html'), 'utf8'), '<h1>Ludo</h1>');
  assert.ok(existsSync(join(root, 'lib/arm64-v8a/libx.so')));
  for (const gone of ['res', 'smali', 'classes.dex', 'resources.arsc', 'META-INF']) assert.ok(!existsSync(join(root, gone)), gone);
  assert.ok(existsSync(join(root, '.jan/original.apk')));
  assert.ok(!existsSync(join(root, 'java')), 'java is a separate download');
  assert.deepEqual(r.warnings, []);

  // edit: modify, add, delete — then repack the zip like a user would
  writeFileSync(join(root, 'assets/index.html'), '<h1>Ludo EDITED</h1>');
  writeFileSync(join(root, 'assets/new.json'), '{"a":1}');
  rmSync(join(root, 'assets/old.txt'));
  const edited = join(dir, 'edited.zip');
  sh('zip', ['-q', '-r', '-X', edited, 'ludo'], out);

  let signed = 0;
  const signer = async (inp, outp) => { signed++; copyFileSync(inp, outp); };
  const work = join(dir, 'work'); mkdirSync(work);
  const c = await compile({ zip: edited, workDir: work, signer });
  assert.equal(signed, 1);
  assert.deepEqual(c.changes, { modified: ['assets/index.html'], added: ['assets/new.json'], deleted: ['assets/old.txt'] });
  assert.deepEqual(c.warnings.filter((w) => !/zipalign/.test(w)), []);
  const names = sh('unzip', ['-Z1', c.file]).split('\n');
  for (const n of ['AndroidManifest.xml', 'classes.dex', 'resources.arsc', 'res/drawable/icon.png', 'assets/new.json', 'assets/js/app.js', 'lib/arm64-v8a/libx.so']) assert.ok(names.includes(n), n);
  assert.ok(!names.includes('assets/old.txt'));
  assert.ok(!names.some((n) => /^META-INF\/(CERT\.(SF|RSA)|MANIFEST\.MF)$/.test(n)), 'old signature removed');
  assert.equal(sh('unzip', ['-p', c.file, 'assets/index.html']), '<h1>Ludo EDITED</h1>');
  sh('unzip', ['-tq', c.file]);
  // native libs stay uncompressed
  assert.match(sh('unzip', ['-v', c.file]), /libx\.so/);
  assert.match(sh('unzip', ['-v', c.file]).split('\n').find((l) => l.includes('libx.so')), /Stored/);
});

test('compile warns when manifest or Java were edited, and rejects projects without .jan', async () => {
  const { apk, dir } = fakeApk();
  const out = join(dir, 'out'); mkdirSync(out);
  await decompile({ apk, outDir: out, name: 'app' });
  writeFileSync(join(out, 'app/AndroidManifest.xml'), '<manifest package="x.y.z"/>');
  const z = join(dir, 'p.zip'); sh('zip', ['-q', '-r', '-X', z, 'app'], out);
  const w1 = join(dir, 'w1'); mkdirSync(w1);
  const c = await compile({ zip: z, workDir: w1, signer: async (i, o) => copyFileSync(i, o) });
  assert.ok(c.warnings.some((w) => /Manifest edits are not compiled|manifest edits are not compiled/i.test(w)));

  const bad = join(dir, 'bad.zip'); mkdirSync(join(dir, 'nojan')); writeFileSync(join(dir, 'nojan/a.txt'), 'x'); sh('zip', ['-q', '-r', bad, 'nojan'], dir);
  const w2 = join(dir, 'w2'); mkdirSync(w2);
  await assert.rejects(compile({ zip: bad, workDir: w2, signer: async () => {} }), /\.jan folder is missing/);
  const notzip = join(dir, 'x.zip'); writeFileSync(notzip, 'hello');
  await assert.rejects(compile({ zip: notzip, workDir: w2, signer: async () => {} }), /not a valid zip/);
});

test('HTTP API: auth, upload → job → download for both directions', async () => {
  const { apk, dir } = fakeApk();
  const server = await createServer({ token: 'secret', dataDir: join(dir, 'data'), signer: async (i, o) => copyFileSync(i, o) });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const base = `http://127.0.0.1:${server.address().port}`;
  const H = { authorization: 'Bearer secret' };
  assert.equal((await fetch(base + '/api/info')).status, 401);
  assert.equal((await fetch(base + '/')).status, 200);
  const poll = async (id, java) => { for (let i = 0; i < 100; i++) { const j = await (await fetch(`${base}/api/jobs/${id}`, { headers: H })).json(); if (java ? ['done', 'error'].includes(j.java?.status) : (j.status === 'done' || j.status === 'error')) return j; await new Promise((r) => setTimeout(r, 100)); } throw new Error('timeout'); };

  const up = await fetch(base + '/api/decompile?name=My%20Ludo.apk', { method: 'POST', headers: H, body: readFileSync(apk) });
  assert.equal(up.status, 202);
  const job = await poll((await up.json()).id);
  assert.equal(job.status, 'done', job.error);
  assert.equal(job.result.name, 'My_Ludo-project.zip');
  const withJava = await poll(job.id, true);
  assert.ok(['error', 'done'].includes(withJava.java.status)); // no JADX in the test environment → error, but it did not block stage 1
  const zipBytes = Buffer.from(await (await fetch(base + job.result.url)).arrayBuffer());
  assert.equal(zipBytes.length, job.result.size);

  const up2 = await fetch(base + '/api/compile', { method: 'POST', headers: H, body: zipBytes });
  const job2 = await poll((await up2.json()).id);
  assert.equal(job2.status, 'done', job2.error);
  assert.equal(job2.result.name, 'My_Ludo-rebuilt.apk');
  const dl = await fetch(base + job2.result.url);
  assert.equal(dl.headers.get('content-type'), 'application/vnd.android.package-archive');

  const bad = await fetch(base + '/api/compile', { method: 'POST', headers: H, body: 'not a zip' });
  assert.equal((await poll((await bad.json()).id)).status, 'error');
  assert.equal((await fetch(base + '/d/' + '0'.repeat(48) + '/x.zip')).status, 404);
  server.close(); server.closeAllConnections(); server.jobs.remove(job.id);
});

test('cancel stops a running external process and removes queued jobs', async () => {
  const { run } = await import('../src/tools.js');
  const ac = new AbortController();
  const t = Date.now();
  const p = run('sleep', ['30'], { signal: ac.signal });
  setTimeout(() => ac.abort(), 150);
  const r = await p;
  assert.equal(r.code, -3);
  assert.ok(Date.now() - t < 5000);
  const { makeJobs } = await import('../src/jobs.js');
  const jobs = makeJobs(tmp());
  const a = jobs.create('x'), a2 = jobs.create('x'), b = jobs.create('x');
  let release, release2;
  jobs.start(a, () => new Promise((res) => { release = res; }));
  jobs.start(a2, () => new Promise((res) => { release2 = res; }));
  jobs.start(b, async () => ({ downloadName: 'x', file: 'x' }));
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(jobs.view(b).queue, 1); // two fast slots are busy
  jobs.cancel(b.id);
  assert.equal(jobs.view(b).status, 'error');
  release2({ downloadName: 'a2', file: 'a2' });
  release({ downloadName: 'a', file: 'a' });
});
