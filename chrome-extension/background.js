// Ciralia Context — pushes what you're looking at, and what you're pointing
// at, to /api/context so the planner can resolve "this" without asking the
// glasses camera to read pixels it cannot resolve.
//
// EXPLICIT ONLY, as of 2026-09-01.
//
// There is exactly one push, and it happens when you ask for it — ⌘⇧U, or the
// toolbar button. It carries the full DOM, the pointed element, and a
// screenshot. Nothing fires on hover, on click, on tab switch or on page load.
//
// Why: the ambient pushes were writing to Cloudflare KV hundreds of times a day
// on a 1000/day free tier, purely from browsing. The cost was certain; the
// value was not — a DOM snapshot of a page you merely glanced at is context for
// a question nobody asked. Context captured a second before you ask for it is
// worth more than context captured all day on the chance you might.
//
//   manual  full DOM + pointer + screenshot   ~250 KB   ⌘⇧U or toolbar click
//
// That is the whole list.

const DOM_CAP = 400_000;              // worker sanitizes and re-caps to 180k
const SHOT_MAX_W = 1280;              // downscaled before upload; see capture()
const SHOT_QUALITY = 0.55;

async function config() {
  const c = await chrome.storage.sync.get(['endpoint', 'token', 'allowlist', 'screenshots']);
  return {
    endpoint: c.endpoint || 'https://ciralia.com/api/context',
    token: c.token || '',
    // Empty means every site, which is the old behaviour. Anything listed
    // switches to allow-only — the extension reads the DOM of whatever tab you
    // are on, and that includes tabs you would rather it did not.
    allowlist: (c.allowlist || '').split(/[\s,]+/).filter(Boolean),
    screenshots: c.screenshots !== false,
  };
}

function allowed(url, allowlist) {
  if (!/^https?:/.test(url || '')) return false;      // chrome://, about:, file://
  if (!allowlist.length) return true;
  return allowlist.some(pat => {
    try { return new URL(url).hostname.endsWith(pat.replace(/^\*?\./, '')); }
    catch { return false; }
  });
}

/**
 * Ask the content script for the page and the current pointer.
 *
 * Falls back to executeScript only if the content script is not there — a tab
 * that was already open when the extension was reloaded has no content script
 * until it navigates, and failing silently on the first attempt after every
 * reload is a very annoying way to lose ten minutes.
 */
async function collect(tabId) {
  try {
    const res = await chrome.tabs.sendMessage(tabId, { type: 'ciralia-collect', domCap: DOM_CAP });
    if (res) return res;
  } catch { /* no content script yet */ }

  try {
    await chrome.scripting.executeScript({ target: { tabId }, files: ['content.js'] });
    return await chrome.tabs.sendMessage(tabId, { type: 'ciralia-collect', domCap: DOM_CAP });
  } catch {
    return null;
  }
}

/**
 * A screenshot of the visible tab, downscaled.
 *
 * This is the other half of pointing with a finger. The glasses image only has
 * to carry WHERE the fingertip is; this carries WHAT is actually there, at a
 * resolution where text is readable. Sending the raw capture would be ~1.5 MB
 * of mostly-empty pixels, so it goes through OffscreenCanvas first.
 */
async function capture(windowId) {
  try {
    const dataUrl = await chrome.tabs.captureVisibleTab(windowId, { format: 'png' });
    const blob = await (await fetch(dataUrl)).blob();
    const bmp = await createImageBitmap(blob);

    const scale = Math.min(1, SHOT_MAX_W / bmp.width);
    const w = Math.round(bmp.width * scale);
    const h = Math.round(bmp.height * scale);

    const canvas = new OffscreenCanvas(w, h);
    canvas.getContext('2d').drawImage(bmp, 0, 0, w, h);
    bmp.close();

    const out = await canvas.convertToBlob({ type: 'image/jpeg', quality: SHOT_QUALITY });
    const buf = new Uint8Array(await out.arrayBuffer());
    let bin = '';
    for (let i = 0; i < buf.length; i++) bin += String.fromCharCode(buf[i]);
    return { b64: btoa(bin), w, h };
  } catch {
    return null;                                       // not fatal, just no image
  }
}

async function post(endpoint, token, body) {
  const r = await fetch(endpoint, {
    method: 'POST',
    headers: { 'Authorization': `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  return r;
}

// ── daily write counter ─────────────────────────────────────────────────────
//
// Kept as a tripwire, not a throttle. With ambient pushes gone this should sit
// in the low tens; if it ever climbs again, something started pushing on its
// own and this is where that shows up first. A manual push is never blocked.
const DAILY_WRITE_BUDGET = 800;

async function spend(writes, { manual = false } = {}) {
  const today = new Date().toISOString().slice(0, 10);
  const { wb } = await chrome.storage.local.get('wb');
  const state = (wb && wb.day === today) ? wb : { day: today, used: 0, warned: false };

  if (!manual && state.used + writes > DAILY_WRITE_BUDGET) {
    if (!state.warned) {
      state.warned = true;
      await chrome.storage.local.set({ wb: state });
      badge('KV', '#c60', 6000);
    }
    return false;
  }

  state.used += writes;
  await chrome.storage.local.set({ wb: state });
  return true;
}

// ── the one push ────────────────────────────────────────────────────────────

/** You asked for it. Everything, including the screenshot. */
async function pushManual(tab) {
  if (!tab?.id) return;

  const { endpoint, token, allowlist, screenshots } = await config();
  if (!token) { badge('!', '#c00'); return; }
  if (!allowed(tab.url, allowlist)) { badge('x', '#c00'); return; }
  await spend(3, { manual: true });     // always allowed, still counted

  const data = await collect(tab.id);
  if (!data) { badge('x', '#c00'); return; }

  const shot = screenshots ? await capture(tab.windowId) : null;

  try {
    const r = await post(endpoint, token, {
      source: 'browser',
      ...data,
      screenshot_b64: shot ? shot.b64 : undefined,
      screenshot_size: shot ? { w: shot.w, h: shot.h } : undefined,
    });
    if (r.ok) {
      badge(shot ? '✓' : '✓·', '#0a0');
      // Outline what was captured. Finding out you targeted the wrong element
      // by hearing Ciralia describe it is a bad feedback loop.
      chrome.tabs.sendMessage(tab.id, { type: 'ciralia-flash' }).catch(() => {});
    } else {
      badge(String(r.status), '#c00');
    }
  } catch { badge('x', '#c00'); }
}

function badge(text, color, ms = 2000) {
  chrome.action.setBadgeText({ text });
  if (color) chrome.action.setBadgeBackgroundColor({ color });
  if (text) setTimeout(() => chrome.action.setBadgeText({ text: '' }), ms);
}

// ── triggers ────────────────────────────────────────────────────────────────

chrome.action.onClicked.addListener(tab => pushManual(tab));

chrome.commands.onCommand.addListener(async cmd => {
  if (cmd !== 'push-context') return;
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  pushManual(tab);
});

// Deliberately no tabs.onActivated, no tabs.onUpdated. Browsing is not a request.
//
// The one exception is the stage: on an allowlisted site opened in presenter mode, resting the
// cursor on an element for a second (content.js) is a request, the same as ⌘⇧U. Pointer only, no
// page HTML or screenshot, one write, counted against the daily budget, and never when the
// allowlist is empty ("every site").
chrome.runtime.onMessage.addListener((msg, sender) => {
  if (msg?.type === 'ciralia-dwell' && sender.tab) pushPointer(sender.tab);
});

async function pushPointer(tab) {
  const { endpoint, token, allowlist } = await config();
  if (!token || !allowlist.length || !allowed(tab.url, allowlist)) return;
  if (!(await spend(1))) return;
  let data;
  try { data = await chrome.tabs.sendMessage(tab.id, { type: 'ciralia-collect', domCap: 0 }); }
  catch { return; }
  if (!data || !data.pointer) return;
  delete data.html;
  try {
    const r = await post(endpoint, token, { source: 'browser', ...data, trigger: 'dwell' });
    if (r.ok) {
      badge('✓', '#0a0', 1200);
      chrome.tabs.sendMessage(tab.id, { type: 'ciralia-flash' }).catch(() => {});
    }
  } catch { /* offline: the next dwell or ⌘⇧U tries again */ }
}
