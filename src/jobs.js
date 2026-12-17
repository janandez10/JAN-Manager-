import { randomBytes } from 'node:crypto';
import { mkdirSync, rmSync, statSync } from 'node:fs';
import { join } from 'node:path';

/**
 * Two lanes: "fast" (file extraction / compile, 2 at a time) and "slow" (Java decompiling, 1 at a time),
 * so a slow Java job never blocks the quick results. Files expire after ttlMs.
 */
export function makeJobs(dataDir, { ttlMs = 3600_000 } = {}) {
  const jobs = new Map();
  const lanes = { fast: { q: [], n: 0, max: 2 }, slow: { q: [], n: 0, max: 1 } };

  const pump = (lane) => {
    const L = lanes[lane];
    while (L.n < L.max && L.q.length) {
      const { job, fn, target } = L.q.shift();
      L.n++; target.status = 'running'; target.started = Date.now();
      Promise.resolve().then(() => fn(job)).then((r) => { target.result = r; target.status = 'done'; })
        .catch((e) => { target.status = 'error'; target.error = e.message; job.log.push((target === job ? '' : 'Java: ') + 'ERROR: ' + e.message); })
        .finally(() => { L.n--; target.finished = Date.now(); pump(lane); });
    }
  };
  const enqueue = (lane, job, fn, target) => { lanes[lane].q.push({ job, fn, target }); pump(lane); };

  const timer = setInterval(() => {
    for (const [id, j] of jobs) if (Date.now() - j.created > ttlMs && j.status !== 'running' && j.java?.status !== 'running') { rmSync(j.dir, { recursive: true, force: true }); jobs.delete(id); }
  }, 60000);
  timer.unref();

  const file = (id, r) => r && { name: r.downloadName, size: r.size ?? (() => { try { return statSync(r.file).size; } catch { return 0; } })(), warnings: r.warnings, stats: r.stats, changes: r.changes, url: `/d/${id}/${encodeURIComponent(r.downloadName)}` };

  return {
    create(kind) {
      const id = randomBytes(24).toString('hex');
      const dir = join(dataDir, 'jobs', id);
      mkdirSync(dir, { recursive: true });
      const job = { id, kind, dir, status: 'queued', log: [], created: Date.now(), ac: new AbortController() };
      jobs.set(id, job);
      return job;
    },
    start(job, fn) { enqueue('fast', job, fn, job); },
    /** Queue the slow Java stage for a job whose stage 1 has finished. */
    startJava(job, fn) { job.java = { status: 'queued' }; enqueue('slow', job, fn, job.java); },
    get: (id) => jobs.get(id),
    view(j) {
      return {
        id: j.id, kind: j.kind, status: j.status, log: j.log, error: j.error,
        queue: lanes.fast.q.findIndex((x) => x.job === j) + 1,
        result: file(j.id, j.result),
        java: j.java && { status: j.java.status, error: j.java.error, queue: lanes.slow.q.findIndex((x) => x.job === j) + 1, result: file(j.id, j.java.result) },
      };
    },
    /** Cancel a queued or running job (kills its process). */
    cancel(id) {
      const j = jobs.get(id); if (!j) return false;
      for (const L of Object.values(lanes)) {
        const qi = L.q.findIndex((x) => x.job === j);
        if (qi >= 0) { const [x] = L.q.splice(qi, 1); x.target.status = 'error'; x.target.error = 'Cancelled'; }
      }
      if (j.status === 'running' || j.java?.status === 'running') j.ac.abort();
      return true;
    },
    cancelAll() { for (const j of jobs.values()) if (['queued', 'running'].includes(j.status) || ['queued', 'running'].includes(j.java?.status)) this.cancel(j.id); },
    remove(id) { const j = jobs.get(id); if (j) { rmSync(j.dir, { recursive: true, force: true }); jobs.delete(id); } },
  };
}
