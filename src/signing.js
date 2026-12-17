import { existsSync, mkdirSync, writeFileSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { randomBytes } from 'node:crypto';
import { run, have } from './tools.js';

/**
 * Signing key for rebuilt APKs. Use your own (JANM_KEYSTORE_B64 + JANM_KEYSTORE_PASS + JANM_KEY_ALIAS) to keep the
 * same signature across rebuilds/updates; otherwise a key is generated and kept in the data folder.
 */
export async function makeSigner(dataDir) {
  mkdirSync(dataDir, { recursive: true });
  let ks = join(dataDir, 'jan.jks'), pass, alias = process.env.JANM_KEY_ALIAS || 'jan';
  if (process.env.JANM_KEYSTORE_B64) {
    ks = join(dataDir, 'provided.jks');
    writeFileSync(ks, Buffer.from(process.env.JANM_KEYSTORE_B64, 'base64'));
    pass = process.env.JANM_KEYSTORE_PASS || '';
  } else {
    const pf = join(dataDir, 'jan.pass');
    if (existsSync(pf)) pass = readFileSync(pf, 'utf8');
    else { pass = randomBytes(12).toString('hex'); writeFileSync(pf, pass, { mode: 0o600 }); }
    if (!existsSync(ks)) {
      const r = await run('keytool', ['-genkeypair', '-keystore', ks, '-storepass', pass, '-keypass', pass, '-alias', alias, '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000', '-dname', 'CN=JAN Manager, O=Jan Tech, C=UG']);
      if (r.code !== 0) throw new Error('Could not create a signing key: ' + r.out.slice(0, 200));
    }
  }
  return async (input, output) => {
    if (!have('apksigner')) throw new Error('apksigner is not installed on this server');
    const r = await run('apksigner', ['sign', '--ks', ks, '--ks-pass', `pass:${pass}`, '--key-pass', `pass:${pass}`, '--ks-key-alias', alias, '--out', output, input], { timeoutMs: 120000 });
    if (r.code !== 0) throw new Error('Signing failed: ' + r.out.slice(0, 300));
    const v = await run('apksigner', ['verify', output]);
    if (v.code !== 0) throw new Error('Signed APK failed verification: ' + v.out.slice(0, 300));
  };
}
