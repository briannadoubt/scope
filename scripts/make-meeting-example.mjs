// Writes test/locked-sync/meeting/example.json from docs/your-devices.md, without using any app's code.
import crypto from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';

const root = new URL('../', import.meta.url);
const pictures = readFileSync(new URL('App/Sources/Local/Meeting.swift', root), 'utf8')
  .match(/static let pictures = """\n([^"]+)"""/)[1].replaceAll('\\', ' ').trim().split(/\s+/);
const text = (value) => Buffer.from(`${value}\0`);
const hash = (...parts) => crypto.createHash('sha256').update(Buffer.concat(parts)).digest();
const hkdf = (key, salt, info, length) => Buffer.from(crypto.hkdfSync('sha256', key, salt, text(info), length));
const pair = () => { const ecdh = crypto.createECDH('prime256v1'); ecdh.generateKeys(); return ecdh; };
const [a, b] = [pair(), pair()];
const [secret, nonceA, nonceB] = [16, 16, 16].map((size) => crypto.randomBytes(size));
const [keyA, keyB] = [a, b].map((one) => one.getPublicKey(null, 'compressed'));

const place = hkdf(secret, Buffer.alloc(0), 'scope meeting v1', 64);
const soFar = hash(text('scope meeting so far v1'), keyA, keyB, nonceB, nonceA);
const made = hkdf(a.computeSecret(b.getPublicKey()), soFar, 'scope meeting keys v1', 69);
const base64 = (data) => data.toString('base64');
writeFileSync(new URL('test/locked-sync/meeting/example.json', root), `${JSON.stringify({
  about: 'Made by scripts/make-meeting-example.mjs. See docs/your-devices.md. These keys are only for tests.',
  code: `scope://add-device?r=share&s=${secret.toString('base64url')}&k=${keyA.toString('base64url')}`,
  secret: base64(secret),
  a: { privateKey: base64(Buffer.concat([Buffer.alloc(32 - a.getPrivateKey().length), a.getPrivateKey()])), key: base64(keyA), nonce: base64(nonceA) },
  b: { privateKey: base64(Buffer.concat([Buffer.alloc(32 - b.getPrivateKey().length), b.getPrivateKey()])), key: base64(keyB), nonce: base64(nonceB) },
  meeting: place.subarray(0, 32).toString('hex'),
  noteKey: base64(place.subarray(32)),
  commit: base64(hash(text('scope meeting promise v1'), keyB, nonceB)),
  fromA: base64(made.subarray(0, 32)),
  fromB: base64(made.subarray(32, 64)),
  emoji: [...made.subarray(64)].map((byte) => pictures[byte & 63]),
}, null, 2)}\n`);
