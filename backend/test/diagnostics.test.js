import { test, before } from 'node:test';
import assert from 'node:assert/strict';

import { initCrypto } from '../src/crypto.js';
import { createApp, createContext } from '../src/server.js';

before(() => initCrypto());

async function setup(t) {
  const ctx = await createContext({ now: () => 1_800_000_000_000 });
  const server = createApp(ctx).listen(0);
  t.after(() => server.close());
  return `http://127.0.0.1:${server.address().port}`;
}

const post = (url, body) =>
  fetch(`${url}/v1/debug/report`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) });

test('phone reports are kept per node and appended', async (t) => {
  const url = await setup(t);
  const base = { node_id: 'a1b2c3d4', role: 'RIDER', status: 'Searching', peers: ['e5f6a7b8 (STORE)'], packets: 2, stats: { received: 1 } };
  assert.equal((await post(url, { ...base, lines: [{ at: 1, text: 'Found e5f6a7b8' }] })).status, 200);
  assert.equal((await post(url, { ...base, lines: [{ at: 2, text: 'Connected to e5f6a7b8' }] })).status, 200);
  const { phones } = await (await fetch(`${url}/admin/api/debug`)).json();
  assert.equal(phones.length, 1);
  assert.equal(phones[0].role, 'RIDER');
  assert.deepEqual(phones[0].lines.map((l) => l.text), ['Found e5f6a7b8', 'Connected to e5f6a7b8']);
});

test('a report without a valid node_id is refused', async (t) => {
  const url = await setup(t);
  assert.equal((await post(url, { node_id: 'nope', lines: [] })).status, 400);
});
