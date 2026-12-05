import test from 'node:test';
import assert from 'node:assert/strict';
import { overflowKV, withOverflow, _resetOverflowFlag } from './kv_overflow.js';

/** KV that refuses writes once `limit` is set, like the free plan after 1,000 writes. */
function fakeKV() {
  const m = new Map(); let full = false;
  return { m, fill: () => { full = true; }, empty: () => { full = false; },
    async get(k, t) { const v = m.has(k) ? m.get(k) : null; return v != null && (t === 'json' || (t && t.type === 'json')) ? JSON.parse(v) : v; },
    async put(k, v) { if (full) throw new Error('KV put() limit exceeded for the day.'); m.set(k, v); },
    async delete(k) { if (full) throw new Error('KV delete() limit exceeded for the day.'); m.delete(k); },
    async list() { return { keys: [...m.keys()].map(name => ({ name })) }; } };
}
/** Just enough of D1 for the three statements kv_overflow.js uses. */
function fakeD1() {
  const rows = new Map();
  return { rows, prepare(sql) { return { bind(...a) { return {
    async first() {
      const now = Math.floor(Date.now() / 1000);
      if (sql.startsWith('SELECT 1')) return [...rows.values()].some(r => r.exp == null || r.exp > a[0]) ? { x: 1 } : null;
      const r = rows.get(a[0]); return r && (r.exp == null || r.exp > now) ? { value: r.value } : null;
    },
    async run() {
      if (sql.startsWith('INSERT')) rows.set(a[0], sql.includes('NULL') ? { value: null, exp: a[1] } : { value: a[1], exp: a[2] });
      if (sql.startsWith('DELETE')) rows.delete(a[0]);
    } }; } }; } };
}

test('a write the KV limit refuses lands in D1 and reads back; the caller never sees the error', async () => {
  _resetOverflowFlag();
  const kv = fakeKV(), db = fakeD1(), w = overflowKV(kv, db);
  await w.put('stage_state', JSON.stringify({ seq: 1 }));
  kv.fill();
  await w.put('stage_state', JSON.stringify({ seq: 2 }), { expirationTtl: 3600 });
  assert.deepEqual(await w.get('stage_state', 'json'), { seq: 2 });          // D1's newer copy wins
  assert.equal(kv.m.get('stage_state'), '{"seq":1}');                       // KV untouched
  assert.ok(db.rows.get('stage_state').exp > Date.now() / 1000);            // TTL carried over
});

test('once KV takes writes again, the D1 copy is dropped so it can never shadow a newer value', async () => {
  _resetOverflowFlag();
  const kv = fakeKV(), db = fakeD1(), w = overflowKV(kv, db);
  kv.fill(); await w.put('k', 'from-d1');
  kv.empty(); await w.put('k', 'from-kv');
  assert.equal(db.rows.has('k'), false);
  assert.equal(await w.get('k'), 'from-kv');
});

test('a delete refused by KV leaves a tombstone, so the old value does not come back', async () => {
  _resetOverflowFlag();
  const kv = fakeKV(), db = fakeD1(), w = overflowKV(kv, db);
  await w.put('pending', 'yes');
  kv.fill(); await w.delete('pending');
  assert.equal(await w.get('pending'), null);
});

test('other errors still throw; binary values are not rerouted; untouched keys read from KV', async () => {
  _resetOverflowFlag();
  const kv = fakeKV(), db = fakeD1(), w = overflowKV(kv, db);
  kv.put = async () => { throw new Error('network'); };
  await assert.rejects(w.put('x', 'y'), /network/);
  const kv2 = fakeKV(), w2 = overflowKV(kv2, db);
  await w2.put('plain', 'v'); kv2.fill();
  await assert.rejects(w2.put('bin', new Uint8Array([1])), /limit/);
  assert.equal(await w2.get('plain'), 'v');
});

test('withOverflow wraps only BRAND_BOT_KV, keeps every other binding, and needs D1 bound', () => {
  const env = { BRAND_BOT_KV: fakeKV(), KV_OVERFLOW: fakeD1(), GITHUB_TOKEN: 't', BROWSER: {} };
  const e = withOverflow(env);
  assert.equal(e.GITHUB_TOKEN, 't'); assert.equal(e.BROWSER, env.BROWSER);
  assert.notEqual(e.BRAND_BOT_KV, env.BRAND_BOT_KV);
  assert.equal(withOverflow(e), e);                                          // idempotent
  const noDb = { BRAND_BOT_KV: env.BRAND_BOT_KV };
  assert.equal(withOverflow(noDb), noDb);                                    // no D1: plain KV, as before
});
