/**
 * "Client call in 10 minutes": a Telegram heads-up shortly before a calendar event whose title
 * matches (default: "client call" / "client meeting"; override with CIRALIA_HEADSUP_MATCH, a regex).
 *
 * Runs on the 5-minute tick. An event is announced once: the first tick that sees it starting
 * within LEAD_MIN minutes sends the message and writes one KV key for that event. A tick with
 * nothing coming up does no KV work at all, only one Calendar read.
 *
 * Dependencies are injected so this is testable without the Worker: listEvents(env, sa, opts),
 * vertexSA(env), kvGet, kvSet, send(env, text).
 */
const LEAD_MIN = 15;          // announce when the start is at most this far away …
const MIN_LEAD_MIN = 2;       // … and still at least this far (a heads-up after it started is noise)
const DEFAULT_MATCH = /\bclient\s+(call|meeting|review)\b/i;
const SENT = id => `headsup:${id}`;

export function headsupMatcher(env) {
  const raw = String((env && env.CIRALIA_HEADSUP_MATCH) || '').trim();
  if (!raw) return DEFAULT_MATCH;
  try { return new RegExp(raw, 'i'); } catch { return DEFAULT_MATCH; }
}

/** Minutes from now to the event's start, or null for all-day events (no time to count down to). */
export function minutesUntil(start, now = Date.now()) {
  if (!start || !String(start).includes('T')) return null;
  const t = Date.parse(start);
  return Number.isFinite(t) ? (t - now) / 60e3 : null;
}

export function headsupText(ev, mins) {
  const m = Math.max(1, Math.round(mins));
  const at = new Date(Date.parse(ev.start)).toLocaleTimeString('en-IN',
    { hour: '2-digit', minute: '2-digit', hour12: false, timeZone: 'Asia/Kolkata' });
  const esc = s => String(s || '').replace(/[&<>]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;' }[c]));
  return [
    `📅 <b>${esc(ev.title)}</b> in ${m} minute${m === 1 ? '' : 's'} (${at} IST).`,
    ev.meet ? `Meet: ${esc(ev.meet)}` : null,
    'When you sit down, say “Ciralia, pull up the phone screen, the session and my website.”',
  ].filter(Boolean).join('\n');
}

export async function headsupTick(env, deps, now = Date.now()) {
  const sa = deps.vertexSA(env);
  if (!sa || !env.CIRALIA_CALENDAR_ID) return { skipped: 'calendar not configured' };
  const r = await deps.listEvents(env, sa, { days: (LEAD_MIN + 5) / 1440 });
  if (r && r._error) return { error: r._error };
  const match = headsupMatcher(env);
  const due = (r.events || []).filter(ev => {
    const mins = minutesUntil(ev.start, now);
    return mins != null && mins <= LEAD_MIN && mins >= MIN_LEAD_MIN && match.test(String(ev.title || ''));
  });
  const sent = [];
  for (const ev of due) {
    if (await deps.kvGet(env, SENT(ev.id))) continue;
    await deps.send(env, headsupText(ev, minutesUntil(ev.start, now)));
    await deps.kvSet(env, SENT(ev.id), { at: new Date(now).toISOString() }, 86400 * 2);
    sent.push(ev.id);
  }
  return { checked: (r.events || []).length, due: due.length, sent };
}
