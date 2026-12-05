package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

/**
 * What the WEARER actually said, from Gemini's input transcription — never the
 * model's own words.
 *
 * This exists because of a real failure. Ciralia asked for a literal passphrase
 * before touching a production site. Gemini rephrased that into its own yes/no
 * question, the wearer answered "Yes", and Gemini then called the tool with the
 * passphrase as its argument — manufacturing consent on their behalf. The
 * deploy went out on a plain yes.
 *
 * The tool arguments are the model's words and cannot be trusted as evidence of
 * consent. The transcript is the microphone's. Confirmation is matched against
 * this.
 *
 * ── The bug this version fixes ──────────────────────────────────────────────
 *
 * The buffer used to hold thirty seconds of everything, concatenated with no
 * separator and reset only after a thirty-second silence. Three consecutive
 * utterances therefore fused:
 *
 *     "deploy"  +  "Keep 98."  ->  "deployKeep 98."
 *
 * which is what the wearer was read back, and which matched nothing. Then the
 * next attempt appended to it, producing "deployKeep 98.deploy It." — and THAT
 * contained "deploy it" as a substring, so the third try "worked" for a reason
 * unrelated to what was said. A confirmation gate that fails twice and then
 * passes by accident is worse than one that simply fails.
 *
 * Speech arrives as fragments of one utterance a few hundred milliseconds
 * apart. A gap materially longer than that is a new utterance, not more of the
 * old one, so it starts fresh. Matching is done against the current utterance
 * alone — "deploy it" has to be said, not assembled out of history.
 */
object UserSpeech {

    /**
     * A silence this long ends the utterance.
     *
     * Streaming ASR emits fragments 100–500 ms apart within a sentence. Two and
     * a half seconds is far outside that and far inside the gap between two
     * things a person says deliberately.
     */
    private const val UTTERANCE_GAP_MS = 2_500L

    /** After this, even the current utterance is too old to act on. */
    private const val STALE_MS = 30_000L

    private const val MAX_CHARS = 600

    private val buffer = StringBuilder()
    @Volatile private var lastAppendAt = 0L

    @Synchronized
    fun append(text: String) {
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()

        if (now - lastAppendAt > UTTERANCE_GAP_MS) buffer.setLength(0)
        lastAppendAt = now

        // Gemini's fragments usually carry their own leading space, but not
        // always — and "deploy" + "it" silently becoming "deployit" is the
        // difference between a confirmation matching and not.
        if (buffer.isNotEmpty() &&
            !buffer.last().isWhitespace() &&
            !text.first().isWhitespace() &&
            text.first().isLetterOrDigit()
        ) {
            buffer.append(' ')
        }

        buffer.append(text)
        if (buffer.length > MAX_CHARS) buffer.delete(0, buffer.length - MAX_CHARS)
    }

    /** The utterance in progress, or "" if it has gone stale. */
    @Synchronized
    fun current(): String {
        if (System.currentTimeMillis() - lastAppendAt > STALE_MS) return ""
        return buffer.toString().trim()
    }

    /**
     * The last finished utterance, kept briefly after the turn boundary.
     *
     * Live often ends a turn on a spoken "On it." and sends the tool call a few
     * seconds later, after endUtterance() has already emptied the buffer. The
     * guard then saw no transcript and refused a request the wearer had just made
     * ("deploy." heard, call 8 s later, refused). clear() still wipes this, so a
     * deploy or rollback that has been acted on can never confirm a later one.
     */
    private const val LAST_GRACE_MS = 12_000L
    private var lastUtterance = ""
    @Volatile private var lastUtteranceAt = 0L

    /** What was said recently: the utterance in progress, else the one that just ended. */
    @Synchronized
    fun recent(): String {
        val now = current()
        if (now.isNotEmpty()) return now
        return if (System.currentTimeMillis() - lastUtteranceAt <= LAST_GRACE_MS) lastUtterance else ""
    }

    /**
     * Called at a real turn boundary, which is more reliable than any timeout.
     * The next thing the wearer says starts a new utterance regardless of how
     * quickly they say it.
     */
    @Synchronized
    fun endUtterance() {
        val said = buffer.toString().trim()
        if (said.isNotEmpty() && System.currentTimeMillis() - lastAppendAt <= STALE_MS) {
            lastUtterance = said
            lastUtteranceAt = System.currentTimeMillis()
        }
        buffer.setLength(0)
        lastAppendAt = 0
    }

    /** Burn everything, including the grace copy: used once a change has been acted on. */
    @Synchronized
    fun clear() {
        buffer.setLength(0)
        lastAppendAt = 0
        lastUtterance = ""
        lastUtteranceAt = 0
    }
}
