# Ciralia

**Your operator, in your language.** Ciralia is a voice-first AI operator for small founders.
You talk to it in Hindi, English or Hinglish while you work (on a client call, at your desk, with
Ray-Ban Meta glasses on), and it changes your live website, opens the pull request, and takes it
back with one word. Nothing reaches production unless you say the exact words.

Built for **Build with Google Gemini** (Hack2skill), December 2026.

**[Try the interactive demo →](https://risheekmittal.github.io/ciralia/)** walk through the real run, and check whether a line would ship using Ciralia's own code.

## What works today

### See it working (real footage, 6 Dec 2026, 7:31–7:33 PM IST)

Ciralia needs a voice, a phone and a Mac on the same session, so it can't be operated from a link.
This is one unedited run on the live site, from the demo video
([watch it on YouTube](https://youtu.be/XJ0f8T_ywMg)):

| | |
|---|---|
| ![Layout](docs/proof/01.jpg) | ![Compare](docs/proof/02.jpg) |
| **1.** *"Pull up my phone, the session and my website"*: phone mirror · Ciralia's session feed · the live site, arranged in ~5 s | **2.** *"Analyze the competitor… find a better font"* (pointing at the heading): three fonts rendered on the real page, desktop and phone, next to two competitors, with the real visitor split (45% of 718 sessions on phones, Microsoft Clarity) |
| ![Preview](docs/proof/03.jpg) | ![PR open](docs/proof/04.jpg) |
| **3.** *"Pehla wala"*: option 1 previewed on the site for the presenter only, plus a phone-width view | **4.** *"Deploy kar do"*: live for every visitor, and a pull request opens on the site's repository |
| ![PR closed](docs/proof/05.jpg) | |
| **5.** *"Rehne do"*: the change is gone for every visitor and the pull request is closed | |


The demo video's first act is real footage of this flow on a live site
([switchwithai.com](https://www.switchwithai.com)):

1. **Point.** Rest the cursor on part of your site for a second: the Chrome extension hands that element to Ciralia (on your own allowlisted sites, in presenter mode only), and a green outline shows what was sent.
2. **Ask, in Hinglish.** *"Ciralia, isko dekho. Competitors check karo aur iske liye better font dhoondo."*
   Gemini proposes three options, each rendered on the real page **on desktop and on a phone**,
   next to two competitors' pages, with a reason drawn from the site's real visitors (the
   phone/desktop split from Microsoft Clarity, stated only when there is enough data).
3. **Pick.** *"Doosra wala"* (the second one) previews it **on your screen only**.
4. **Veto.** *"Ruko"* (wait) takes the preview off. A bare *"haan"* (yes) is refused:
   *"For a live site I need the exact words."*
5. **Approve.** *"Deploy kar do"* makes the CSS change live for every visitor and opens a pull
   request on the site's repository.
6. **Undo.** *"Rehne do, mujhe pasand nahi aaya"* (never mind, I don't like it) removes it for every
   visitor and closes the pull request.

Around that, the always-on side runs on its own: a morning brief on Telegram, Google Ads change
proposals that wait for an Approve tap, a weekly security watch, and a heads-up a few minutes
before a client call on your calendar.

## Architecture

```mermaid
flowchart LR
  subgraph You
    M[Phone mic / Ray-Ban Meta glasses]
    C[Chrome: element under the cursor]
  end
  subgraph Voice
    L[Gemini Live<br/>native audio on Vertex AI<br/>Hindi · English · Hinglish]
  end
  subgraph Worker[Cloudflare Worker]
    G[Safety layer<br/>transcript-matched approval<br/>negation guard · one-word undo]
    S[Stage<br/>options · preview · live patch]
    P[Gemini on Vertex AI<br/>options, grounded research]
  end
  subgraph Agents[ADK agents]
    R[Root agent → growth operator,<br/>ads analyst, researcher]
  end
  subgraph Tools
    GH[GitHub pull requests]
    SITE[Live site loader<br/>read-only patch.js]
    ADS[Google Ads approvals]
    CAL[Calendar · Gmail · Clarity · GA4]
  end
  M --> L -->|tool call + mic transcript| G --> S
  C --> S
  S --> P
  S --> SITE
  S --> GH
  R --> ADS
  R --> CAL
```

| Part | Where | Status |
|---|---|---|
| Gemini Live session: native audio over Vertex AI, tools, barge-in | `android/gemini/` | Live |
| Ciralia on the phone: Vertex token, tool calls, deploy watch, triggers | `android/ciralia/` | Live |
| Stage: options, preview, live patch, PR, rollback | `worker/stage.js` | Live |
| Safety layer (approval phrase, negation, grounding) | `worker/voice_guard.js` (excerpt) | Live |
| Client-call heads-up | `worker/headsup.js` | Live |
| Mac stage: one-command setup, window tiling, phone mirror, a status card that moves out of the way of whatever you point at | `mac/` | Live |
| KV storage that overflows to D1 instead of failing at the free daily write limit | `worker/kv_overflow.js` | Live |
| Chrome extension (element under the cursor) | `chrome-extension/` | Live |
| ADK multi-agent (root + growth operator, ads analyst, researcher with Google Search) | `agent/reasoner.py` | Live, on a VM |
| ADK agents on Vertex AI Agent Engine, inside Gemini Enterprise | | By 18 Dec |
| "Fix slide 4", "what should I do today", "while you were away" | `docs/act2-mockups/` (mockups) | By 18 Dec |

## Run the tests

Needs Node 20 or later. No accounts, keys or network.

```sh
./scripts/test-stage.sh          # the stage: pick → ruko → re-pick → deploy → rehne do, CSS safety, Hindi words
cd worker && node --test headsup.test.mjs kv_overflow.test.mjs
```

`test-stage.sh` copies the stage into a scratch directory with a stub browser, because the
module imports Cloudflare's Playwright binding, which only exists inside a Worker.

## What judges can try

- **Run the tests above.** They walk the whole spoken flow, including the veto sequence from the video.
- **See what visitors get.** `curl "https://ciralia.com/api/patch.js?site=switchwithai&css=1"`
  returns the CSS that is live right now (empty when nothing is). The loader is read-only: there is
  no way to write through it.
- **See that the stage is locked.** Every stage and voice endpoint answers 401 without the owner's token:
  `curl -i https://ciralia.com/api/stage/state`
- **Every screen shows what Ciralia understood, not the raw transcript.** The transcript still
  travels to the Worker, because approvals are matched against it.
- **Read the safety layer.** `worker/voice_guard.js` is the code that decides whether something you said
  counts as an approval.
- **Open the Act 2 mockups** in `docs/act2-mockups/` (open any `.html` in Chrome; Space replays).

## Security

- Every stage and voice endpoint needs a bearer token held only by the owner's devices. The public
  pieces are the read-only patch loader and empty page shells that show nothing without the token.
- An approval is matched against the **microphone transcript**, never against text the model wrote,
  so the model cannot approve on your behalf. Any negation blocks a deploy; a plain yes is refused.
- A change is first a preview only the presenter can see. Live changes are CSS only, scoped to one
  element, stripped of scripts and of any URL except Google Fonts. At most 4 live changes an hour,
  and a deploy window closes 180 seconds after the pick.
- The pull request is opened with a GitHub token limited to the site's repository.
- This repository holds no keys. `Secrets.kt` (Android) and the Worker's secrets are not included.

## Notes

- The Android client is built on [VisionClaw](https://github.com/Intent-Lab/VisionClaw) and the
  Meta Wearables Device Access Toolkit. `android/gemini/` is VisionClaw's Gemini Live session code as
  modified for Ciralia (Vertex AI instead of an API key, Hindi/English/Hinglish, transcript-matched
  approvals); `android/ciralia/` is Ciralia's own code. Building the app needs that project, Meta's
  developer terms, and a `Secrets.kt` made from `android/Secrets.kt.example`.
- `worker/voice_guard.js` is copied from the production Worker, which also runs unrelated products
  and stays private.
