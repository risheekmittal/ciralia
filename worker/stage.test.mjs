import test from 'node:test';
import assert from 'node:assert/strict';
import { sanitizeCss, scopeCss, pickNumber, choosePatch, stagePick, stageDeployPatch, stageRollback,
         loadState, STATE_KEY, blankState, handlePatchJs, saidHindiYes, deviceSplit, parseOptions,
         stageCompare, CLARITY_DAILY_KEY, siteFromUrl, handleStage } from './stage.js';

function mkDeps() {
  const kv = { 'pad:sites': { switchwithai: { domain: 'switchwithai.com', repo: 'o/fe', branch: 'pad-test' } } };
  return { kv,
    kvGet: async (_e, k) => (k in kv ? JSON.parse(JSON.stringify(kv[k])) : null),
    kvSet: async (_e, k, v) => { kv[k] = JSON.parse(JSON.stringify(v)); },
    findSite: () => null,
    recordDeploy: async () => {}, json: (_e, o, st = 200) => new Response(JSON.stringify(o), { status: st }) };
}
const ENV = { GITHUB_TOKEN: 't' };

test('CSS from a voice command can never carry script or foreign urls', () => {
  assert.equal(sanitizeCss('h1{color:red}</style><script>alert(1)</script>'), '');
  assert.equal(sanitizeCss('a{background:url(javascript:alert(1))}'), '');
  assert.match(sanitizeCss('@import url("https://fonts.googleapis.com/css2?family=Inter&display=swap"); h1{font-family:Inter}'), /fonts\.googleapis/);
  assert.match(sanitizeCss('h1{background:url(https://evil.example/x.png)}'), /background:none/);
  assert.equal(scopeCss('#hero h1', 'font-weight:700'), '#hero h1 { font-weight:700 }');
  // Google Fonts urls carry ';' inside the quotes — the url must survive whole.
  const f = sanitizeCss('@import url("https://fonts.googleapis.com/css2?family=Merriweather:wght@400;700&display=swap"); h1{font-family:Merriweather !important}');
  assert.match(f, /^@import url\("https:\/\/fonts\.googleapis\.com\/css2\?family=Merriweather:wght@400;700&display=swap"\);/);
  assert.doesNotMatch(f, /700&display=swap'\)/);
});

test('choosing an option by voice, in English or Hindi', () => {
  assert.equal(pickNumber('the second one', 3), 2);
  assert.equal(pickNumber('doosra wala', 3), 2);
  assert.equal(pickNumber('pehla kar do', 3), 1);
  assert.equal(pickNumber('teesra theek hai', 3), 3);
  assert.equal(pickNumber('the last one', 3), 3);
  assert.equal(pickNumber('first or second, not sure', 3), null);
  assert.equal(pickNumber('the fourth', 3), null);
  // What Gemini Live's transcription actually returns for spoken Hinglish:
  assert.equal(pickNumber('दूसरा वाला', 3), 2);
  assert.equal(pickNumber('पहला वाला', 3), 1);
  assert.equal(pickNumber('तीसरी', 3), 3);
  assert.equal(pickNumber('आखिरी वाला', 3), 3);
  assert.equal(pickNumber('पहला या दूसरा', 3), null);
});

test('rollback finds the change the wearer means', () => {
  const t0 = '2026-12-05T10:00:00Z', t1 = '2026-12-05T10:05:00Z';
  const font = { id: 'p1', label: 'Inter heading font', words: ['inter', 'heading', 'font'], live_at: t0 };
  const cta = { id: 'p2', label: 'Bolder CTA button', words: ['bolder', 'cta', 'button'], live_at: t1 };
  assert.equal(choosePatch([font, cta], 'rehne do the font one').patch.id, 'p1');
  assert.equal(choosePatch([font, cta], 'rehne do, mujhe pasand nahi aaya').patch.id, 'p2');   // newest, minutes apart
  const near = { ...font, live_at: '2026-12-05T10:04:30Z' };
  const r = choosePatch([near, cta], 'roll it back');
  assert.equal(r.patch, null);
  assert.equal(r.candidates.length, 2);                                                       // asks which
});

test('pick → preview only for the presenter → deploy: live for everyone + PR → rehne do: gone + PR closed', async () => {
  const deps = mkDeps();
  const s = blankState();
  s.options = { site: 'switchwithai', page_url: 'https://www.switchwithai.com/', selector: '#hero h1',
    target_text: 'Tailor your resume', request: 'better font',
    options: [{ n: 1, label: 'Inter bold', css: '#hero h1 { font-weight:700 }' },
              { n: 2, label: 'Fraunces serif', css: '#hero h1 { font-family:serif }' }] };
  deps.kv[STATE_KEY] = s;
  const calls = [];
  globalThis.fetch = async (url, init = {}) => {
    calls.push([init.method || 'GET', String(url)]);
    const u = String(url);
    if (u.endsWith('/repos/o/fe')) return new Response(JSON.stringify({ default_branch: 'main' }));
    if (u.endsWith('/git/ref/heads/main')) return new Response(JSON.stringify({ object: { sha: 'abc' } }));
    if (u.includes('/contents/') && (init.method || 'GET') === 'GET') return new Response('{}', { status: 404 });
    if (u.endsWith('/pulls/42') && (init.method || 'GET') === 'GET') return new Response(JSON.stringify({ merged: false }));
    if (u.endsWith('/pulls') && init.method === 'POST') return new Response(JSON.stringify({ number: 42, html_url: 'u/42' }), { status: 201 });
    return new Response('{}', { status: 201 });
  };
  const pick = await stagePick(ENV, deps, { args: { choice: 'doosra wala' } }, { heard: 'doosra wala' });
  assert.ok(pick.ok);
  let st = await loadState(ENV, deps);
  assert.equal(st.patches[0].status, 'preview');
  const pub = await (await handlePatchJs(null, ENV, new URL('https://ciralia.com/api/patch.js?css=1&site=switchwithai'), deps)).text();
  assert.equal(pub, '');                                                                       // visitors see nothing yet
  const pre = await (await handlePatchJs(null, ENV, new URL('https://ciralia.com/api/patch.js?css=1&site=switchwithai&presenter=1'), deps)).text();
  assert.match(pre, /font-family:serif/);
  assert.deepEqual(st.cmds.slice(-2).map(c => c.cmd), ['back_to_split', 'mobile_preview']);

  const dep = await stageDeployPatch(ENV, deps, { args: { stage_patch: pick.patch_id } }, { heard: 'deploy kar do' });
  assert.match(dep.speak, /live now, and the PR .* open — number 42/);
  const live = await (await handlePatchJs(null, ENV, new URL('https://ciralia.com/api/patch.js?css=1&site=switchwithai'), deps)).text();
  assert.match(live, /font-family:serif/);
  assert.ok(calls.some(([m, u]) => m === 'PUT' && u.includes('src/styles/ciralia-patches.css')));

  const rb = await stageRollback(ENV, deps, { args: {} }, { heard: 'rehne do, mujhe pasand nahi aaya' });
  assert.match(rb.speak, /gone from the live site, and PR 42 is closed/);
  const after = await (await handlePatchJs(null, ENV, new URL('https://ciralia.com/api/patch.js?css=1&site=switchwithai'), deps)).text();
  assert.equal(after, '');
  assert.ok(calls.some(([m, u]) => m === 'PATCH' && u.endsWith('/pulls/42')));
  st = await loadState(ENV, deps);
  assert.deepEqual(st.events.map(e => e.step).filter(x => ['Preview', 'Live', 'PR open', 'Rolled back', 'PR closed'].includes(x)),
    ['Preview', 'Live', 'PR open', 'Rolled back', 'PR closed']);
});

test('no preview waiting: deploy and rollback fall through to the normal paths', async () => {
  const deps = mkDeps();
  assert.equal(await stageDeployPatch(ENV, deps, { args: {} }, {}), null);
  assert.equal(await stageRollback(ENV, deps, { args: {} }, {}), null);
});


test('"rehne do" when everything from today is already off never reaches the repo rollback', async () => {
  const deps = mkDeps();
  deps.kv[STATE_KEY] = { ...blankState(), patches: [{ id: 'p1', site: 'switchwithai', status: 'rolled_back',
    rolled_back_at: new Date().toISOString(), ts: new Date().toISOString() }] };
  const r = await stageRollback(ENV, deps, { args: {} }, { heard: 'rehne do' });
  assert.ok(r && /Nothing from today is live/.test(r.speak));
});

test('the video\'s veto: pick → "ruko" takes the preview off → the same options re-pick → deploy', async () => {
  const deps = mkDeps();
  const s = blankState();
  s.options = { site: 'switchwithai', page_url: 'https://www.switchwithai.com/', selector: '#hero h1',
    target_text: 'Tailor your resume', request: 'better font',
    options: [{ n: 1, label: 'Inter bold', css: '#hero h1 { font-weight:700 }' },
              { n: 2, label: 'Fraunces serif', css: '#hero h1 { font-family:serif }' }] };
  deps.kv[STATE_KEY] = s;
  globalThis.fetch = async (url, init = {}) => {
    const u = String(url);
    if (u.endsWith('/repos/o/fe')) return new Response(JSON.stringify({ default_branch: 'main' }));
    if (u.endsWith('/git/ref/heads/main')) return new Response(JSON.stringify({ object: { sha: 'abc' } }));
    if (u.includes('/contents/') && (init.method || 'GET') === 'GET') return new Response('{}', { status: 404 });
    if (u.endsWith('/pulls') && init.method === 'POST') return new Response(JSON.stringify({ number: 7, html_url: 'u/7' }), { status: 201 });
    return new Response('{}', { status: 201 });
  };
  const presenterCss = async () => (await handlePatchJs(null, ENV,
    new URL('https://ciralia.com/api/patch.js?css=1&site=switchwithai&presenter=1'), deps)).text();

  const first = await stagePick(ENV, deps, { args: {} }, { heard: 'doosra wala' });
  assert.ok(first.ok);
  assert.match(await presenterCss(), /font-family:serif/);

  // worker.js sends "ruko" (a cancel while the pick's confirm window is open) to stageRollback.
  const ruko = await stageRollback(ENV, deps, { intent: 'rollback', args: {} }, { heard: 'रुको अभी नहीं' });
  assert.ok(ruko && ruko.ok);
  assert.equal(await presenterCss(), '');                                  // the preview is gone
  let st = await loadState(ENV, deps);
  assert.ok(st.options && st.options.options.length === 2);               // the options are still there

  const again = await stagePick(ENV, deps, { args: {} }, { heard: 'doosra wala' });
  assert.ok(again.ok);
  assert.notEqual(again.patch_id, first.patch_id);
  assert.match(await presenterCss(), /font-family:serif/);

  const dep = await stageDeployPatch(ENV, deps, { args: { stage_patch: again.patch_id } }, { heard: 'deploy kar do' });
  assert.match(dep.speak, /number 7/);
  // The overlay shows what was understood, never the raw transcript.
  const said = (await loadState(ENV, deps)).events.filter(e => e.kind === 'heard').map(e => `${e.step}: ${e.text}`);
  assert.deepEqual(said, ['Understood: Option 2: Fraunces serif', 'Understood: Stop, not now',
    'Understood: Option 2: Fraunces serif', 'Confirmed: Deploy it']);
  st = await loadState(ENV, deps);
  assert.deepEqual(st.patches.map(p => p.status), ['rolled_back', 'live']);
});

test('a Hindi yes is recognised, so it gets the "exact words" refusal; a no is not a yes', () => {
  for (const t of ['haan', 'Haan ji', 'theek hai', 'हाँ', 'हां ठीक है', 'chalo']) assert.ok(saidHindiYes(t), t);
  for (const t of ['nahi', 'ruko', 'deploy kar do', 'doosra wala', 'rehne do', 'mat karo', 'hata do']) assert.ok(!saidHindiYes(t), t);
});

test('the device line comes only from real Clarity sessions, never from too little data', () => {
  const day = (m, pc) => ({ channels: { 'PaidSearch · Mobile': { totalSessionCount: m }, 'PaidSearch · PC': { totalSessionCount: pc },
    'Other · Other': { totalSessionCount: 99 } } });
  const half = deviceSplit({ '2026-12-03': day(30, 30), '2026-12-04': day(35, 34) });
  assert.equal(half.mobile_pct, 50);
  assert.equal(half.sessions, 129);                                         // "Other" devices are left out
  assert.match(half.text, /About half your visitors are on phones — 50% of 129 sessions over the last 2 days \(Microsoft Clarity\)/);
  assert.match(deviceSplit({ d: day(80, 20) }).spoken, /^Most of your visitors are on phones/);
  assert.equal(deviceSplit({ d: day(10, 5) }), null);                       // 15 sessions: say nothing
  assert.equal(deviceSplit({}), null);
});

test('options parse from text or an already-parsed object; junk gives none', () => {
  const css = 'font-family: Newsreader, serif !important';
  assert.equal(parseOptions('Sure! {"options":[{"label":"Newsreader serif","why":"w","css":"' + css + '"}]}', 'h1')[0].label, 'Newsreader serif');
  assert.equal(parseOptions({ options: [{ label: 'Inter, bolder', css }] }, 'h1').length, 1);
  assert.deepEqual(parseOptions('{"options":[{"label":"cut off', 'h1'), []);
  assert.deepEqual(parseOptions(null, 'h1'), []);
});

test('compare retries once when the model\'s first answer is unusable, and states the device split', async () => {
  const deps = mkDeps();
  deps.kv[CLARITY_DAILY_KEY] = { '2026-12-04': { channels: { 'X · Mobile': { totalSessionCount: 40 }, 'X · PC': { totalSessionCount: 40 } } } };
  const answers = ['{"options":[{"label":"cut', '{"options":[{"label":"Newsreader serif","why":"w","css":"font-family:Newsreader !important"},{"label":"Inter, bolder","why":"w","css":"font-weight:700 !important"}]}'];
  const prompts = [];
  deps.callModel = async (_e, parts) => { prompts.push(parts[0].text); return answers.shift(); };
  const env = { ...ENV, BROWSER: null };
  const r = await stageCompare(env, deps, { args: { request: 'find a better font' } },
    { heard: 'find a better font', browser: { url: 'https://www.switchwithai.com/', pointer: { selector: 'h1', text: 'Your resume.' } } });
  assert.equal(prompts.length, 2);
  assert.match(prompts[0], /50% on phones/);
  assert.ok(r.ok);
  assert.match(r.speak, /1, Newsreader serif; 2, Inter, bolder\. About half your visitors are on phones/);
  const st = await loadState(env, deps);
  assert.match(st.options.data_note, /Microsoft Clarity/);
});

test('any registered site: the page decides the site, and its own patch file gets the PR', async () => {
  const deps = mkDeps();
  deps.kv['pad:sites'].rishh = { domain: 'rishh.com', repo: 'o/rishh', branch: 'main', patch_file: 'css/ciralia-patches.css' };
  assert.equal((await siteFromUrl(ENV, deps, 'https://www.rishh.com/about')).key, 'rishh');
  assert.equal((await siteFromUrl(ENV, deps, 'https://switchwithai.com/')).key, 'switchwithai');
  assert.equal(await siteFromUrl(ENV, deps, 'https://example.org/'), null);
  assert.equal(await siteFromUrl(ENV, deps, ''), undefined);

  const s = blankState();
  s.options = { site: 'rishh', page_url: 'https://rishh.com/', selector: 'h1', target_text: 'Rishh', request: 'font',
    options: [{ n: 1, label: 'Serif', css: 'h1 { font-family:serif }' }] };
  deps.kv[STATE_KEY] = s;
  const calls = [];
  globalThis.fetch = async (url, init = {}) => {
    calls.push([init.method || 'GET', String(url)]);
    const u = String(url);
    if (u.endsWith('/repos/o/rishh')) return new Response(JSON.stringify({ default_branch: 'main' }));
    if (u.endsWith('/git/ref/heads/main')) return new Response(JSON.stringify({ object: { sha: 'abc' } }));
    if (u.includes('/contents/') && (init.method || 'GET') === 'GET') return new Response('{}', { status: 404 });
    if (u.endsWith('/pulls') && init.method === 'POST') return new Response(JSON.stringify({ number: 7, html_url: 'u/7' }), { status: 201 });
    return new Response('{}', { status: 201 });
  };
  const pick = await stagePick(ENV, deps, { args: { choice: 'pehla' } }, { heard: 'pehla' });
  await stageDeployPatch(ENV, deps, { args: { stage_patch: pick.patch_id } }, { heard: 'deploy it' });
  assert.ok(calls.some(([m, u]) => m === 'PUT' && u.includes('/repos/o/rishh/contents/css/ciralia-patches.css')));
  const pr = calls.find(([m, u]) => m === 'POST' && u.endsWith('/pulls'));
  assert.ok(pr);
  const live = await (await handlePatchJs(null, ENV, new URL('https://ciralia.com/api/patch.js?css=1&site=rishh'), deps)).text();
  assert.match(live, /font-family:serif/);
  const other = await (await handlePatchJs(null, ENV, new URL('https://ciralia.com/api/patch.js?css=1&site=switchwithai'), deps)).text();
  assert.equal(other, '');                                                   // one site's change never shows on another
});

test('pointing at a site that is not connected is refused, never filed under another site', async () => {
  const deps = mkDeps();
  deps.kv[STATE_KEY] = blankState();
  const r = await stageCompare(ENV, deps, { args: {} },
    { heard: 'better font', browser: { url: 'https://example.org/', pointer: { selector: 'h1', text: 'Hi' } } });
  assert.equal(r.ok, false);
  assert.match(r.speak, /example\.org isn't connected/);
});

test('"isko" needs a fresh cursor: a report minutes old is refused, and steps name their source', async () => {
  const deps = mkDeps();
  deps.kv[STATE_KEY] = blankState();
  deps.callModel = async () => '{"options":[{"label":"Newsreader serif","why":"w","css":"font-family:Newsreader !important"}]}';
  const ptr = { selector: 'h1', text: 'Your resume.' };
  const stale = await stageCompare({ ...ENV, BROWSER: null }, deps, { args: { request: 'better font' } },
    { heard: 'isko dekho', browser: { url: 'https://www.switchwithai.com/', pointer: ptr, pointer_age_s: 1200 } });
  assert.equal(stale.ok, false);
  assert.match(stale.speak, /Point at it again/);
  assert.match((await loadState(ENV, deps)).events.at(-1).text, /20 min ago/);
  const fresh = await stageCompare({ ...ENV, BROWSER: null }, deps, { args: { request: 'better font' } },
    { heard: 'isko dekho', browser: { url: 'https://www.switchwithai.com/', pointer: ptr, pointer_age_s: 8 } });
  assert.ok(fresh.ok);
  const ev = (await loadState(ENV, deps)).events;
  const src = Object.fromEntries(ev.filter(e => e.src).map(e => [e.step, e.src]));
  assert.equal(src['Target locked'], 'Chrome extension');
  assert.equal(src['Asking Gemini'], 'Gemini on Vertex AI');
  assert.ok(ev.some(e => e.step === 'Rendering' && e.kind === 'work'));
});

test('a pick also opens the phone-width preview; the overlay knows whether the mic is really on', async () => {
  const deps = mkDeps();
  const s = blankState();
  s.options = { site: 'switchwithai', page_url: 'https://www.switchwithai.com/', selector: 'h1', target_text: 'T', request: 'font',
    options: [{ n: 1, label: 'Serif', css: 'h1 { font-family:serif }' }] };
  deps.kv[STATE_KEY] = s;
  await stagePick(ENV, deps, { args: { choice: 1 } }, { heard: 'pehla' });
  let st = await loadState(ENV, deps);
  const cmd = st.cmds.find(c => c.cmd === 'mobile_preview');
  assert.equal(cmd.args.site_url, 'https://switchwithai.com/?ciralia_presenter=1');
  assert.ok(st.events.some(e => e.step === 'Mobile view'));

  const call = async (sub, method = 'GET', body) => {
    const url = new URL(`https://ciralia.com/api/stage/${sub}`);
    const r = await handleStage(new Request(url, { method, body: body ? JSON.stringify(body) : undefined }), ENV, url, sub, deps);
    return r.json();
  };
  assert.equal((await call('state')).presence, null);                         // never told: not listening
  await call('presence', 'POST', { listening: true });
  assert.equal((await call('state')).presence.listening, true);
  await call('reset', 'POST');
  assert.equal((await call('state')).presence.listening, true);               // a stage reset is not the mic
  await call('presence', 'POST', { listening: false });
  assert.equal((await call('state')).presence.listening, false);
});
