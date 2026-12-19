import http from 'node:http';
import { createWriteStream, readFileSync, statSync, createReadStream } from 'node:fs';
import { join, resolve } from 'node:path';
import { randomBytes, timingSafeEqual } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { makeJobs } from './jobs.js';
import { makeSigner } from './signing.js';
import { decompile, decompileJava } from './decompile.js';
import { compile } from './compile.js';
import { have } from './tools.js';

const INDEX = fileURLToPath(new URL('../web/index.html', import.meta.url));
const MAX_BYTES = (Number(process.env.JANM_MAX_MB) || 500) * 1024 * 1024;

export async function createServer({ token, dataDir, signer }) {
  const jobs = makeJobs(dataDir);
  signer ||= await makeSigner(dataDir);
  const fails = new Map(); const hits = new Map();
  const ipOf = (req) => (process.env.TRUST_PROXY === 'true' && String(req.headers['x-forwarded-for'] || '').split(',')[0].trim()) || req.socket.remoteAddress;
  const same = (a, b) => { const x = Buffer.from(a), y = Buffer.from(b); return x.length === y.length && timingSafeEqual(x, y); };
  const json = (res, code, o) => { res.writeHead(code, { 'content-type': 'application/json', 'cache-control': 'no-store' }); res.end(JSON.stringify(o)); };
  const safeName = (s, ext) => (String(s || 'app').replace(/\.[A-Za-z0-9]+$/, '').replace(/[^\w.-]+/g, '_').replace(/^\.+/, '').slice(0, 60) || 'app') + (ext || '');

  /** Stream the request body to a file, refusing anything above MAX_BYTES. */
  const saveBody = (req, file) => new Promise((resolve, reject) => {
    const declared = Number(req.headers['content-length'] || 0);
    if (declared > MAX_BYTES) { req.resume(); return reject(Object.assign(new Error(`File too large (max ${MAX_BYTES / 1048576} MB)`), { code: 413 })); }
    const out = createWriteStream(file); let n = 0, failed = false;
    req.on('data', (c) => { n += c.length; if (n > MAX_BYTES && !failed) { failed = true; out.destroy(); req.destroy(); reject(Object.assign(new Error('File too large'), { code: 413 })); } });
    req.pipe(out);
    out.on('finish', () => !failed && resolve(n));
    out.on('error', reject);
  });

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://x');
    res.setHeader('x-content-type-options', 'nosniff');
    try {
      if (req.method === 'GET' && (url.pathname === '/' || url.pathname === '/index.html')) {
        res.writeHead(200, { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store', 'content-security-policy': "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'" });
        return res.end(readFileSync(INDEX));
      }
      if (url.pathname === '/health') return json(res, 200, { ok: true });

      // Download: the job id (192 random bits) is the capability, so the Android downloader needs no header.
      let m;
      if ((m = /^\/d\/([0-9a-f]{48})\/[^/]+$/.exec(url.pathname)) && req.method === 'GET') {
        const j = jobs.get(m[1]);
        const want = decodeURIComponent(url.pathname.split('/').pop());
        const r = [j?.result, j?.java?.result].find((x) => x && x.downloadName === want);
        if (!r) return json(res, 404, { error: 'Expired or not found' });
        res.writeHead(200, { 'content-type': r.file.endsWith('.apk') ? 'application/vnd.android.package-archive' : 'application/zip', 'content-length': statSync(r.file).size, 'content-disposition': `attachment; filename="${r.downloadName}"`, 'cache-control': 'no-store' });
        return createReadStream(r.file).pipe(res);
      }

      if (!url.pathname.startsWith('/api/')) return json(res, 404, { error: 'Not found' });
      const ip = ipOf(req), now = Date.now();
      const h = (hits.get(ip) || []).filter((t) => now - t < 60000); h.push(now); hits.set(ip, h);
      if (h.length > 300) return json(res, 429, { error: 'Too many requests' });
      const f = (fails.get(ip) || []).filter((t) => now - t < 600000);
      if (f.length > 10) return json(res, 429, { error: 'Too many failed attempts — wait 10 minutes' });
      const given = (req.headers.authorization || '').replace(/^Bearer\s+/i, '');
      if (!given || !same(given, token)) { f.push(now); fails.set(ip, f); return json(res, 401, { error: 'Unauthorized' }); }

      if (url.pathname === '/api/info') return json(res, 200, { name: 'JAN Manager', maxMb: MAX_BYTES / 1048576, tools: { jadx: have('jadx'), apksigner: have('apksigner'), zipalign: have('zipalign') } });

      if (url.pathname === '/api/decompile' && req.method === 'POST') {
        const job = jobs.create('decompile'); const name = safeName(url.searchParams.get('name'));
        const apk = join(job.dir, 'input.apk');
        try { await saveBody(req, apk); } catch (e) { jobs.remove(job.id); return json(res, e.code || 500, { error: e.message }); }
        const includeLibs = url.searchParams.get('libs') === '1' && process.env.JANM_ALLOW_LIBS === '1';
        const wantJava = url.searchParams.get('nojava') !== '1';
        jobs.start(job, async (j) => {
          const r = await decompile({ apk, outDir: j.dir, name, signal: j.ac.signal, log: (l) => j.log.push(l) });
          if (wantJava) jobs.startJava(j, async () => decompileJava({ apk, outDir: j.dir, name, manifest: r.manifest, signal: j.ac.signal, log: (l) => j.log.push(l), opts: { includeLibs } }));
          return { ...r, manifest: undefined, size: statSync(r.file).size };
        });
        return json(res, 202, jobs.view(job));
      }
      if (url.pathname === '/api/compile' && req.method === 'POST') {
        const job = jobs.create('compile'); const zip = join(job.dir, 'input.zip');
        try { await saveBody(req, zip); } catch (e) { jobs.remove(job.id); return json(res, e.code || 500, { error: e.message }); }
        jobs.start(job, async (j) => { const r = await compile({ zip, workDir: j.dir, signer, log: (l) => j.log.push(l) }); return { ...r, size: statSync(r.file).size }; });
        return json(res, 202, jobs.view(job));
      }
      if (url.pathname === '/api/jobs/cancel-all' && req.method === 'POST') { jobs.cancelAll(); return json(res, 200, { ok: true }); }
      if ((m = /^\/api\/jobs\/([0-9a-f]{48})$/.exec(url.pathname)) && req.method === 'DELETE') return json(res, jobs.cancel(m[1]) ? 200 : 404, { ok: true });
      if ((m = /^\/api\/jobs\/([0-9a-f]{48})$/.exec(url.pathname)) && req.method === 'GET') {
        const j = jobs.get(m[1]); return j ? json(res, 200, jobs.view(j)) : json(res, 404, { error: 'Expired or not found' });
      }
      return json(res, 404, { error: 'Not found' });
    } catch (e) { if (!res.headersSent) json(res, 500, { error: e.message }); else res.end(); }
  });
  server.jobs = jobs;
  return server;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  let token = process.env.JANM_TOKEN;
  if (!token) { token = randomBytes(24).toString('hex'); console.log(`No JANM_TOKEN set — generated for this run:\n  ${token}`); }
  const dataDir = resolve(process.env.JANM_DATA || './data');
  const server = await createServer({ token, dataDir });
  const port = Number(process.env.PORT || 8788), host = process.env.HOST || '127.0.0.1';
  server.listen(port, host, () => console.log(`JAN Manager → http://${host}:${port}  (jadx:${have('jadx')} apksigner:${have('apksigner')} zipalign:${have('zipalign')})`));
}
