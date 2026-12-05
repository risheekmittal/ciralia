// Ciralia pointer tracking.
//
// The extension already knew *which page* you were on. It did not know which
// *element* you meant, unless you happened to have selected text — so "fix this
// heading" fell back to the glasses camera reading a laptop screen from a metre
// away, which is how one request to recolour a link produced three different
// answers on three attempts.
//
// This script keeps the element under the cursor, settled and deduplicated, so
// "this" resolves to a CSS selector instead of a guess about pixels.
//
// Runs as a content script rather than through chrome.scripting.executeScript
// because content scripts survive page CSP, which executeScript does not — and
// the sites worth pointing at are exactly the ones with a strict CSP.

// This file is both a declared content script and the fallback that background
// injects into tabs that were already open when the extension reloaded. Without
// the guard, such a tab ends up with two mousemove listeners and pushes every
// hover twice — against a 1000/day KV write budget.
if (!window.__ciraliaPointer) {
  window.__ciraliaPointer = true;

const MOVE_THROTTLE_MS = 90;

let hovered = null;
let lastMoveAt = 0;

// Pointing as a request (2026-12-05): on a page open in presenter mode (?ciralia_presenter=1,
// which the stage opens), resting the cursor on an element for DWELL_MS sends it. The background
// also requires the site to be on the allowlist, so ordinary browsing never sends anything.
const DWELL_MS = 900;
let dwellTimer = null, lastDwellKey = '', lastDwellAt = 0;
function presenter() {
  try {
    return new URLSearchParams(location.search).get('ciralia_presenter') === '1' ||
      localStorage.getItem('ciralia_presenter') === '1';
  } catch { return false; }
}

// Skip class names that are generated per-build — hashed CSS modules, styled
// components, Angular scoping. They are unstable between deploys, so a selector
// built from them is wrong by the time anyone acts on it.
const GENERATED = /^(ng-|css-|sc-|jsx-|emotion-|_[a-z0-9]{5,})/i;

function cssPath(el) {
  if (!el || el.nodeType !== 1) return null;
  const parts = [];
  for (let n = el; n && n.nodeType === 1 && parts.length < 8; n = n.parentElement) {
    if (n.id) { parts.unshift('#' + CSS.escape(n.id)); break; }

    let s = n.tagName.toLowerCase();
    const cls = [...n.classList]
      .filter(c => c && c.length < 30 && !GENERATED.test(c))
      .slice(0, 2);

    if (cls.length) {
      s += '.' + cls.map(c => CSS.escape(c)).join('.');
    } else if (n.parentElement) {
      // No stable class to anchor on, so position among same-tag siblings is
      // the only thing that identifies it. Omitting this yields selectors like
      // "div > div > p" that match forty elements.
      const sibs = [...n.parentElement.children].filter(x => x.tagName === n.tagName);
      if (sibs.length > 1) s += `:nth-of-type(${sibs.indexOf(n) + 1})`;
    }

    parts.unshift(s);
    if (n.tagName === 'BODY' || n.tagName === 'HTML') break;
  }
  return parts.join(' > ');
}

/**
 * Walk up from a text node or an icon span to the thing a person would name.
 * Pointing at the middle of a button often lands on an inner <span>; "fix this
 * button" should not produce a selector for the span inside it.
 */
function meaningful(el) {
  const NAMED = new Set([
    'A', 'BUTTON', 'H1', 'H2', 'H3', 'H4', 'H5', 'H6', 'P', 'LI', 'IMG',
    'INPUT', 'TEXTAREA', 'SELECT', 'LABEL', 'TD', 'TH', 'SUMMARY', 'FIGCAPTION',
  ]);
  for (let n = el, hops = 0; n && n.nodeType === 1 && hops < 4; n = n.parentElement, hops++) {
    if (NAMED.has(n.tagName)) return n;
  }
  return el;
}

function describe(el) {
  if (!el || el.nodeType !== 1 || el === document.documentElement) return null;
  const target = meaningful(el);
  const r = target.getBoundingClientRect();
  const style = getComputedStyle(target);

  return {
    selector: cssPath(target),
    tag: target.tagName.toLowerCase(),
    id: target.id || null,
    // Trimmed hard. This exists so a human — and a coding agent — can confirm the
    // selector points at what everyone thinks it points at, not to carry content.
    text: (target.innerText || target.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 200) || null,
    // The markup itself is what makes the target findable in the repo when the
    // selector was built from a class that the source spells differently.
    outer_html: target.outerHTML.slice(0, 600),
    rect: {
      x: Math.round(r.left), y: Math.round(r.top),
      w: Math.round(r.width), h: Math.round(r.height),
    },
    // Enough for "make this bigger" / "this is the wrong colour" to be actionable
    // without a second round trip.
    computed: {
      color: style.color,
      background: style.backgroundColor,
      font_size: style.fontSize,
      font_weight: style.fontWeight,
      margin: style.margin,
      padding: style.padding,
      display: style.display,
    },
    href: target.getAttribute('href') || null,
    alt: target.getAttribute('alt') || null,
  };
}

function currentSelection() {
  const sel = window.getSelection();
  const text = sel ? sel.toString().trim() : '';
  if (!text) return null;
  const anchor = sel.anchorNode
    ? (sel.anchorNode.nodeType === 1 ? sel.anchorNode : sel.anchorNode.parentElement)
    : null;
  return { text: text.slice(0, 600), selector: cssPath(anchor) };
}

// ── hover tracking ──────────────────────────────────────────────────────────

document.addEventListener('mousemove', (e) => {
  const now = Date.now();
  if (now - lastMoveAt < MOVE_THROTTLE_MS) return;
  lastMoveAt = now;

  const el = e.target;
  if (el === hovered) return;
  hovered = el;

  clearTimeout(dwellTimer);
  if (presenter()) dwellTimer = setTimeout(() => {
    if (hovered !== el) return;
    const key = (cssPath(el) || '') + '|' + (el.textContent || '').trim().slice(0, 40);
    const t = Date.now();
    if (key === lastDwellKey && t - lastDwellAt < 60_000) return;   // the same thing again: already sent
    if (t - lastDwellAt < 3_000) return;                             // at most one send every 3 s
    lastDwellKey = key; lastDwellAt = t;
    try { chrome.runtime.sendMessage({ type: 'ciralia-dwell' }); } catch { /* extension reloaded */ }
  }, DWELL_MS);

  // 2026-09-01 (still true outside presenter mode): this listener ONLY remembers what is under the cursor. It
  // used to also push that to the worker on every settle, and again on every
  // click — ambient context nobody asked for, at one KV write each. That was
  // the whole of the daily KV exhaustion: hundreds of POST /api/context a day
  // while the browser sat there being a browser.
  //
  // Nothing is lost by dropping the push. `hovered` is read on demand by the
  // ciralia-collect handler below, so an explicit ⌘⇧U still captures exactly
  // the element the cursor is on at the moment you ask. The old hover push was
  // only ever a cache of that same value, kept warm at a cost.
}, { passive: true, capture: true });

// ── background asks, page answers ───────────────────────────────────────────

chrome.runtime.onMessage.addListener((msg, _sender, respond) => {
  if (msg?.type === 'ciralia-collect') {
    respond({
      url: location.href,
      title: document.title,
      viewport: {
        w: innerWidth, h: innerHeight,
        dpr: devicePixelRatio, scrollY: Math.round(scrollY),
      },
      pointer: describe(hovered),
      selection: currentSelection(),
      html: document.documentElement.outerHTML.slice(0, msg.domCap || 400000),
    });
    return true;
  }

  if (msg?.type === 'ciralia-flash') {
    flash(hovered);
    respond({ ok: true });
    return true;
  }
  return false;
});

/**
 * Show what was captured.
 *
 * Without this you find out which element Ciralia locked onto by hearing it
 * describe the wrong one. A 900ms outline costs nothing and turns a silent
 * failure into an obvious one.
 */
function flash(el) {
  const target = el && el.nodeType === 1 ? meaningful(el) : null;
  if (!target) return;
  const r = target.getBoundingClientRect();
  const box = document.createElement('div');
  box.style.cssText = [
    'position:fixed', `left:${r.left - 2}px`, `top:${r.top - 2}px`,
    `width:${r.width + 4}px`, `height:${r.height + 4}px`,
    'border:2px solid #10b981', 'border-radius:4px',
    'background:rgba(16,185,129,.10)', 'pointer-events:none',
    'z-index:2147483647', 'transition:opacity .25s ease', 'opacity:1',
  ].join(';');
  document.documentElement.appendChild(box);
  setTimeout(() => { box.style.opacity = '0'; }, 650);
  setTimeout(() => box.remove(), 950);
}

}   // __ciraliaPointer guard
