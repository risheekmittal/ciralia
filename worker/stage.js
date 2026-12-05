/**
 * stage.js — the live demo surface: voice → three-way split → competitor compare → pick →
 * instant live patch + permanent PR → spoken rollback.
 *
 * What it adds to what already exists:
 *
 *   LIVE PATCH   A design change is CSS, scoped to the selector the Chrome extension
 *                reported. "Preview" applies it only in the presenter's browser; "deploy it"
 *                makes it live for every visitor through /api/patch.js (a loader the site
 *                includes once), and in the same moment opens a PR that appends the SAME CSS
 *                to src/styles/ciralia-patches.css. What was approved on screen is
 *                byte-for-byte what the PR makes permanent. CSS only, sanitised: a voice
 *                command can never put script on a live site.
 *   ROLLBACK     "rehne do", "roll back", "undo the font one": finds WHICH live patch is
 *                meant (words in the request against each patch's label; the most recent
 *                when nothing else decides; a question when two are equally likely),
 *                removes it at once and closes its PR.
 *   DESKTOP      A queue of named commands the Mac agent pulls (no inbound port on the Mac):
 *                layout_split, open_fullscreen, back_to_split. Nothing else runs.
 *   EVENTS       What Ciralia is doing, step by step, for the overlay card and the feed pane.
 *
 * KV budget: the whole stage is ONE record (stage_state), written once per action, never per
 * poll. The free tier allows 1,000 writes a day across the account and the rest of Ciralia
 * uses most of them. Screenshots go in their own keys, written once.
 *
 * Dependencies are injected (worker.js imports this file): kvGet, kvSet, json, callModel,
 * findSite, recordDeploy.
 */
import { launch } from '@cloudflare/playwright';

export const STATE_KEY = 'stage_state';
const SHOT = name => `stage:shot:${name}`;
const VARIANTS_KEY = 'stage:variants';
const MAX_EVENTS = 60;
const PATCH_FILE = 'src/styles/ciralia-patches.css';   // per site: `patch_file` in Pad's registry
const DEFAULT_SITE = 'switchwithai';
const VIEWPORT = { width: 1440, height: 900 };
// How long the Chrome extension's last cursor report still counts as "this" (seconds).
const POINTER_FRESH_S = 180;

/* ───────────────────────────── state ───────────────────────────── */

export function blankState() {
  return { events: [], patches: [], cmds: [], options: null, seq: 0 };
}

export async function loadState(env, deps) {
  const s = await deps.kvGet(env, STATE_KEY);
  return s && typeof s === 'object' ? { ...blankState(), ...s } : blankState();
}

async function saveState(env, deps, s) {
  s.events = (s.events || []).slice(-MAX_EVENTS);
  s.cmds = (s.cmds || []).slice(-20);
  s.patches = (s.patches || []).slice(-30);
  await deps.kvSet(env, STATE_KEY, s, 86400 * 30);
}

/** Append a step (in memory). The caller saves once at the end of its action. */
/** `src` names where the step's information came from, shown on the overlay as a chip. */
/** The "Understood" step, also handed back to the worker (ctx.understood) for the app and the thread. */
function understood(s, ctx, text) {
  addEvent(s, 'Understood', text, 'heard', 'Gemini Live');
  if (ctx) ctx.understood = String(text || '').slice(0, 200);
}

export function addEvent(s, step, text, kind = 'step', src = null) {
  s.seq = (s.seq || 0) + 1;
  s.events.push({ n: s.seq, ts: new Date().toISOString(), step, text: String(text || '').slice(0, 300), kind,
    ...(src ? { src } : {}) });
}

function addCmd(s, cmd, args = {}) {
  s.seq = (s.seq || 0) + 1;
  s.cmds.push({ id: `c${s.seq}`, cmd, args, ts: new Date().toISOString() });
}

/** One-shot: record a single event and save (for callers outside a stage action). */
export async function stageEvent(env, deps, step, text, kind = 'step') {
  const s = await loadState(env, deps);
  addEvent(s, step, text, kind);
  await saveState(env, deps, s);
}

/* ───────────────────────────── CSS safety ───────────────────────────── */

const FONT_HOSTS = /^https:\/\/fonts\.(googleapis|gstatic)\.com\//;

/**
 * Only declarations and rules. No script, no HTML, no expressions, no foreign urls — the
 * one exception is an @import of Google Fonts, because "find me a better font" needs it.
 * Returns '' when nothing safe is left.
 */
export function sanitizeCss(css) {
  let t = String(css || '');
  // Markup, script URLs and old IE script hooks: refuse the whole thing rather than repair it.
  if (/<|javascript:|expression\s*\(|behavior\s*:|-moz-binding|@charset/i.test(t)) return '';
  // @import: Google Fonts only.
  // Quoted urls may contain ';' (Google Fonts: "wght@400;700"), so the quote ends the url, not ';'.
  t = t.replace(/@import\s+(?:url\(\s*(['"]?)([^'")]+)\1\s*\)|(['"])([^'"]+)\3)\s*;?/gi,
    (_m, _q1, u1, _q2, u2) => { const u = (u1 || u2 || '').trim(); return FONT_HOSTS.test(u) ? `@import url("${u}");` : ''; });
  // url(): Google Fonts only.
  t = t.replace(/url\(\s*['"]?([^'")]+)['"]?\s*\)/gi, (m, u) => (FONT_HOSTS.test(u) ? `url("${u}")` : 'none'));
  // Anything else starting with @ (other than @import kept above, @media, @font-face) goes.
  t = t.replace(/@(?!import|media|font-face|supports)[a-z-]+[^{;]*[{;]/gi, '');
  return t.trim().slice(0, 6000);
}

/** Scope a declaration block or rule set to the selector the pointer gave. */
export function scopeCss(selector, css) {
  const c = sanitizeCss(css);
  if (!c) return '';
  if (/{/.test(c)) return c;              // already rules
  return `${selector} { ${c} }`;           // bare declarations
}

/* ───────────────────────────── the public loader ───────────────────────────── */

/**
 * GET /api/patch.js?site=switchwithai — included once by the site. Public, cacheable for a
 * few seconds. Live patches for everyone; in presenter mode (localStorage flag, set by
 * visiting the site once with ?ciralia_presenter=1) it also shows the preview and polls, so
 * a change appears on the shared screen without a reload.
 */
export async function handlePatchJs(request, env, url, deps) {
  const site = String(url.searchParams.get('site') || '').toLowerCase();
  if (url.searchParams.get('css') === '1') {
    const s = await loadState(env, deps);
    const want = url.searchParams.get('presenter') === '1' ? ['live', 'preview'] : ['live'];
    const css = (s.patches || [])
      .filter(p => p.site === site && want.includes(p.status))
      .map(p => `/* ciralia ${p.id} · ${p.status} · ${String(p.label || '').replace(/\*\//g, '')} */\n${p.css}`)
      .join('\n');
    return new Response(css, { headers: { 'content-type': 'text/css; charset=utf-8',
      'cache-control': 'public, max-age=5', 'access-control-allow-origin': '*' } });
  }
  const origin = `${url.protocol}//${url.host}`;
  const js = `(function(){try{
var S=${JSON.stringify(site)},O=${JSON.stringify(origin)},q=new URLSearchParams(location.search);
if(q.get('ciralia_presenter')==='1')localStorage.setItem('ciralia_presenter','1');
if(q.get('ciralia_presenter')==='0')localStorage.removeItem('ciralia_presenter');
var P=localStorage.getItem('ciralia_presenter')==='1',el=document.getElementById('ciralia-live');
if(!el){el=document.createElement('style');el.id='ciralia-live';document.head.appendChild(el);}
function load(){fetch(O+'/api/patch.js?css=1&site='+S+(P?'&presenter=1':'')+'&t='+Date.now(),{cache:'no-store'})
.then(function(r){return r.ok?r.text():''}).then(function(t){if(el.textContent!==t)el.textContent=t;}).catch(function(){});}
load();if(P)setInterval(load,2500);}catch(e){}})();`;
  return new Response(js, { headers: { 'content-type': 'application/javascript; charset=utf-8',
    'cache-control': 'public, max-age=60', 'access-control-allow-origin': '*' } });
}

/* ───────────────────────────── sites ───────────────────────────── */

/** CIRALIA_SITES (a secret) first, then the registry Pad keeps in KV — where switchwithai lives. */
export async function resolveSite(env, deps, key) {
  const fromEnv = deps.findSite ? deps.findSite(env, key) : null;
  if (fromEnv) return fromEnv;
  const extra = (await deps.kvGet(env, 'pad:sites')) || {};
  const want = String(key || '').toLowerCase().replace(/^www\./, '').replace(/[^a-z0-9]/g, '');
  for (const [k, v] of Object.entries(extra)) {
    const kk = k.toLowerCase().replace(/[^a-z0-9]/g, '');
    const dd = String((v || {}).domain || '').toLowerCase().replace(/^www\./, '').replace(/[^a-z0-9]/g, '');
    if (kk === want || dd === want) return { key: k, ...v };
  }
  return null;
}

/**
 * The registered site a page belongs to, by host. This is what lets the stage work on any site
 * in Pad's registry: the cursor's page decides, not a default. undefined = no page to go by;
 * null = a page on a site that isn't registered.
 */
export async function siteFromUrl(env, deps, url) {
  if (!url) return undefined;
  let host = '';
  try { host = new URL(url).hostname.replace(/^www\./, ''); } catch { return undefined; }
  return host ? resolveSite(env, deps, host) : undefined;
}

/** Competitors for one site: captured per site; switchwithai's older capture still counts. */
export async function siteCompetitors(env, deps, key) {
  return (await deps.kvGet(env, `stage:competitors:${key}`)) ||
    (key === DEFAULT_SITE ? await deps.kvGet(env, 'stage:competitors') : null) || [];
}

/* ───────────────────────────── voice actions ───────────────────────────── */

/** "pull up the phone screen, the session feed and my website in a three-way split" */
export async function stageLayout(env, deps, plan, ctx) {
  const s = await loadState(env, deps);
  const asked = (plan.args || {}).site;
  const site = (asked && await resolveSite(env, deps, asked)) ||
    (await siteFromUrl(env, deps, ((ctx && ctx.browser) || {}).url)) ||
    await resolveSite(env, deps, DEFAULT_SITE);
  const siteUrl = site ? `https://${site.domain}/?ciralia_presenter=1` : 'https://www.switchwithai.com/?ciralia_presenter=1';
  // The overlay shows what Ciralia understood, never the raw transcript (that stays server-side
  // as user_said for the exact-words check).
  understood(s, ctx, 'Show the phone, this session and your website');
  addEvent(s, 'Arranging', 'Phone mirror · session feed · website, side by side');
  addCmd(s, 'layout_split', { site_url: siteUrl, site: site ? site.key : DEFAULT_SITE });
  await saveState(env, deps, s);
  return { intent: 'stage_layout', ok: true,
    speak: 'Setting up the phone screen, this session and your website side by side.' };
}

/**
 * "I don't like the font on this — find me a better one" / "check competitors and add what
 * this section is missing". Builds three options for the pointed element, renders each on
 * the real page, pairs them with the pre-captured competitors, and opens the compare screen.
 */
export async function stageCompare(env, deps, plan, ctx) {
  const a = plan.args || {};
  const s = await loadState(env, deps);
  const ptr = (ctx.browser || {}).pointer || null;
  const fromPage = await siteFromUrl(env, deps, (ctx.browser || {}).url);
  if (fromPage === null) {
    let host = ''; try { host = new URL(ctx.browser.url).hostname; } catch { /* checked above */ }
    addEvent(s, 'Not connected', `${host} isn't one of your sites in Pad yet`, 'warn');
    await saveState(env, deps, s);
    return { intent: 'stage_compare', ok: false,
      speak: `${host || 'This site'} isn't connected to me yet. Add it in Pad, then ask again.` };
  }
  const site = fromPage || await resolveSite(env, deps, a.site || DEFAULT_SITE);
  // "Isko" is the element the Chrome extension last reported under the cursor. One reported
  // long ago is not "this": the cursor has moved on, or the page is closed.
  const ptrAge = (ctx.browser || {}).pointer_age_s;
  if (ptr && ptr.selector && Number.isFinite(ptrAge) && ptrAge > POINTER_FRESH_S) {
    addEvent(s, 'Need a target', `The cursor was last on something ${Math.round(ptrAge / 60)} min ago — point at it again`, 'warn', 'Chrome extension');
    await saveState(env, deps, s);
    return { intent: 'stage_compare', ok: false,
      speak: "I'm not sure what you're pointing at now. Point at it again and ask me." };
  }
  if (!ptr || !ptr.selector) {
    addEvent(s, 'Need a target', 'No element under the cursor yet — point at it and ask again', 'warn', 'Chrome extension');
    await saveState(env, deps, s);
    return { intent: 'stage_compare', ok: false,
      speak: "I can't see what you're pointing at yet. Hover over the section and ask again." };
  }
  const pageUrl = (ctx.browser || {}).url || (site ? `https://${site.domain}/` : '');
  const request = String(a.request || a.instruction || ctx.heard || '').slice(0, 400);
  understood(s, ctx, request);
  addEvent(s, 'Target locked', `${(ptr.text || ptr.selector).slice(0, 80)}`, 'step', 'Chrome extension');
  const comps = await siteCompetitors(env, deps, site ? site.key : DEFAULT_SITE);
  addEvent(s, 'Competitors', comps.length
    ? `Using ${comps.map(c => c.name).join(' and ')} (captured ${ago(comps[0].captured_at)})`
    : 'No competitors captured yet — comparing against best practice only', comps.length ? 'step' : 'warn', 'Saved screenshots');
  const devices = deviceSplit((await deps.kvGet(env, CLARITY_DAILY_KEY).catch(() => null)) || {});
  if (devices) addEvent(s, 'Your visitors', devices.text, 'step', 'Microsoft Clarity');
  // The two slow steps get their own line, so the wait reads as work on screen.
  addEvent(s, 'Asking Gemini', 'Three options for this element, using the competitors and your visitors', 'work', 'Gemini on Vertex AI');
  await saveState(env, deps, s);

  const options = await proposeOptions(env, deps, { request, ptr, comps, devices });
  if (!options.length) {
    const s2 = await loadState(env, deps);
    addEvent(s2, 'No options', 'The model gave nothing usable — nothing changed', 'warn');
    await saveState(env, deps, s2);
    return { intent: 'stage_compare', ok: false, speak: "I couldn't come up with options I'd stand behind. Want me to try again?" };
  }
  const sr = await loadState(env, deps);
  addEvent(sr, 'Rendering', `${options.map(o => o.label).join(', ')}, each on your real page, on phone and desktop`, 'work', 'Cloudflare browser');
  await saveState(env, deps, sr);
  let shots = {}, mobile = {};
  try { ({ desktop: shots, mobile } = await renderVariants(env, pageUrl, ptr.selector, options)); }
  catch (e) { console.log('stage render failed', String(e).slice(0, 200)); }
  await deps.kvSet(env, VARIANTS_KEY, { shots, mobile, at: new Date().toISOString() }, 86400 * 2);

  const s3 = await loadState(env, deps);
  s3.options = {
    id: `o${(s3.seq || 0) + 1}`, site: site ? site.key : DEFAULT_SITE, page_url: pageUrl,
    selector: ptr.selector, target_text: String(ptr.text || '').slice(0, 120), request,
    options: options.map((o, i) => ({ n: i + 1, label: o.label, why: o.why, css: o.css, rendered: !!shots[i + 1], phone: !!mobile[i + 1] })),
    competitors: comps.map(c => ({ name: c.name, url: c.url })),
    data_note: devices ? devices.text : null,
    at: new Date().toISOString(),
  };
  addEvent(s3, 'Options ready', options.map((o, i) => `${i + 1}. ${o.label}`).join('  ·  '), 'done', 'Gemini');
  addCmd(s3, 'open_fullscreen', { path: '/api/stage/compare' });
  await saveState(env, deps, s3);
  return { intent: 'stage_compare', ok: true,
    speak: `I've put your section next to ${comps.length ? comps.map(c => c.name).join(' and ') : 'the best options'}. ` +
      `${options.length} options: ${options.map((o, i) => `${i + 1}, ${o.label}`).join('; ')}. ` +
      `${devices ? devices.spoken + ' ' : ''}Which one?` };
}

/**
 * The phone/desktop split of the site's real visitors, from the daily Clarity snapshots
 * (clarity.js stores them under `clarity_daily`, one per IST day). Null when there are too few
 * sessions to say anything: an option's reason must never rest on a number we made up.
 */
export const CLARITY_DAILY_KEY = 'clarity_daily';
export function deviceSplit(hist, days = 7) {
  const dates = Object.keys(hist || {}).sort().slice(-days);
  let mobile = 0, total = 0;
  for (const d of dates) {
    for (const [key, row] of Object.entries((hist[d] || {}).channels || {})) {
      const device = String(key.split(' · ')[1] || '').toLowerCase();
      const n = Number((row || {}).totalSessionCount) || 0;
      if (!n || device === 'other' || !device) continue;
      total += n;
      if (device === 'mobile' || device === 'tablet') mobile += n;
    }
  }
  if (total < 30) return null;
  const pct = Math.round((mobile / total) * 100);
  const lead = pct >= 60 ? 'Most of your visitors are on phones'
    : pct >= 40 ? 'About half your visitors are on phones'
    : `${pct}% of your visitors are on phones`;
  return { mobile_pct: pct, sessions: total, days: dates.length,
    text: `${lead} — ${pct}% of ${total} sessions over the last ${dates.length} days (Microsoft Clarity), so every option has to read well on a small screen.`,
    spoken: `${lead}, so I kept all three readable on a small screen.` };
}

async function proposeOptions(env, deps, { request, ptr, comps, devices }) {
  const prompt = `You are improving one section of a live website. The owner said: "${request}".
The element (CSS selector ${ptr.selector}) currently reads: "${String(ptr.text || '').slice(0, 300)}".
Its markup: ${String(ptr.outer_html || '').slice(0, 1200)}
Competitors for reference: ${comps.map(c => `${c.name} (${c.notes || c.url})`).join('; ') || 'none'}.
${devices ? `Real visitors: ${devices.mobile_pct}% on phones over the last ${devices.days} days.` : ''}

Give exactly 3 distinct options as JSON: {"options":[{"label":"…","why":"one sentence a judge would accept","css":"CSS"}]}
"label" is spoken aloud by a voice assistant: name the thing itself in 2-4 plain words, e.g.
"Newsreader serif" or "Inter, bolder". For a font, the label starts with the font's name. No adjectives like luxury or premium.
Rules for "css": rules or bare declarations that change ONLY this element and its children,
written against the selector above. CSS only. For fonts you may start with
@import url("https://fonts.googleapis.com/css2?family=...&display=swap"); No other urls.
Put !important on every declaration: the site's own stylesheet must not win over the option.
When the owner asks about the font, change only font-family, font-weight, font-style and letter-spacing:
never size, line-height, margins or layout. Keep text, layout direction and brand colour unless
the owner asked otherwise. Readable on phones.`;
  // One retry: a single empty or cut-off answer must not end the take on camera.
  for (let attempt = 1; attempt <= 2; attempt++) {
    const raw = await deps.callModel(env, [{ text: prompt }], { maxTokens: 2500, temperature: 0.5 });
    const options = parseOptions(raw, ptr.selector);
    if (options.length) return options;
    console.log(`stage options unusable (attempt ${attempt}): ${String(typeof raw === 'string' ? raw : JSON.stringify(raw)).slice(0, 200)}`);
  }
  return [];
}

export function parseOptions(raw, selector) {
  try {
    const j = raw && typeof raw === 'object' ? raw : (() => {
      const txt = String(raw || '');
      return JSON.parse(txt.slice(txt.search(/[{[]/), txt.lastIndexOf('}') + 1));
    })();
    return (j.options || [])
      .map(o => ({ label: String(o.label || '').slice(0, 40), why: String(o.why || '').slice(0, 200),
                   css: scopeCss(selector, o.css) }))
      .filter(o => o.label && o.css)
      .slice(0, 3);
  } catch { return []; }
}

/**
 * The real page with each option applied, cropped to the element, at desktop width (1440) and at
 * phone width (390, an iPhone-sized viewport). One browser, two pages. Returns
 * { desktop: {n: b64}, mobile: {n: b64} }; a viewport that fails to render is simply absent.
 */
const PHONE = { viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true,
  userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1' };
async function renderVariants(env, pageUrl, selector, options) {
  const browser = await launch(env.BROWSER);
  const out = { desktop: {}, mobile: {} };
  const shoot = async (page, key) => {
    // The load event plus a short settle, not 'networkidle': analytics can keep the network busy
    // for the whole 25 s timeout, and the phone gives up on a compare that runs past its limit.
    await page.goto(pageUrl, { waitUntil: 'load', timeout: 20000 }).catch(() => {});
    await page.waitForTimeout(1200);
    for (let i = 0; i < options.length; i++) {
      await page.evaluate(css => {
        let el = document.getElementById('ciralia-variant');
        if (!el) { el = document.createElement('style'); el.id = 'ciralia-variant'; document.head.appendChild(el); }
        el.textContent = css;
      }, options[i].css);
      await page.waitForTimeout(700);
      const node = await page.$(selector);
      if (!node) continue;
      await node.scrollIntoViewIfNeeded().catch(() => {});
      const buf = await node.screenshot({ type: 'jpeg', quality: 74 }).catch(() => null);
      if (buf) out[key][i + 1] = b64(buf);
    }
  };
  try {
    // Desktop and phone at the same time: two pages in one browser.
    await Promise.all([
      browser.newPage({ viewport: VIEWPORT }).then(p => shoot(p, 'desktop')),
      browser.newPage(PHONE).then(p => shoot(p, 'mobile'))
        .catch(e => console.log('stage phone render failed', String(e).slice(0, 160))),
    ]);
  } finally { await browser.close().catch(() => {}); }
  return out;
}

/** "the second one" / "I like this one" / "doosra wala" */
export async function stagePick(env, deps, plan, ctx) {
  const s = await loadState(env, deps);
  const o = s.options;
  if (!o) return { intent: 'stage_pick', ok: false, speak: "There's nothing on screen to pick from yet." };
  const n = pickNumber((plan.args || {}).choice ?? ctx.heard, o.options.length);
  if (n) understood(s, ctx, `Option ${n}: ${o.options[n - 1].label}`);
  if (!n) {
    addEvent(s, 'Which one?', 'Choice not clear — asked again', 'warn');
    await saveState(env, deps, s);
    return { intent: 'stage_pick', ok: false,
      speak: `Which one — ${o.options.map(x => `${x.n}, ${x.label}`).join('; ')}?` };
  }
  const opt = o.options[n - 1];
  // Only one preview per site at a time: a new pick replaces the last unshipped one.
  s.patches = (s.patches || []).filter(p => !(p.site === o.site && p.status === 'preview'));
  const id = `p${(s.seq || 0) + 1}`;
  s.patches.push({ id, site: o.site, selector: o.selector, css: opt.css, label: opt.label,
    words: words(`${opt.label} ${o.request} ${o.target_text}`), status: 'preview',
    page_url: o.page_url, ts: new Date().toISOString() });
  addEvent(s, 'Preview', `“${opt.label}” applied on your screen only`, 'step', 'Only you can see this');
  addEvent(s, 'Waiting for you', 'Say “deploy it” / “deploy kar do” to make it live, or “rehne do”', 'confirm');
  addCmd(s, 'back_to_split', {});
  // Phone-width preview beside the desktop one, presenter-only like it (same ?ciralia_presenter=1).
  const pickSite = await resolveSite(env, deps, o.site);
  addCmd(s, 'mobile_preview', { site_url: `https://${(pickSite && pickSite.domain) || 'www.switchwithai.com'}/?ciralia_presenter=1` });
  addEvent(s, 'Mobile view', 'The same preview at phone width, next to the desktop one', 'step', 'Only you can see this');
  await saveState(env, deps, s);
  return { intent: 'stage_pick', ok: true, patch_id: id,
    speak: `Option ${n}, ${opt.label}, is on your screen — only you can see it. Say deploy it to make it live.` };
}

// Ordinals win over counting words: "the second one" contains "one" but means 2.
const ORDINALS = [
  [1, /\b(first|pehla|pehle|pahla|pehli)\b/], [2, /\b(second|doosra|dusra|doosri|dusri)\b/],
  [3, /\b(third|teesra|tisra|teesri)\b/],
];
const CARDINALS = [[1, /\b(1|one)\b/], [2, /\b(2|two)\b/], [3, /\b(3|three|teen)\b/]];
// "ruko" / "abhi nahi" while a preview waits: a stop, not a take-back, on the overlay.
const STOP_WORDS = /\b(ruko|ruk jao|abhi nahi|wait|hold on|cancel|stop)\b|रुको|रुक जाओ|अभी नहीं/;

// Gemini Live often writes Hinglish in Devanagari: "doosra wala" came back as "दूसरा वाला".
// JS \b only knows ASCII word characters, so these are matched as plain substrings.
const DEVA_ORDINALS = [[1, /पहला|पहली|पहले/], [2, /दूसरा|दूसरी|दूसरे|दुसरा/], [3, /तीसरा|तीसरी|तीसरे/]];
export function pickNumber(v, max) {
  if (Number.isFinite(Number(v)) && Number(v) >= 1 && Number(v) <= max) return Number(v);
  const t = String(v || '').toLowerCase();
  if (/\b(last|aakhri|akhri)\b/.test(t) || /आखिरी|आख़िरी/.test(t)) return max;
  const deva = DEVA_ORDINALS.filter(([, re]) => re.test(t)).map(([n]) => n).filter(n => n <= max);
  if (deva.length === 1) return deva[0];
  if (deva.length > 1) return null;
  // Bare "do" and "ek" are left out on purpose: "kar do", "ek baar" are not numbers.
  for (const table of [ORDINALS, CARDINALS]) {
    const hits = table.filter(([, re]) => re.test(t)).map(([n]) => n).filter(n => n <= max);
    if (hits.length === 1) return hits[0];
    if (hits.length > 1) return null;
  }
  return null;
}

// A Hindi yes. worker.js uses it ONLY to choose the refusal sentence when a live change needs
// the exact phrase ("For a live site I need the exact words"): it never approves anything, so
// adding words here cannot loosen a guard.
const HINDI_YES_LATIN = /\b(haan|haa|han|haanji|haan ji|ha ji|ji haan|theek hai|thik hai|chalo|bilkul)\b/;
const HINDI_YES_DEVA = /(हाँ|हां|हा जी|जी हाँ|ठीक है|चलो|बिल्कुल)/;
export function saidHindiYes(text) {
  const t = String(text || '').toLowerCase();
  return HINDI_YES_LATIN.test(t.replace(/[^a-z ]/g, ' ').replace(/\s+/g, ' ')) || HINDI_YES_DEVA.test(t);
}

/**
 * "deploy it" with a preview waiting: live for everyone now, PR in the same breath.
 * Returns null when there is no preview, so the normal deploy path runs.
 */
export async function stageDeployPatch(env, deps, plan, ctx) {
  const s = await loadState(env, deps);
  const p = [...(s.patches || [])].reverse().find(x => x.status === 'preview');
  if (!p) return null;
  p.status = 'live';
  p.live_at = new Date().toISOString();
  addEvent(s, 'Confirmed', 'Deploy it', 'heard', 'Your exact words');
  if (ctx) ctx.understood = 'Deploy it';
  addEvent(s, 'Live', `“${p.label}” is live for every visitor`, 'done', 'Cloudflare');
  await saveState(env, deps, s);

  const site = await resolveSite(env, deps, p.site);
  const pr = await openPatchPr(env, site, p).catch(e => ({ ok: false, why: String(e).slice(0, 160) }));
  const s2 = await loadState(env, deps);
  const p2 = (s2.patches || []).find(x => x.id === p.id);
  if (p2) { p2.pr_url = pr.url || null; p2.pr_number = pr.number || null; }
  addEvent(s2, pr.ok ? 'PR open' : 'PR not opened', pr.ok ? `#${pr.number} makes it permanent` : pr.why, pr.ok ? 'done' : 'warn', 'GitHub');
  await saveState(env, deps, s2);
  if (deps.recordDeploy) {
    await deps.recordDeploy(env, { kind: 'deploy', site: p.site, domain: site ? site.domain : '',
      instruction: `live patch: ${p.label}`, status: 'live_patch', patch_id: p.id, pr_url: pr.url || null }).catch(() => {});
  }
  return { intent: 'deploy', ok: true, patch_id: p.id, pr_url: pr.url || null,
    speak: pr.ok
      ? `It's live now, and the PR to make it permanent is open — number ${pr.number}.`
      : `It's live now. The PR didn't open — ${pr.why}. The change stays live; I'll retry the PR.` };
}

function ghTokens(env) {
  return [...new Set([env.GITHUB_TOKEN, env.BRAND_BOT_GITHUB_TOKEN, env.CIRALIA_DISPATCH_TOKEN].filter(Boolean))];
}

async function openPatchPr(env, site, p) {
  const repo = site && site.repo;
  const tokens = ghTokens(env);
  if (!repo || !tokens.length) return { ok: false, why: 'no repo or token for this site' };
  let last = 'no token could write to the repo';
  // More than one token can reach a repo and they differ in scope; the first that can create the
  // branch is the one used for the whole PR.
  for (const token of tokens) {
    const gh = (path, init = {}) => fetch(`https://api.github.com/repos/${repo}${path}`, {
      ...init, headers: { Authorization: `Bearer ${token}`, Accept: 'application/vnd.github+json',
        'User-Agent': 'ciralia-stage', 'Content-Type': 'application/json', ...(init.headers || {}) } });
    // Base is the repo's default branch (production), not the site's deploy branch: Pad's
    // registry may point deploys at a test branch, and a permanent change belongs on main.
    const info = await gh('');
    if (!info.ok) { last = `cannot read ${repo} (${info.status})`; continue; }
    const base = (await info.json()).default_branch || 'main';
    const refRes = await gh(`/git/ref/heads/${base}`);
    const ref = refRes.ok ? await refRes.json() : {};
    // The repo is visible but its branches are not: the token has metadata access only and needs
    // Contents and Pull requests (read and write) on this repo.
    if (!ref.object) { last = `the GitHub token can see ${repo} but not its code (${refRes.status})`; continue; }
    const branch = `ciralia/patch-${p.id}-${Date.now().toString(36)}`;
    const mk = await gh('/git/refs', { method: 'POST', body: JSON.stringify({ ref: `refs/heads/${branch}`, sha: ref.object.sha }) });
    if (!mk.ok) { last = `branch refused (${mk.status})`; continue; }
    const file = (site && site.patch_file) || PATCH_FILE;
    const cur = await gh(`/contents/${file}?ref=${branch}`);
    const curJson = cur.ok ? await cur.json() : null;
    const before = curJson ? decodeURIComponent(escape(atob(String(curJson.content || '').replace(/\n/g, '')))) : '';
    const block = `\n/* ciralia ${p.id} — ${String(p.label).replace(/\*\//g, '')} (approved by voice ${p.live_at}) */\n${p.css}\n`;
    const put = await gh(`/contents/${file}`, { method: 'PUT', body: JSON.stringify({
      message: `style: ${p.label} (ciralia ${p.id})`, branch,
      content: btoa(unescape(encodeURIComponent(before + block))), ...(curJson ? { sha: curJson.sha } : {}) }) });
    if (!put.ok) return { ok: false, why: `commit failed (${put.status})` };
    const pr = await gh('/pulls', { method: 'POST', body: JSON.stringify({
      title: `Ciralia: ${p.label}`, head: branch, base,
      body: `Approved by voice and already live as a patch (\`${p.id}\`). Merging makes it permanent; ` +
        `the live patch can then be retired.\n\nElement: \`${p.selector}\`\n\n\`\`\`css\n${p.css}\n\`\`\`` +
        (curJson ? '' : `\n\nFirst Ciralia change in this repo: \`${file}\` is new — import or link it once ` +
          `(e.g. \`import "./styles/ciralia-patches.css"\` or a \`<link>\` in the page head) or merging changes nothing.`) }) });
    const pj = await pr.json();
    return pr.ok ? { ok: true, url: pj.html_url, number: pj.number } : { ok: false, why: `PR failed (${pr.status})` };
  }
  return { ok: false, why: last };
}

/**
 * "rehne do, mujhe pasand nahi aaya" / "roll back the font one". Picks the patch, removes it
 * live, closes its PR. Returns null when no live patch exists, so the deploy-revert path runs.
 */
export async function stageRollback(env, deps, plan, ctx) {
  const s = await loadState(env, deps);
  const live = (s.patches || []).filter(p => p.status === 'live' || p.status === 'preview');
  if (!live.length) {
    // The stage was in use today and everything from it is already off: "rehne do" means one
    // of THESE changes, never "revert the last code deploy on the site", which is what the
    // fall-through would do.
    const today = (s.patches || []).some(p => Date.now() - Date.parse(p.rolled_back_at || p.ts || 0) < 86400e3);
    if (today) {
      addEvent(s, 'Nothing to undo', 'None of today\'s changes is live', 'warn');
      await saveState(env, deps, s);
      return { intent: 'rollback', ok: true, speak: "Nothing from today is live right now — there's nothing to take back." };
    }
    return null;
  }
  const said = `${(plan.args || {}).target || ''} ${ctx.heard || ''}`;
  const pick = choosePatch(live, said);
  understood(s, ctx, STOP_WORDS.test(String(ctx.heard || '').toLowerCase()) ? 'Stop, not now' : 'Never mind, take it back');
  if (!pick.patch) {
    addEvent(s, 'Which one?', `${pick.candidates.map(p => p.label).join(' or ')}?`, 'warn');
    await saveState(env, deps, s);
    return { intent: 'rollback', ok: false,
      speak: `Two changes are live — ${pick.candidates.map(p => p.label).join(', or ')}. Which one should I take back?` };
  }
  const p = pick.patch;
  const wasLive = p.status === 'live';
  p.status = 'rolled_back';
  p.rolled_back_at = new Date().toISOString();
  addEvent(s, 'Rolled back', `“${p.label}” removed${wasLive ? ' for every visitor' : ' from your screen'}`, 'done');
  await saveState(env, deps, s);
  let closed = null;
  if (p.pr_number) {
    const site = await resolveSite(env, deps, p.site);
    closed = await closePr(env, site, p.pr_number).catch(() => false);
    const s2 = await loadState(env, deps);
    addEvent(s2, closed === 'merged' ? 'PR already merged' : closed ? 'PR closed' : 'PR still open',
      closed === 'merged' ? `#${p.pr_number} — the code change needs a revert PR` : `#${p.pr_number}`, closed === true ? 'done' : 'warn', 'GitHub');
    await saveState(env, deps, s2);
  }
  return { intent: 'rollback', ok: true, patch_id: p.id,
    speak: `Done — “${p.label}” is gone${wasLive ? ' from the live site' : ''}` +
      (p.pr_number ? (closed === 'merged' ? `. PR ${p.pr_number} was already merged, so the code still has it — I'll need a revert PR for that.`
        : closed ? `, and PR ${p.pr_number} is closed.` : `. PR ${p.pr_number} didn't close — I'll flag it.`) : '.') };
}

export function choosePatch(candidates, said) {
  const w = new Set(words(said));
  const scored = candidates.map(p => ({ p, score: (p.words || []).filter(x => w.has(x)).length }))
    .sort((a, b) => b.score - a.score || String(b.p.live_at || b.p.ts).localeCompare(String(a.p.live_at || a.p.ts)));
  if (scored[0].score > 0 && (!scored[1] || scored[1].score < scored[0].score)) return { patch: scored[0].p };
  // Nothing in the words decides: "rehne do" right after a change means THAT change.
  const newest = [...candidates].sort((a, b) =>
    String(b.live_at || b.ts).localeCompare(String(a.live_at || a.ts)));
  const gapS = newest[1] ? (Date.parse(newest[0].live_at || newest[0].ts) - Date.parse(newest[1].live_at || newest[1].ts)) / 1000 : Infinity;
  if (scored[0].score === 0 && gapS > 60) return { patch: newest[0] };
  return { patch: null, candidates: newest.slice(0, 2) };
}

async function closePr(env, site, number) {
  if (!site || !site.repo) return false;
  for (const token of ghTokens(env)) {
    const r = await closePrWith(env, site, number, token);
    if (r) return r;
  }
  return false;
}

async function closePrWith(env, site, number, token) {
  const cur = await fetch(`https://api.github.com/repos/${site.repo}/pulls/${number}`, {
    headers: { Authorization: `Bearer ${token}`, Accept: 'application/vnd.github+json', 'User-Agent': 'ciralia-stage' } });
  const pj = cur.ok ? await cur.json() : {};
  if (pj.merged) return 'merged';
  const r = await fetch(`https://api.github.com/repos/${site.repo}/pulls/${number}`, {
    method: 'PATCH', body: JSON.stringify({ state: 'closed' }),
    headers: { Authorization: `Bearer ${token}`, Accept: 'application/vnd.github+json',
      'User-Agent': 'ciralia-stage', 'Content-Type': 'application/json' } });
  return r.ok;
}

/* ───────────────────────────── /api/stage/* ───────────────────────────── */

export async function handleStage(request, env, url, sub, deps) {
  const json = (o, st = 200) => deps.json(env, o, st);
  if (sub === 'state' && request.method === 'GET') {
    const s = await loadState(env, deps);
    const since = Number(url.searchParams.get('since') || 0);
    return json({ events: s.events.filter(e => e.n > since), patches: s.patches, options: s.options, seq: s.seq,
      presence: s.presence || null });
  }
  // The Mac agent pulls; it remembers what it has run, so pulling writes nothing.
  if (sub === 'desktop/next' && request.method === 'GET') {
    const s = await loadState(env, deps);
    const after = String(url.searchParams.get('after') || '');
    const idx = after ? s.cmds.findIndex(c => c.id === after) : -1;
    return json({ cmds: s.cmds.slice(idx + 1) });
  }
  if (sub === 'variants' && request.method === 'GET') {
    return json((await deps.kvGet(env, VARIANTS_KEY)) || { shots: {} });
  }
  if (sub.startsWith('shot/') && request.method === 'GET') {
    // Written raw with BRAND_BOT_KV.put (a JPEG as base64), so read raw: kvGet decodes JSON.
    const v = await env.BRAND_BOT_KV.get(SHOT(sub.slice(5)));
    if (!v) return new Response('not found', { status: 404 });
    const bin = Uint8Array.from(atob(v), c => c.charCodeAt(0));
    return new Response(bin, { headers: { 'content-type': 'image/jpeg', 'cache-control': 'private, max-age=600' } });
  }
  /* POST /api/stage/competitors {site, competitors:[{name,url,selector?,notes?}]} — captured now,
     kept for the demo. Ciralia's proactive pass is what normally keeps these fresh. */
  if (sub === 'competitors' && request.method === 'POST') {
    const body = await request.json().catch(() => ({}));
    const siteKey = String(body.site || DEFAULT_SITE).toLowerCase().replace(/[^a-z0-9_-]/g, '');
    const mapped = (((await deps.kvGet(env, 'pad:competitors')) || {})[siteKey] || {}).competitors || [];
    const list = (body.competitors && body.competitors.length ? body.competitors : mapped)
      .filter(c => c && c.url).slice(0, 3);
    if (!list.length) return json({ error: `no competitors given and none mapped for ${siteKey} in Pad` }, 400);
    const browser = await launch(env.BROWSER);
    const done = [];
    try {
      for (const c of list) {
        const page = await browser.newPage({ viewport: VIEWPORT });
        await page.goto(c.url, { waitUntil: 'networkidle', timeout: 25000 }).catch(() => {});
        await page.waitForTimeout(1200);
        const node = c.selector ? await page.$(c.selector) : null;
        const buf = node ? await node.screenshot({ type: 'jpeg', quality: 72 }).catch(() => null)
                         : await page.screenshot({ type: 'jpeg', quality: 72 }).catch(() => null);
        if (buf) {
          const name = String(c.name || '').toLowerCase().replace(/[^a-z0-9]+/g, '-').slice(0, 40);
          await env.BRAND_BOT_KV.put(SHOT(name), b64(buf), { expirationTtl: 86400 * 14 });
          done.push({ name: c.name, key: name, url: c.url, notes: c.notes || '', captured_at: new Date().toISOString() });
        }
        await page.close().catch(() => {});
      }
    } finally { await browser.close().catch(() => {}); }
    await deps.kvSet(env, `stage:competitors:${siteKey}`, done, 86400 * 14);
    return json({ ok: true, site: siteKey, captured: done });
  }
  // The phone says when its voice session starts and stops (one write each), so the overlay never
  // claims "Listening" while the app is closed.
  if (sub === 'presence' && request.method === 'POST') {
    const b = await request.json().catch(() => ({}));
    const s = await loadState(env, deps);
    s.presence = { listening: b.listening === true, at: new Date().toISOString() };
    await saveState(env, deps, s);
    return json({ ok: true, presence: s.presence });
  }
  if (sub === 'reset' && request.method === 'POST') {
    const s = await loadState(env, deps);
    await saveState(env, deps, { ...blankState(), patches: s.patches.filter(p => p.status === 'live'), seq: s.seq,
      presence: s.presence || null });
    return json({ ok: true });
  }
  if (sub === 'overlay' || sub === 'feed' || sub === 'compare') {
    return new Response(pageHtml(sub), { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' } });
  }
  return json({ error: 'unknown stage route' }, 404);
}

/* ───────────────────────────── pages ───────────────────────────── */

function pageHtml(kind) {
  const common = `<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
:root{--ink:#14181f;--mut:#6b7280;--line:#e5e7eb;--blue:#1a73e8;--green:#1e8e3e;--amber:#e37400;--red:#d93025}
*{box-sizing:border-box}body{margin:0;font:15px/1.45 -apple-system,system-ui,"Segoe UI",Roboto,Arial,sans-serif;color:var(--ink)}
.ev{display:flex;gap:10px;align-items:flex-start;padding:7px 0;border-bottom:1px solid var(--line)}
.dot{width:9px;height:9px;border-radius:50%;margin-top:6px;flex:none;background:var(--blue)}
.heard .dot{background:#8e5bd1}.done .dot{background:var(--green)}.warn .dot{background:var(--amber)}.confirm .dot{background:var(--red)}
.st{font-weight:650}.tx{color:var(--mut)}
</style>
<script>
const T=new URLSearchParams(location.search).get('token')||localStorage.getItem('ciralia_stage_token')||'';
if(T)localStorage.setItem('ciralia_stage_token',T);
const H={Authorization:'Bearer '+T};
async function state(since){const r=await fetch('/api/stage/state?since='+(since||0),{headers:H,cache:'no-store'});return r.ok?r.json():null}
function esc(s){return String(s||'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]))}
</script>`;
  // The overlay is recorded for judges, so it is paced: steps arrive in bursts (several in one
  // second), and each one is held on screen long enough to read before the next replaces it.
  if (kind === 'overlay') return `<!doctype html><html><head><meta charset="utf-8"><title>Ciralia</title>${common}
<style>html,body{background:transparent;overflow:hidden}
.card{margin:10px;background:#fff;border-radius:20px;box-shadow:0 10px 34px rgba(0,0,0,.20);padding:16px 18px 14px;height:calc(100vh - 20px);overflow:hidden;display:flex;flex-direction:column}
.hd{display:flex;align-items:center;gap:9px;font-weight:700;font-size:15px;color:var(--mut)}.hd b{color:var(--ink)}
.pulse.off{background:#c4c7cc;animation:none;box-shadow:none}
.pulse{width:10px;height:10px;border-radius:50%;background:var(--green);box-shadow:0 0 0 0 rgba(30,142,62,.6);animation:p 1.6s infinite}
@keyframes p{70%{box-shadow:0 0 0 10px rgba(30,142,62,0)}100%{box-shadow:0 0 0 0 rgba(30,142,62,0)}}
.state{margin-left:auto;font-size:13px;font-weight:700;border-radius:999px;padding:3px 10px;background:#eef2f7;color:var(--mut)}
.state.work{background:#e8f0fe;color:var(--blue)}
.cur{display:flex;gap:12px;align-items:flex-start;margin:12px 0 8px;transition:opacity .25s}
.cur.fade{opacity:0}
.ic{flex:none;width:40px;height:40px;border-radius:12px;display:flex;align-items:center;justify-content:center;font-size:21px;background:#eef2f7}
.k-heard .ic{background:#f1e9fb}.k-done .ic{background:#e6f4ea}.k-warn .ic{background:#fdecea}.k-confirm .ic{background:#fef7e0}.k-work .ic{background:#e8f0fe}
.st{font-size:21px;font-weight:750;line-height:1.2}
.tx{font-size:15px;color:var(--mut);margin-top:3px;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.src{display:inline-block;margin-top:6px;font-size:12px;font-weight:700;color:var(--blue);background:#e8f0fe;border-radius:999px;padding:2px 9px}
.bar{height:4px;border-radius:4px;background:#eef2f7;overflow:hidden;margin:2px 0 8px;visibility:hidden}
.bar i{display:block;height:100%;width:35%;background:var(--blue);border-radius:4px;animation:b 1.3s ease-in-out infinite}
@keyframes b{0%{transform:translateX(-100%)}100%{transform:translateX(300%)}}
.hist{border-top:1px solid var(--line);padding-top:6px;flex:1;overflow:hidden}
.h{display:flex;gap:8px;font-size:13px;padding:3px 0;color:var(--mut);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.h b{color:var(--ink);font-weight:650}.h .ok{color:var(--green);font-weight:800}</style></head>
<body><div class="card"><div class="hd"><span class="pulse" id="dot"></span><b>Ciralia</b><span id="live"></span><span class="state" id="state">Mic off</span></div>
<div class="cur" id="cur"><div class="ic">🎙️</div><div><div class="st" id="idle-st">Mic off</div><div class="tx" id="idle-tx">Start Ciralia on the phone</div></div></div>
<div class="bar" id="bar"><i></i></div><div class="hist" id="hist"></div></div>
<script>
const ICON={heard:'🗣️',work:'✨',done:'✅',warn:'⛔',confirm:'⏳',step:'🔎'};
const HOLD=1700, FAST=850;            // ms a step stays up; faster only when a backlog builds
let last=-1,queue=[],cur=null,curAt=0,hist=[],mic=false;
// Listening only if the phone said its session is on, within the app's own session limit.
function micOn(p){return !!(p&&p.listening&&Date.now()-Date.parse(p.at)<30*60*1000)}
function paintMic(){document.getElementById('dot').className='pulse'+(mic?'':' off');
  document.getElementById('live').textContent=mic?' · live':' · mic off';
  if(!cur){document.getElementById('idle-st').textContent=mic?'Listening':'Mic off';
    document.getElementById('idle-tx').textContent=mic?'Speak in Hindi, English or both':'Start Ciralia on the phone';}}
function show(e){
  const el=document.getElementById('cur');el.classList.add('fade');
  setTimeout(()=>{el.className='cur k-'+e.kind;
    el.innerHTML='<div class="ic">'+(ICON[e.kind]||'•')+'</div><div><div class="st">'+esc(e.step)+'</div><div class="tx">'+esc(e.text)+'</div>'+(e.src?'<span class="src">via '+esc(e.src)+'</span>':'')+'</div>';},180);
  document.getElementById('hist').innerHTML=hist.slice(0,3).map(h=>'<div class="h"><span class="ok">'+(h.kind==='warn'?'!':'✓')+'</span><b>'+esc(h.step)+'</b> '+esc(h.text)+'</div>').join('');
}
function timer(){
  const w=cur&&cur.kind==='work'&&!queue.length;
  document.getElementById('bar').style.visibility=w?'visible':'hidden';
  const st=document.getElementById('state');
  if(w){st.className='state work';st.textContent='Working · '+Math.max(0,Math.round((Date.now()-Date.parse(cur.ts))/1000))+' s';}
  else if(cur&&cur.kind==='confirm'){st.className='state';st.textContent='Waiting for you';}
  else if(cur&&(queue.length||(cur.kind!=='done'&&cur.kind!=='warn'&&Date.now()-Date.parse(cur.ts)<20000))){st.className='state work';st.textContent='Working';}
  else{st.className='state';st.textContent=cur&&cur.kind==='done'?'Done':(mic?'Listening':'Mic off');}
}
async function poll(){try{const s=await state(Math.max(last,0));if(!s)return;mic=micOn(s.presence);paintMic();
  if(last<0||s.seq<last){                 // first load or a reset: start from now, no replay
    queue=[];hist=[];cur=null;last=s.seq||0;
    const e=s.events[s.events.length-1]; if(e&&last>0){cur=e;curAt=Date.now();show(e);} return;}
  if(s.events.length){queue=queue.concat(s.events);last=s.events[s.events.length-1].n;}}catch(e){}}
function step(){const hold=queue.length>3?FAST:HOLD;
  if(queue.length&&(!cur||Date.now()-curAt>=hold)){if(cur)hist.unshift(cur);cur=queue.shift();curAt=Date.now();show(cur);}
  timer();}
poll();setInterval(poll,1000);setInterval(step,200)</script></body></html>`;
  if (kind === 'feed') return `<!doctype html><html><head><meta charset="utf-8"><title>Ciralia · session</title>${common}
<style>body{padding:18px;background:#fafbfc}h1{font-size:18px;margin:0 0 10px}</style></head>
<body><h1>Ciralia · this session</h1><div id="list"></div>
<script>let last=0;async function tick(){try{const s=await state(last);if(s&&s.events.length){last=s.events[s.events.length-1].n;
const L=document.getElementById('list');s.events.forEach(e=>{const d=document.createElement('div');d.className='ev '+e.kind;
d.innerHTML='<span class="dot"></span><div><div class="st">'+esc(e.step)+' <span class="tx" style="font-weight:400">· '+new Date(e.ts).toLocaleTimeString()+(e.src?' · via '+esc(e.src):'')+'</span></div><div class="tx">'+esc(e.text)+'</div></div>';L.prepend(d)})}}catch(e){}}
tick();setInterval(tick,1200)</script></body></html>`;
  return `<!doctype html><html><head><meta charset="utf-8"><title>Ciralia · compare</title>${common}
<style>body{background:#0b1f3a;color:#fff;padding:22px}h1{margin:0 0 4px;font-size:22px}.sub{color:#b8c4d6;margin-bottom:16px}
.grid{display:grid;gap:14px}.row1{grid-template-columns:repeat(var(--n),1fr)}.box{background:#fff;color:var(--ink);border-radius:14px;padding:12px;overflow:hidden}
.box img{width:100%;border-radius:8px;display:block;max-height:34vh;object-fit:contain;background:#f3f4f6}.lab{font-weight:700;margin:8px 0 2px}
.num{display:inline-flex;width:26px;height:26px;border-radius:50%;background:var(--blue);color:#fff;align-items:center;justify-content:center;font-weight:700;margin-right:6px}
h2{font-size:15px;color:#b8c4d6;margin:18px 0 8px;text-transform:uppercase;letter-spacing:.08em}
.views{display:flex;gap:10px;align-items:flex-start}.views .dv{flex:2.2;min-width:0}.views .mv{flex:1;min-width:0}
.views .cap{font-size:11px;font-weight:700;color:var(--mut);text-transform:uppercase;letter-spacing:.06em;margin:4px 0 3px}
.views .mv img{border:3px solid #14181f;border-radius:14px;max-height:34vh}</style></head>
<body><h1 id="t">Comparing…</h1><div class="sub" id="s"></div><h2>Your options — say “the first one”, “doosra wala”…</h2><div class="grid row1" id="opts"></div>
<h2>What competitors do</h2><div class="grid row1" id="comps"></div>
<script>async function load(){const s=await state(0);if(!s||!s.options)return;const o=s.options;
document.getElementById('t').textContent='“'+o.request+'”';document.getElementById('s').textContent='Section: '+(o.target_text||o.selector)+(o.data_note?'  ·  '+o.data_note:'');
const v=await (await fetch('/api/stage/variants',{headers:H})).json();
const opts=document.getElementById('opts');opts.style.setProperty('--n',o.options.length);
const img=(b,cls)=>b?'<img src="data:image/jpeg;base64,'+b+'">':'<div class="tx">preview unavailable</div>';
opts.innerHTML=o.options.map(x=>'<div class="box"><div class="lab"><span class="num">'+x.n+'</span>'+esc(x.label)+'</div><div class="views"><div class="dv"><div class="cap">Desktop</div>'+img(v.shots&&v.shots[x.n])+'</div>'+(v.mobile&&v.mobile[x.n]?'<div class="mv"><div class="cap">Phone</div>'+img(v.mobile[x.n])+'</div>':'')+'</div><div class="tx">'+esc(x.why)+'</div></div>').join('');
const c=document.getElementById('comps');c.style.setProperty('--n',Math.max(1,o.competitors.length));
c.innerHTML=o.competitors.map(x=>'<div class="box"><div class="lab">'+esc(x.name)+'</div><img src="" data-k="'+esc(x.name.toLowerCase().replace(/[^a-z0-9]+/g,'-').slice(0,40))+'"></div>').join('');
for(const img of c.querySelectorAll('img')){const r=await fetch('/api/stage/shot/'+img.dataset.k,{headers:H});if(r.ok)img.src=URL.createObjectURL(await r.blob())}}
load()</script></body></html>`;
}

/* ───────────────────────────── helpers ───────────────────────────── */

const STOP = new Set('the a an this that it is to of and on in for my me i you with please can could make change ko ka ki ke hai karo kar do de wala wali yeh ye isko mujhe'.split(' '));
export function words(t) {
  return String(t || '').toLowerCase().replace(/[^a-z0-9ऀ-ॿ ]/g, ' ').split(/\s+/)
    .filter(w => w.length > 2 && !STOP.has(w));
}
function ago(iso) {
  const m = Math.round((Date.now() - Date.parse(iso || 0)) / 60000);
  return !Number.isFinite(m) ? 'earlier' : m < 60 ? `${m} min ago` : `${Math.round(m / 60)} h ago`;
}
function b64(buf) {
  let s = '';
  const bytes = new Uint8Array(buf);
  for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
  return btoa(s);
}
