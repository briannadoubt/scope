// Writes test/locked-sync/recovery/example.json from docs/your-devices.md, without using any app's code.
import crypto from 'node:crypto';
import { mkdirSync, writeFileSync } from 'node:fs';

const folder = new URL('../test/locked-sync/recovery/', import.meta.url);
const text = (value) => Buffer.from(`${value}\0`);
const sha256 = (...parts) => crypto.createHash('sha256').update(Buffer.concat(parts)).digest();
const secret = crypto.randomBytes(16);
const derive = (info, extra = Buffer.alloc(0)) => Buffer.from(crypto.hkdfSync('sha256', secret, Buffer.alloc(0), Buffer.concat([text(info), extra]), 32));

const bits = [...secret, ...sha256(text('scope recovery check v1'), secret)].map((byte) => byte.toString(2).padStart(8, '0')).join('').slice(0, 140);
const code = bits.match(/.{5}/g).map((five) => '0123456789ABCDEFGHJKMNPQRSTVWXYZ'[parseInt(five, 2)]).join('').match(/.{4}/g).join('-');

function privateKey(info) {
  for (let number = 0; ; number += 1) {
    const key = derive(info, Buffer.from([number]));
    const ecdh = crypto.createECDH('prime256v1');
    try { ecdh.setPrivateKey(key); return { key, publicKey: ecdh.getPublicKey() }; } catch { /* not a key */ }
  }
}
const [sign, seal] = [privateKey('scope recovery sign v1'), privateKey('scope recovery seal v1')];

const opened = { welcome: { board: 'ab'.repeat(32), key: 'cd'.repeat(16), sealed: 'c2VhbGVk' }, mailbox: { address: 'https://mailbox.example/mailbox', id: 'ef'.repeat(32) } };
const nonce = crypto.randomBytes(12);
const cipher = crypto.createCipheriv('aes-256-gcm', derive('scope recovery key v1'), nonce);
const sealed = Buffer.concat([cipher.update(JSON.stringify(opened).padEnd(2048)), cipher.final(), cipher.getAuthTag()]);
const base64 = (data) => data.toString('base64');

mkdirSync(folder, { recursive: true });
writeFileSync(new URL('example.json', folder), `${JSON.stringify({
  about: 'Made by scripts/make-recovery-example.mjs. See docs/your-devices.md. These keys are only for tests.',
  code,
  secret: base64(secret),
  sign: base64(sign.key),
  seal: base64(seal.key),
  device: sha256(text('scope device v1'), sign.publicKey, seal.publicKey).subarray(0, 16).toString('hex'),
  mailbox: derive('scope recovery mailbox v1').toString('hex'),
  packet: base64(Buffer.concat([nonce, sealed])),
  opened,
}, null, 2)}\n`);
