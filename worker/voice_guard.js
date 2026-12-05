/**
 * Ciralia's voice safety layer: an EXCERPT of the production Cloudflare Worker (worker.js),
 * published so the approval logic can be read. It is copied verbatim and is not runnable on its
 * own (the full Worker also holds unrelated products and stays private).
 *
 * The rules it implements:
 *   - A live change needs the exact phrase ("deploy it" / "deploy kar do"), matched against the
 *     MICROPHONE transcript (`user_said`), never against the text the model chose to send.
 *   - A bare "yes" / "haan" is refused with "For a live site I need the exact words."
 *   - Any negation, Latin or Devanagari ("mat", "ruko", "nahi", "don't"), blocks a deploy.
 *   - A request the transcript does not support (the model recalling an earlier ask) is replaced
 *     by what was actually said.
 *   - "rehne do" / "hata do" / "undo" rolls the change back (stage.js: stageRollback).
 */

// ── Phrase, negation and yes matching ─────────────────────────────────────
const norm = s => String(s || '').toLowerCase().replace(/[^a-z ]/g, ' ').replace(/\s+/g, ' ').trim();

// Deliberately strict. "yes" is far too common in speech to ship production on,
// and the glasses mic is 8 kHz beamformed mono in whatever room you're in.
//
// Strict is not the same as brittle, though, and "ship it" turned out to be
// both. Two short lax vowels, an unreleased final /t/, and a liaison into
// "shippit" — the recogniser returned "shape it", then "shipped", then
// शिपेड, and each time the confirmation silently failed to match and the
// utterance was re-planned as a brand new request. The wearer got no
// indication that anything had been misheard at all.
//
// Three changes, in order of how much they help:
//   1. The phrase is configurable. A phrase that survives YOUR accent on YOUR
//      microphone beats any default chosen in the abstract.
//   2. A bounded edit distance absorbs single-phoneme slips. The budget scales
//      with length, which is the real argument for a longer phrase: "shipit" is
//      6 characters and can only afford 1 edit before it starts matching things
//      it shouldn't, while "senditlive" affords 2 comfortably.
//   3. Whatever was actually heard is spoken back. Even when matching fails,
//      the wearer finds out why in one sentence instead of guessing.
function deployPhrase(env) {
  return norm(env?.CIRALIA_DEPLOY_PHRASE || CIRALIA_DEPLOY_PHRASE) || CIRALIA_DEPLOY_PHRASE;
}

/**
 * Extra spellings to accept, comma separated, e.g. "send it life,sent it live".
 * For whatever your phone reliably produces that the edit distance won't reach.
 * These are matched literally, so keep them phrases you would never say.
 */
// Hindi confirmations, built in. All contain the verb "deploy"/"live" plus "kar do"/"karo",
// so none of them occur in ordinary speech any more than "deploy it" does.
// "kardu" and "दीप्लय कर दो" are what Gemini Live's transcription actually wrote for a clearly
// spoken "deploy kar do" (TTS probe, 2026-12-05). Negation is still checked first, so "mat deploy
// kar do" never matches.
const HINDI_DEPLOY_ALTS = ['deploy kar do', 'deploy kardo', 'deploy karo', 'deploy kar dijiye', 'live kar do',
  'deploy kardu', 'deploy kar du'];
const HINDI_DEPLOY_DEVA = /(डि|डी|डे|दि|दी|दे)प्ल[ॉोा]?य\s*(कर\s*दो|करो|कर\s*दीजिए|कर\s*दे)|लाइव\s*कर\s*दो/;

function deployPhraseAlts(env) {
  return String(env?.CIRALIA_DEPLOY_PHRASE_ALT || '')
    .split(',').map(s => norm(s)).filter(Boolean).concat(HINDI_DEPLOY_ALTS);
}

function editDistance(a, b) {
  if (a === b) return 0;
  if (!a.length || !b.length) return Math.max(a.length, b.length);
  let prev = Array.from({ length: b.length + 1 }, (_, i) => i);
  for (let i = 1; i <= a.length; i++) {
    const cur = [i];
    for (let j = 1; j <= b.length; j++) {
      cur[j] = Math.min(
        prev[j] + 1,
        cur[j - 1] + 1,
        prev[j - 1] + (a[i - 1] === b[j - 1] ? 0 : 1),
      );
    }
    prev = cur;
  }
  return prev[b.length];
}

function saidDeployPhrase(text, env) {
  const t = norm(text);
  if (!t && !HINDI_DEPLOY_DEVA.test(String(text || ''))) return false;

  // A passphrase containing a real verb can appear inside a sentence that means
  // the opposite of approval. "don't deploy it", "wait, don't deploy it yet",
  // "no, revert it instead" all contain the phrase. None of them are consent.
  //
  // Given `text`, not `t`: norm() has already turned "don't" into "don t" by
  // then, and there is no negation left in it to find. Tested, and it shipped.
  if (hasNegation(text)) return false;

  const want = deployPhrase(env);
  if (t.includes(want)) return true;
  if (HINDI_DEPLOY_DEVA.test(String(text))) return true;
  if (deployPhraseAlts(env).some(a => t.includes(a))) return true;

  // Slide a window of the same word count across the transcript and compare
  // letters-only. One edit per four characters, capped at two — enough for a
  // swapped vowel or a dropped consonant, not enough to reach a different
  // phrase. Whole-transcript matching is deliberately not done: a long sentence
  // would accumulate enough slack to match almost anything.
  const wantWords = want.split(' ').filter(Boolean);
  const wantJoined = wantWords.join('');

  // Below this, fuzzy matching costs more than it buys and is switched off.
  //
  // Measured on the real transcripts: at 6 letters "shipit" affords one edit,
  // which is not enough to reach "shape it" or "shipped" (two edits each) but
  // IS enough to reach "chip it" and "skip it". So it misses every mishearing
  // that actually happened and accepts two phrases nobody wanted — strictly
  // worse than exact matching. At 10 letters "senditlive" affords two, which
  // reaches "sent it live" and "send it life" and nothing else.
  //
  // Length is what makes tolerance safe. A short passphrase gets exact
  // matching and nothing else.
  if (wantJoined.length < 8) return false;

  const budget = Math.min(2, Math.floor(wantJoined.length / 4));
  if (budget < 1) return false;

  const words = t.split(' ').filter(Boolean);

  // Window sizes n and n-1. The second one exists because liaison is how these
  // phrases actually get misheard: "ship it" is spoken "shippit" and comes back
  // as the single token "shipped"; "deploy it" comes back as "deployed". A
  // fixed n-word window can never see those, because the recogniser emitted
  // one word where the phrase has two.
  for (let size = wantWords.length; size >= Math.max(1, wantWords.length - 1); size--) {
    for (let i = 0; i + size <= words.length; i++) {
      const window = words.slice(i, i + size).join('');
      // A window materially shorter than the phrase is a truncation, not a
      // mishearing, and the edit budget must not be allowed to bridge that.
      // Without this the one-word window matched the bare verb: "deploy" is two
      // deletions from "deployit", so "deploy that page instead" confirmed a
      // production change. A merged token is the same length ("deployed"), a
      // prefix is not.
      if (window.length < wantJoined.length - 1) continue;
      // The opening consonant is the most reliably transcribed part of a
      // phrase, and requiring it costs nothing in recall while removing the
      // near-neighbours that share an ending: "employ it" is two edits from
      // "deploy it" and is not a mishearing of it.
      if (window[0] !== wantJoined[0]) continue;
      if (editDistance(window, wantJoined) <= budget) return true;
    }
  }
  return false;
}
// "don't" and "wait" were missing, and with a passphrase containing a real verb
// that stops being a cosmetic gap: "don't deploy it" contains "deploy it", does
// not contain "no", and would otherwise have sailed straight past cancel into
// confirm. The one sentence most likely to be shouted at a mistake was the one
// that shipped it.
// Apostrophes are dropped rather than turned into spaces, unlike norm(). The
// shared norm() maps "don't" to "don t", so /\bdont\b/ misses and — tested —
// "don't deploy it" sailed past cancel, past the negation guard, and shipped.
const normNeg = s => String(s || '').toLowerCase()
  .replace(/['’]/g, '')
  .replace(/[^a-z ]/g, ' ').replace(/\s+/g, ' ').trim();

// Hindi, in both scripts: the live model writes Hindi in Devanagari or in Latin letters
// depending on the turn, and normNeg() strips Devanagari entirely.
const HINDI_NO_LATIN = /\b(mat|nahi|nahin|ruko|ruk jao|rehne do|rahne do|rehene do|chhodo|chodo|hata do|band karo|abhi nahi|pasand nahi)\b/;
const HINDI_NO_DEVA = /(मत|नहीं|नही|रुको|रुक जाओ|रहने दो|छोड़ो|छोडो|हटा दो|बंद करो|पसंद नहीं)/;
function saidHindiNo(text) {
  const t = String(text || '').toLowerCase();
  return HINDI_NO_LATIN.test(t.replace(/[^a-z ]/g, ' ').replace(/\s+/g, ' ')) || HINDI_NO_DEVA.test(t);
}

// Taking back a live change, in either language. Narrower than saidHindiNo on purpose: "mujhe
// yeh font pasand nahi, check competitors" is a new request, not an undo.
const TAKE_BACK_LATIN = /\b(rehne do|rahne do|rehene do|hata do|hatao|wapas karo|wapas kar do|undo|undo it|roll it back|roll back|rollback|take it back|revert|revert it|put it back)\b/;
const TAKE_BACK_DEVA = /(रहने दो|हटा दो|हटाओ|वापस करो|वापस कर दो)/;
function saidTakeBack(text) {
  const t = String(text || '').toLowerCase();
  return TAKE_BACK_LATIN.test(t.replace(/[^a-z ]/g, ' ').replace(/\s+/g, ' ')) || TAKE_BACK_DEVA.test(t);
}

function saidCancel(text) {
  return /\b(no|not|dont|do not|cancel|stop|wait|hold on|nevermind|never mind|abort|forget it)\b/
    .test(normNeg(text)) || saidHindiNo(text);
}

/**
 * Any negation at all, anywhere in the utterance.
 *
 * Checked independently of saidCancel because the two answer different
 * questions: saidCancel asks "did they ask me to stop", this asks "is there any
 * chance this was not an approval". For a phrase built on a real verb the
 * second question is the one that matters, and the safe answer to an ambiguous
 * utterance is never to ship.
 */
function hasNegation(text) {
  return /\b(dont|do not|not|no|never|cancel|stop|wait|instead|undo|revert|hold on)\b/
    .test(normNeg(text)) || saidHindiNo(text);
}
function saidPlainYes(text) { return /\b(yes|yeah|yep|do it|go ahead|sure|ok|okay)\b/.test(norm(text)); }

// ── Grounding: was this request actually said? ───────────────────────────
function requestIsGrounded(request, heard) {
  const said = contentWords(heard);
  const asked = contentWords(request);
  // Nothing to check against — the transcript is missing, not contradictory.
  if (said.size === 0 || asked.size === 0) return true;

  let hits = 0;
  for (const w of asked) {
    // Substring both ways so "deploying" matches "deploy" and vice versa.
    for (const s of said) {
      if (w === s || w.includes(s) || s.includes(w)) { hits++; break; }
    }
  }
  return hits / asked.size >= 0.3;
}

// ── The confirmation branch of the voice handler (excerpt) ──────────────────
/*
  const repliesToConfirm = !!pending && (
    !!tokenPending ||
    event.confirm === true ||
    saidDeployPhrase(heardText, env) ||
    saidPlainYes(heardText) ||
    saidCancel(heardText)
  );

  if (repliesToConfirm && saidCancel(heardText)) {
    speak = 'Cancelled.';
    // A waiting stage change is on the presenter's screen: "rehne do" takes it off too.
    if (pendingLive && pending.args && pending.args.stage_patch) {
      const r = await stageRollback(env, STAGE_DEPS, { intent: 'rollback', args: {} },
        { ...ctx, heard: String(heardText || '') }).catch(() => null);
      speak = (r && r.speak) || 'Cancelled — nothing went live.';
    }
  } else if (repliesToConfirm && !pendingLive) {
    speak = 'That expired. Ask me again if you still want it.';
  } else if (pendingLive && pending.confirm === 'phrase') {
    // Match against the microphone transcript, NEVER the model's text.
    //
    // Observed failure: the server said "Say ship it to confirm", Gemini
    // rephrased that as its own yes/no question, the wearer answered "Yes",
    // and Gemini then called the tool with text = "ship it" — inventing the
    // passphrase. A production site changed on a plain yes.
    //
    // `user_said` is the raw transcript from the client's microphone. When it
    // is present it is the only thing that counts. Without it we cannot tell
    // consent from paraphrase, so we decline.
    const heard = event.user_said;
    const phrase = deployPhrase(env);
    const spokenPhrase = heard != null
      ? saidDeployPhrase(heard, env)
      : saidDeployPhrase(event.text, env);

    if (spokenPhrase) {
      plan = { ...pending, is_confirmation: true };
    } else if (heard != null && saidDeployPhrase(event.text, env)) {
      // The model said it; the wearer did not.
      //
      // The transcript goes into the sentence for the same reason as the branch
      // below: this fired twice in a row on "ploy it" and "Diploid" and told the
      // wearer nothing about why, so they simply repeated themselves. Naming
      // what the microphone produced turns that into one correction.
      const misheard = String(heard).trim().slice(0, 60);
      console.log(`confirm rejected: model supplied the phrase, mic heard "${misheard}"`);
      speak = misheard
        ? `I heard "${misheard}", not ${phrase}. Say it again — I need it from you, not from the model.`
        : `I need to hear you say ${phrase} yourself.`;
      needsConfirm = true;
    } else if (saidPlainYes(heard ?? event.text) || saidHindiYes(heard ?? event.text)) {
      speak = `For a live site I need the exact words. Say ${phrase}.`;
      needsConfirm = true;                       // keep the window open
    } else {
      // Say what was actually heard.
*/
