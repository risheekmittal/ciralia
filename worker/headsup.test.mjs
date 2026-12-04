import test from 'node:test';
import assert from 'node:assert/strict';
import { headsupTick, headsupText, headsupMatcher, minutesUntil } from './headsup.js';

const NOW = Date.parse('2026-12-06T05:00:00Z');                 // 10:30 IST
const at = mins => new Date(NOW + mins * 60e3).toISOString();

function mkDeps(events) {
  const kv = {}, sent = [], listed = [];
  return { kv, sent, listed,
    vertexSA: () => ({ client_email: 'sa@x', private_key: 'k' }),
    listEvents: async (_e, _sa, opts) => { listed.push(opts); return { events }; },
    kvGet: async (_e, k) => kv[k] ?? null,
    kvSet: async (_e, k, v) => { kv[k] = v; },
    send: async (_e, text) => { sent.push(text); } };
}
const ENV = { CIRALIA_CALENDAR_ID: 'me@example.com', TELEGRAM_CHAT_ID: '1' };

test('a "Client call" 10 minutes out gets one heads-up, and only one', async () => {
  const deps = mkDeps([{ id: 'e1', title: 'Client call — SwitchWithAI', start: at(10), meet: 'https://meet.google.com/abc-defg-hij' },
                       { id: 'e2', title: 'Gym', start: at(10) }]);
  const r1 = await headsupTick(ENV, deps, NOW);
  assert.deepEqual(r1.sent, ['e1']);
  assert.match(deps.sent[0], /<b>Client call — SwitchWithAI<\/b> in 10 minutes \(10:40 IST\)/);
  assert.match(deps.sent[0], /meet\.google\.com/);
  assert.ok(deps.listed[0].days * 1440 <= 25);                   // asks Calendar for the next ~20 minutes only
  const r2 = await headsupTick(ENV, deps, NOW + 5 * 60e3);        // next tick, 5 minutes to go
  assert.deepEqual(r2.sent, []);
  assert.equal(deps.sent.length, 1);
});

test('too early, already started, all-day, or a different title: no heads-up', async () => {
  const deps = mkDeps([{ id: 'a', title: 'Client call', start: at(40) },
                       { id: 'b', title: 'Client call', start: at(1) },
                       { id: 'c', title: 'Client call', start: '2026-12-06' },
                       { id: 'd', title: 'Call with a client-side dev', start: at(10) }]);
  const r = await headsupTick(ENV, deps, NOW);
  assert.deepEqual(r.sent, []);
  assert.equal(Object.keys(deps.kv).length, 0);                   // nothing due: no KV writes
});

test('the title match can be changed without a deploy, and a bad pattern falls back', () => {
  assert.ok(headsupMatcher({}).test('Client meeting'));
  assert.ok(headsupMatcher({ CIRALIA_HEADSUP_MATCH: 'demo|pitch' }).test('Pitch to judges'));
  assert.ok(headsupMatcher({ CIRALIA_HEADSUP_MATCH: '([' }).test('client call'));
});

test('calendar not set up or failing: says so, sends nothing', async () => {
  const deps = mkDeps([]);
  assert.ok((await headsupTick({}, deps, NOW)).skipped);
  deps.listEvents = async () => ({ _error: 'Calendar HTTP 403' });
  assert.equal((await headsupTick(ENV, deps, NOW)).error, 'Calendar HTTP 403');
  assert.equal(deps.sent.length, 0);
});

test('text: minutes rounded, HTML escaped, no Meet line without a link', () => {
  assert.equal(minutesUntil('2026-12-06', NOW), null);
  const t = headsupText({ title: 'Client call <Acme & co>', start: at(9.6) }, 9.6);
  assert.match(t, /Client call &lt;Acme &amp; co&gt;<\/b> in 10 minutes/);
  assert.doesNotMatch(t, /Meet:/);
});
