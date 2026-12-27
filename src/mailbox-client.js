import crypto from 'node:crypto';

import { requestToSign } from './mailbox.js';

const BATCH_BYTES = 2 * 1024 * 1024;

export class MailboxError extends Error {
  constructor(code, status) { super(`Mailbox: ${code}`); Object.assign(this, { code, status }); }
}

/** Talks to one board's mailbox as one device. The format is in `docs/mailbox.md`. */
export class MailboxClient {
  /** `address` is where the mailbox service is, `id` 32 random bytes as hex. */
  constructor({ address, id, device, fetch: send = fetch }) {
    this.address = address.replace(/\/+$/, '');
    Object.assign(this, { id, device, send, clock: 0 });
  }

  static newId = () => crypto.randomBytes(32).toString('hex');

  async request(method, path, { body, again = true } = {}) {
    const url = new URL(`${this.address}/boxes/${this.id}${path}`);
    const text = body ? JSON.stringify(body) : '';
    const time = String(Date.now() + this.clock);
    const message = requestToSign({ host: url.host, time, method, path: url.pathname + url.search, body: text });
    const signature = crypto.sign('sha256', message, { key: this.device.signingKey, dsaEncoding: 'ieee-p1363' });
    const ask = () => this.send(url, {
      method, redirect: 'error', ...(text && { body: text }),
      headers: { authorization: `Scope-Device ${this.device.card.sign} ${time} ${signature.toString('base64')}` },
    });
    // The service may have closed the connection. Asking twice is safe, except to create one.
    const response = await ask().catch((error) => { if (method === 'PUT') throw error; return ask(); });
    const answer = await response.json().catch(() => ({}));
    if (response.ok) return answer;
    if (answer.error === 'wrong_clock' && again && Number.isSafeInteger(answer.time)) {
      this.clock = answer.time - Date.now();
      return this.request(method, path, { body, again: false });
    }
    throw new MailboxError(answer.error ?? 'unavailable', response.status);
  }

  create(keys) { return this.request('PUT', '', { body: { devices: keys } }); }
  delete() { return this.request('DELETE', ''); }
  setDevices({ add = [], remove = [] }) { return this.request('POST', '/devices', { body: { add, remove } }); }

  async put(packets) {
    for (let i = 0; i < packets.length;) {
      const batch = [];
      for (let size = 0; i < packets.length && (!batch.length || size + packets[i].length <= BATCH_BYTES); i += 1) {
        batch.push(packets[i].toString('base64'));
        size += packets[i].length;
      }
      await this.request('POST', '/packets', { body: { packets: batch } });
    }
  }

  /**
   * Packets after `after`, and where to continue. `made` says which filling of the mailbox
   * this is: if it changed, start over from 0 and send everything again.
   */
  async get(after = 0, { wait = false } = {}) {
    const packets = [];
    for (let next = after; ;) {
      const page = await this.request('GET', `/packets?after=${next}${wait && !packets.length ? '&wait=1' : ''}`);
      packets.push(...page.packets.map((packet) => Buffer.from(packet, 'base64')));
      next = page.next;
      if (!page.more) return { packets, next, made: page.made };
    }
  }
}
