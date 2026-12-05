/**
 * KV with an overflow to D1.
 *
 * The free Workers plan allows 1,000 KV writes a day for the whole account. On 2026-12-05 a day
 * of rehearsals used them up and every write threw "KV put() limit exceeded for the day": the
 * stage could not record a step, reset, or save a live patch. D1 allows 100,000 writes a day.
 *
 * withOverflow(env) returns an env whose BRAND_BOT_KV behaves like the real namespace, except:
 *   put    → KV first; when KV refuses with the daily limit, the value goes to D1 instead.
 *            A put that KV accepts also clears that key from D1, so D1 never shadows a newer KV value.
 *   get    → while D1 holds any rows, D1 is read first (its value is always the newer one), then KV.
 *   delete → both.
 *   list   → KV only. Keys written only to D1 are not listed (drafts listing; acceptable for a day).
 * Nothing changes for any caller: every module that uses env.BRAND_BOT_KV is covered.
 *
 * Table (created once): kv_overflow(key TEXT PRIMARY KEY, value TEXT, exp INTEGER, at INTEGER)
 */
const LIMIT = /limit exceeded/i;
const FLAG_TTL_MS = 30_000;          // how long an isolate trusts its "D1 has rows" answer

let _hasRows = { value: false, checkedAt: 0 };
export function _resetOverflowFlag() { _hasRows = { value: false, checkedAt: 0 }; }

async function hasRows(db) {
  if (Date.now() - _hasRows.checkedAt < FLAG_TTL_MS) return _hasRows.value;
  try {
    const r = await db.prepare('SELECT 1 AS x FROM kv_overflow WHERE exp IS NULL OR exp > ? LIMIT 1')
      .bind(Math.floor(Date.now() / 1000)).first();
    _hasRows = { value: !!r, checkedAt: Date.now() };
  } catch { _hasRows = { value: false, checkedAt: Date.now() }; }
  return _hasRows.value;
}

function decode(text, type) {
  if (text == null) return null;
  const t = typeof type === 'string' ? type : (type && type.type) || 'text';
  if (t === 'json') { try { return JSON.parse(text); } catch { return null; } }
  return text;
}

export function overflowKV(kv, db) {
  if (!kv || !db) return kv;
  return {
    async get(key, type) {
      if (await hasRows(db)) {
        try {
          const r = await db.prepare('SELECT value FROM kv_overflow WHERE key = ? AND (exp IS NULL OR exp > ?)')
            .bind(String(key), Math.floor(Date.now() / 1000)).first();
          if (r) return r.value == null ? null : decode(r.value, type);   // null value = deleted (tombstone)
        } catch { /* fall through to KV */ }
      }
      return kv.get(key, type);
    },
    async put(key, value, opts = {}) {
      try {
        await kv.put(key, value, opts);
      } catch (e) {
        if (!LIMIT.test(String(e && e.message || e))) throw e;
        if (typeof value !== 'string') throw e;                 // binary values stay a KV-only affair
        const ttl = Number(opts.expirationTtl) || 0;
        const exp = opts.expiration ? Number(opts.expiration) : ttl ? Math.floor(Date.now() / 1000) + ttl : null;
        await db.prepare('INSERT OR REPLACE INTO kv_overflow (key, value, exp, at) VALUES (?, ?, ?, ?)')
          .bind(String(key), value, exp, Date.now()).run();
        _hasRows = { value: true, checkedAt: Date.now() };
        return;
      }
      // KV took it, so KV holds the newest value: drop any older overflow copy.
      if (await hasRows(db)) {
        await db.prepare('DELETE FROM kv_overflow WHERE key = ?').bind(String(key)).run().catch(() => {});
      }
    },
    async delete(key) {
      try {
        await kv.delete(key);
        await db.prepare('DELETE FROM kv_overflow WHERE key = ?').bind(String(key)).run().catch(() => {});
      } catch (e) {
        if (!LIMIT.test(String(e && e.message || e))) throw e;
        // KV still holds the old value: a tombstone in D1 hides it until KV accepts writes again.
        await db.prepare('INSERT OR REPLACE INTO kv_overflow (key, value, exp, at) VALUES (?, NULL, ?, ?)')
          .bind(String(key), Math.floor(Date.now() / 1000) + 86400 * 7, Date.now()).run();
        _hasRows = { value: true, checkedAt: Date.now() };
      }
    },
    list: (...a) => kv.list(...a),
    getWithMetadata: (...a) => kv.getWithMetadata(...a),
  };
}

/** env with BRAND_BOT_KV wrapped; every other binding is copied as is. */
export function withOverflow(env) {
  if (!env || !env.BRAND_BOT_KV || !env.KV_OVERFLOW || env.__kvOverflow) return env;
  return { ...env, BRAND_BOT_KV: overflowKV(env.BRAND_BOT_KV, env.KV_OVERFLOW), __kvOverflow: true };
}
