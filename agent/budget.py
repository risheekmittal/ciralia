"""
agent/budget.py — the ceiling that makes an always-on agent safe to own.

WHY THIS EXISTS BEFORE THE AGENT DOES

An always-on thinker makes far more model calls than 21 crons do. The host is
free; the thinking is not. And the failure mode of an unbounded agent is not a
crash — it is a bill, discovered late.

So the ceiling is written first and checked before every call, not bolted on
after the first surprise. Two thresholds:

  SOFT  → drop to the cheap model. Degraded thinking, still thinking.
  HARD  → stop thinking entirely. The existing crons keep running, which is the
          whole reason nothing was switched off when the agent arrived.

Spend is recorded in the SAME cost_log the rest of the system already uses, in
KV, tagged `caller=agent` — so one number covers workflows and agent alike and
the morning briefing can report it without a second source of truth.

The counter is read-modify-write and not atomic. For a single-process agent
that is exact; if a second consumer ever writes it, a lost update makes the
figure slightly LOW, which is the wrong direction for a safety limit — so the
hard stop is checked against the higher of (KV figure, this process's own
running total).
"""

from __future__ import annotations

import os
import datetime

import requests

CF_API_TOKEN  = os.environ.get("CLOUDFLARE_API_TOKEN", "")
CF_ACCOUNT_ID = os.environ.get("CLOUDFLARE_ACCOUNT_ID", "")
CF_KV_NS      = os.environ.get("KV_NAMESPACE_ID", "")

# The agent's SHARE of the whole-system cap (scripts/gemini_budget.py, ₹500 a
# month across every Gemini caller). $18 was set when the agent was the only
# thing being capped; on its own it was three times the entire system budget.
# $1.50 is ~₹130 — about five routine Flash-Lite turns a day.
SOFT_USD = float(os.environ.get("CIRALIA_MONTHLY_USD_SOFT", "1.0"))
HARD_USD = float(os.environ.get("CIRALIA_MONTHLY_USD_HARD", "1.5"))

# 2026-09-08. The ask was "move 2.5 -> 3.8 Flash if the price is close". It is
# not: 3.8 Flash is $0.75/$3.75 per million against 2.5 Flash's $0.30/$2.50 —
# 2.5x the input cost, on the tier that runs every routine turn.
#
# The table has a better answer in it. 3.5 Flash-Lite is priced IDENTICALLY to
# 2.5 Flash ($0.30/$2.50) and is a generation newer, so the cheap tier moves at
# zero cost. And 3.8 Flash at $0.75/$3.75 is far below 2.5 Pro's $1.25/$10.00,
# so the SMART tier gets both newer and ~60% cheaper per hard turn.
#
# Net: newer models on both tiers, routine spend unchanged, hard-problem spend
# down. Which is the opposite of what a straight 2.5 -> 3.8 swap would have done.
MODEL_CHEAP = os.environ.get("CIRALIA_MODEL_CHEAP", "gemini-3.5-flash-lite")
MODEL_SMART = os.environ.get("CIRALIA_MODEL_SMART", "gemini-3.8-flash")

_local_usd = 0.0


def _key() -> str:
    return f"agent_spend_{datetime.date.today():%Y-%m}"


def _kv_url() -> str:
    return (f"https://api.cloudflare.com/client/v4/accounts/{CF_ACCOUNT_ID}"
            f"/storage/kv/namespaces/{CF_KV_NS}/values/{_key()}")


def _configured() -> bool:
    return bool(CF_API_TOKEN and CF_ACCOUNT_ID and CF_KV_NS)


def spent_this_month() -> float:
    """Higher of the shared figure and this process's own total.

    Never the lower one: an undercount on a safety limit is the failure that
    costs money, and a KV read that quietly returns 0 after an outage would
    hand the agent a fresh budget it has not got.
    """
    if not _configured():
        return _local_usd
    try:
        r = requests.get(_kv_url(),
                         headers={"Authorization": f"Bearer {CF_API_TOKEN}"},
                         timeout=15)
        if r.status_code == 404:
            return _local_usd
        if r.status_code != 200:
            return _local_usd
        return max(float((r.text or "0").strip() or 0), _local_usd)
    except Exception:
        return _local_usd


def _global():
    """The whole-system ledger, or None if it cannot be loaded."""
    try:
        import sys
        here = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "scripts")
        if here not in sys.path:
            sys.path.insert(0, here)
        import gemini_budget
        return gemini_budget
    except Exception:
        return None


def record(usd: float) -> float:
    global _local_usd
    _local_usd += usd
    g = _global()
    if g is not None:
        g.record("agent", usd=usd, caller="agent")
    if not _configured():
        return _local_usd
    total = spent_this_month() + usd
    try:
        requests.put(_kv_url(),
                     headers={"Authorization": f"Bearer {CF_API_TOKEN}",
                              "Content-Type": "text/plain"},
                     params={"expiration_ttl": 5184000},
                     data=f"{total:.4f}", timeout=15)
    except Exception:
        pass
    return total


def verdict(hard_problem: bool = False) -> tuple[str, str, float]:
    """(state, model_to_use, spent). state ∈ ok | degraded | stopped.

    CHEAP BY DEFAULT. The first version returned MODEL_SMART whenever the
    budget was healthy, so every routine observation ran on Pro: $0.0088 a turn,
    which at a 5-minute tick is $2.53/day — $76/month against an $18 ceiling.
    It would have hit the hard stop inside a week and looked like a working
    system until it did.

    A turn that reads five numbers and writes a paragraph does not need the
    expensive model. `hard_problem=True` is for a caller that has a reason,
    and phase 1 never sets it — the observer is not making hard calls yet.
    """
    spent = spent_this_month()
    # agy turns run on the owner's Google AI Pro subscription, not Vertex, so
    # they cost nothing against either ceiling. The daily turn cap still holds.
    if os.environ.get("CIRALIA_REASONER", "").strip().lower() == "agy":
        return "ok", "agy:" + os.environ.get("CIRALIA_AGY_MODEL", "gemini-4-hydrogen-high"), spent
    if spent >= HARD_USD:
        return "stopped", "", spent
    # The system-wide cap outranks the agent's own share: from 90% of it only
    # essential callers run, and the observer is not one of them.
    g = _global()
    if g is not None:
        st, _ = g.state()
        if st in ("stopped", "essential"):
            return "stopped", "", spent
        if st == "lean":
            return "degraded", MODEL_CHEAP, spent
    if spent >= SOFT_USD:
        return "degraded", MODEL_CHEAP, spent
    return "ok", (MODEL_SMART if hard_problem else MODEL_CHEAP), spent
