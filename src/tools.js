import { spawn, spawnSync } from 'node:child_process';

/** Run a command; resolves {code, out}. Output is capped; the process is killed after timeoutMs. */
export function run(cmd, args, { cwd, input, timeoutMs = 120000, env, signal } = {}) {
  return new Promise((resolve) => {
    if (signal?.aborted) return resolve({ code: -3, out: 'Cancelled' });
    const p = spawn(cmd, args, { cwd, env: { ...process.env, ...env } });
    signal?.addEventListener('abort', () => p.kill('SIGKILL'), { once: true });
    let out = '', killed = false;
    const add = (d) => { if (out.length < 200_000) out += d; };
    p.stdout.on('data', add); p.stderr.on('data', add);
    const t = setTimeout(() => { killed = true; p.kill('SIGKILL'); }, timeoutMs);
    p.on('error', (e) => { clearTimeout(t); resolve({ code: -1, out: e.message }); });
    p.on('close', (code) => { clearTimeout(t); resolve({ code: signal?.aborted ? -3 : killed ? -2 : code, out }); });
    if (input !== undefined) p.stdin.end(input); else p.stdin.end();
  });
}

export function have(cmd) { return spawnSync('sh', ['-c', `command -v ${cmd}`]).status === 0; }

/** Reject zip entries that could escape the extraction folder (zip-slip), absolute paths or backslashes. */
export function safeEntryNames(names) {
  for (const n of names) {
    if (!n) continue;
    if (n.startsWith('/') || n.includes('\\') || n.split('/').includes('..') || n.includes('\0')) throw new Error(`Unsafe path in archive: ${n.slice(0, 80)}`);
  }
  return names;
}
