"""
agent/toolstats.py — what each tool has actually been like to use.

THE GAP THIS FILLS

registry.py says what a tool IS: its summary, inputs, side effects, whether it
has a dry-run. That is a static description, and it is enough to choose a tool
the first time and never enough to choose well the tenth.

What is missing is experience. Does this tool usually work? How long does it
take? When it fails, how does it fail? And the one that actually matters:
when the agent drew a conclusion from this tool, was that conclusion right?

Without that, every turn is the agent's first day. With it, "read_baselines has
returned 'no snapshot for today' on 4 of the last 5 calls" is a fact the agent
can act on — and it is the difference between a tool list and a toolbox someone
has used.

WHY IT LIVES IN KV AND NOT IN A FILE

The box is disposable; the experience is not. Rebuild the VM tomorrow and the
agent should still know that a tool is slow, or that its last three calls
failed. KV is already the shared source of truth, and the dashboard can read
this without the agent being awake.

WHAT IT DELIBERATELY DOES NOT DO

It does not score tools, rank them, or feed a multiplier into anything. It
records. Turning experience into preference is a scoring decision, and scoring
in this system belongs to auto_pick — which is off limits.
"""

from __future__ import annotations

import os
import json
import datetime

import requests

CF_API_TOKEN  = os.environ.get("CLOUDFLARE_API_TOKEN", "")
CF_ACCOUNT_ID = os.environ.get("CLOUDFLARE_ACCOUNT_ID", "")
CF_KV_NS      = os.environ.get("KV_NAMESPACE_ID", "")
KV_KEY        = "agent_tool_stats"

# Enough to see a trend, few enough that the record stays small and a very old
# failure does not haunt a tool that has been fine for a month.
KEEP_RECENT = 10


def _url() -> str:
    return (f"https://api.cloudflare.com/client/v4/accounts/{CF_ACCOUNT_ID}"
            f"/storage/kv/namespaces/{CF_KV_NS}/values/{KV_KEY}")


def _configured() -> bool:
    return bool(CF_API_TOKEN and CF_ACCOUNT_ID and CF_KV_NS)


def load() -> dict:
    if not _configured():
        return {}
    try:
        r = requests.get(_url(), headers={"Authorization": f"Bearer {CF_API_TOKEN}"},
                         timeout=20)
        return r.json() if r.status_code == 200 else {}
    except Exception:
        return {}


def save(stats: dict) -> bool:
    if not _configured():
        return False
    try:
        r = requests.put(_url(),
                         headers={"Authorization": f"Bearer {CF_API_TOKEN}",
                                  "Content-Type": "application/json"},
                         data=json.dumps(stats), timeout=20)
        return r.status_code in (200, 201)
    except Exception:
        return False


def record_turn(ledger: list[dict], trustworthy: bool,
                cited_tools: set[str] | None = None) -> dict:
    """Fold one turn's ledger into the running per-tool record.

    `trustworthy` comes from verify.py. A turn whose account did not match the
    ledger still counts its CALLS — those happened, and the wrapper saw them —
    but is counted separately under `turns_untrusted`, because a tool being
    reliable and the agent describing it honestly are different properties and
    pooling them would hide the second.
    """
    stats = load()
    now = datetime.datetime.now(datetime.timezone.utc)\
        .isoformat(timespec="seconds").replace("+00:00", "Z")
    cited_tools = cited_tools or set()

    for entry in ledger:
        name = entry.get("tool")
        if not name:
            continue
        rec = stats.setdefault(name, {
            "calls": 0, "failures": 0, "cited": 0, "turns_untrusted": 0,
            "ms_recent": [], "recent_errors": [], "first_seen": now,
        })
        rec["calls"] += 1
        rec["last_seen"] = now
        rec["ms_recent"] = (rec.get("ms_recent") or [])[-(KEEP_RECENT - 1):] \
            + [entry.get("ms", 0)]
        if not entry.get("ok"):
            rec["failures"] += 1
            rec["recent_errors"] = (rec.get("recent_errors") or [])[-(KEEP_RECENT - 1):] \
                + [{"at": now, "error": str(entry.get("error"))[:200]}]
        if name in cited_tools:
            # The agent drew a conclusion from this call. Counting it separately
            # is what later lets "how often is this tool USED" be distinguished
            # from "how often does it change what the agent thinks" — a tool
            # called every turn and never cited is a habit, not a source.
            rec["cited"] += 1
        if not trustworthy:
            rec["turns_untrusted"] += 1

    save(stats)
    return stats


def summarise(stats: dict | None = None) -> dict:
    """Per-tool experience, in the shape the agent reads."""
    stats = stats if stats is not None else load()
    out = {}
    for name, rec in (stats or {}).items():
        calls = rec.get("calls", 0) or 0
        ms = rec.get("ms_recent") or []
        errs = rec.get("recent_errors") or []
        out[name] = {
            "calls": calls,
            "success_rate": round(1 - (rec.get("failures", 0) / calls), 3) if calls else None,
            "typical_ms": int(sorted(ms)[len(ms) // 2]) if ms else None,
            # How often a call actually changed what the agent concluded.
            "cited_rate": round(rec.get("cited", 0) / calls, 3) if calls else None,
            "last_error": errs[-1] if errs else None,
            "last_seen": rec.get("last_seen"),
        }
    return out
