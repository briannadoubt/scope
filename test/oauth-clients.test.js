import test from 'node:test';
import assert from 'node:assert/strict';
import { cleanName, createClientDirectory, isAllowedRedirect, isClientUrl, isPublicAddress, redirectMatches } from '../src/auth_hosted/oauth-clients.js';

test('only public addresses may be fetched', () => {
  for (const address of ['8.8.8.8', '1.1.1.1', '2606:4700::1111']) assert.equal(isPublicAddress(address), true, address);
  for (const address of [
    '127.0.0.1', '10.1.2.3', '172.16.0.1', '192.168.1.1', '169.254.169.254', '100.64.0.1', '0.0.0.0', '224.0.0.1', '255.255.255.255',
    '::1', '::', 'fe80::1', 'fdaa::1', '::ffff:127.0.0.1', '::ffff:10.0.0.1', '64:ff9b::a00:1', '2002:7f00:1::', '2001:db8::1', 'nonsense',
  ]) assert.equal(isPublicAddress(address), false, address);
});

test('the real fetch refuses private targets, including by name', async () => {
  const find = createClientDirectory({ pool: null });
  await assert.rejects(find('https://127.0.0.1/client.json'), /not public/);
  await assert.rejects(find('https://[::1]/client.json'), /not public/);
  await assert.rejects(find('https://localhost/client.json'), /not public/);
});

test('client addresses follow the metadata document rules', () => {
  assert.equal(isClientUrl('https://app.example.com/client.json'), true);
  for (const id of ['http://a.example/c', 'https://a.example', 'https://a.example/', 'https://u:p@a.example/c', 'https://a.example/c#x', 'https://a.example/x/../c', 'client_1']) {
    assert.equal(isClientUrl(id), false, id);
  }
});

test('return addresses must be registered, and only local ones may change port', () => {
  for (const uri of ['javascript:alert(1)', 'http://evil.example/cb', 'custom://cb', 'https://a.example/cb#x', 'https://u:p@a.example/', '', 5]) {
    assert.equal(isAllowedRedirect(uri), false, String(uri));
  }
  assert.equal(redirectMatches(['http://localhost/callback'], 'http://localhost:51234/callback'), true);
  assert.equal(redirectMatches(['http://localhost/callback'], 'http://127.0.0.1:51234/callback'), false);
  assert.equal(redirectMatches(['http://localhost/callback'], 'http://localhost:51234/other'), false);
  assert.equal(redirectMatches(['http://localhost/callback'], 'http://localhost.evil.example/callback'), false);
  assert.equal(redirectMatches(['https://a.example/cb'], 'https://a.example:8443/cb'), false);
  assert.equal(redirectMatches(['https://a.example/cb'], 'https://a.example/cb?x=1'), false);
});

test('documents are checked, cached, and never trusted on failure', async () => {
  const id = 'https://app.example.com/client.json';
  let doc = { client_id: id, client_name: 'Nice\u202e\nApp', redirect_uris: ['https://app.example.com/cb', 'http://evil.example/cb'] };
  let fetched = 0;
  let clock = 0;
  const find = createClientDirectory({ pool: null, fetchImpl: async () => { fetched += 1; return doc; }, now: () => clock });
  assert.deepEqual(await find(id), { id, name: 'Nice App', host: 'app.example.com', redirectUris: ['https://app.example.com/cb'] });
  await find(id);
  assert.equal(fetched, 1);
  clock = 11 * 60_000;
  doc = { ...doc, client_id: 'https://other.example/c' };
  await assert.rejects(find(id), /does not match/);
  doc = { client_id: id, redirect_uris: ['https://app.example.com/cb'], token_endpoint_auth_method: 'private_key_jwt' };
  await assert.rejects(find(id), /sign-in method/);
  assert.equal(cleanName('x'.repeat(200)).length, 80);
});
