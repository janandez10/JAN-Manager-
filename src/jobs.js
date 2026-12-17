import { randomBytes } from 'node:crypto';
import { mkdirSync, rmSync } from 'node:fs';
import { join } from 'node:path';

/** In-memory job queue — one job at a time (the free server is small). Files expire after `ttlMs`. */
export function makeJobs(dataDir, { ttlMs = 3600_000 } = {}) {
  const jobs = new Map();
  const queue = [];
  let running = false;

  const pump = async () => {
    if (running) return;
    const next = queue.shift();
    if (!next) return;
    running = true;
    const { job, fn } = next;
    job.status = 'running'; job.started = Date.now();
    try { job.result = await fn(job); job.status = 'done'; }
    catch (e) { job.status = 'error'; job.error = e.message; job.log.push('ERROR: ' + e.message); }
    job.finished = Date.now();
    running = false;
    pump();
  };

  const timer = setInterval(() => {
    for (const [id, j] of jobs) if (Date.now() - j.created > ttlMs && j.status !== 'running') { rmSync(j.dir, { recursive: true, force: true }); jobs.delete(id); }
  }, 60000);
  timer.unref();

  return {
    create(kind) {
      const id = randomBytes(24).toString('hex');
      const dir = join(dataDir, 'jobs', id);
      mkdirSync(dir, { recursive: true });
      const job = { id, kind, dir, status: 'queued', log: [], created: Date.now(), ac: new AbortController() };
      jobs.set(id, job);
      return job;
    },
    start(job, fn) { queue.push({ job, fn }); pump(); },
    get: (id) => jobs.get(id),
    view(j) { return { id: j.id, kind: j.kind, status: j.status, log: j.log, error: j.error, queue: queue.findIndex((q) => q.job === j) + 1, result: j.result && { name: j.result.downloadName, size: j.result.size, warnings: j.result.warnings, stats: j.result.stats, changes: j.result.changes, url: `/d/${j.id}/${encodeURIComponent(j.result.downloadName)}` } }; },
    /** Cancel a queued or running job (kills its process). */
    cancel(id) {
      const j = jobs.get(id); if (!j) return false;
      const qi = queue.findIndex((q) => q.job === j);
      if (qi >= 0) { queue.splice(qi, 1); j.status = 'error'; j.error = 'Cancelled'; j.log.push('Cancelled'); }
      else if (j.status === 'running') j.ac.abort();
      return true;
    },
    cancelAll() { for (const j of jobs.values()) if (j.status === 'queued' || j.status === 'running') this.cancel(j.id); },
    remove(id) { const j = jobs.get(id); if (j) { rmSync(j.dir, { recursive: true, force: true }); jobs.delete(id); } },
  };
}
