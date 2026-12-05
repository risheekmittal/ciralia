package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.ToolDeclarations

/**
 * Does the wearer's own speech actually support this tool call?
 *
 * The worker has enforced this on its own endpoint since the deploy passphrase
 * incident: tool arguments are the MODEL's words, not the wearer's, so anything
 * consequential is checked against `user_said` — the raw microphone transcript.
 * On-device tool calls never reached that check. They go straight from
 * GeminiLiveService into ToolCallRouter and execute.
 *
 * The logged failure:
 *
 *     You: base separate
 *     music {query=Safe and Sound}
 *
 * A song nobody asked for. The mic was picking up the music already playing,
 * the Live model was transcribing that noise as words, and a tool call was
 * manufactured from it. Funny for a song. Not funny for anything that writes.
 *
 * WHY THIS IS NOT JUST THE WORKER'S RULE PORTED OVER
 * --------------------------------------------------
 * The worker compares content words between the request and the transcript.
 * That works when the model is asked to repeat the wearer verbatim. It does not
 * work for music: song titles are mangled by transcription constantly — "Safe
 * and Sound" genuinely can arrive as "base separate" — so requiring the title
 * to survive the round trip would reject real requests all day.
 *
 * So each tool declares what would ANCHOR it instead. A music call is justified
 * by hearing "play" or "song", not by hearing the title. The title can be
 * garbage; the intent cannot be absent. That is the part transcription does not
 * destroy, and the part a hallucination has no reason to contain.
 */
object ToolGuard {

    private const val TAG = "ToolGuard"

    /** Same list as the worker's, so both ends agree on what a content word is. */
    private val STOPWORDS = setOf(
        "the", "a", "an", "and", "or", "but", "is", "are", "was", "were", "be", "to",
        "of", "in", "on", "at", "for", "with", "my", "me", "i", "you", "it", "this",
        "that", "what", "can", "do", "does", "please", "now", "just", "about", "so",
    )

    /**
     * Words that justify a tool firing at all, whatever its arguments say.
     *
     * Deliberately generous — this is a floor, not a classifier. Every one of
     * these is a word a person actually says when they want the thing, and none
     * is a word that turns up in transcribed background audio by chance.
     */
    private val ANCHORS = mapOf(
        ToolDeclarations.MUSIC to setOf(
            "play", "playing", "song", "music", "track", "album", "artist",
            "listen", "put", "pause", "stop", "resume", "skip", "next", "volume",
            "spotify", "youtube",
        ),
        ToolDeclarations.LOOK to setOf(
            "look", "see", "seeing", "camera", "photo", "picture", "read",
            "screen", "this", "that", "here", "front", "showing", "says",
        ),
        // Ciralia is the broad one — status, deploys, content, briefs. Its
        // anchor set cannot be enumerated, so it falls back to lexical overlap,
        // which is exactly what the worker already does for it.
        ToolDeclarations.CIRALIA to emptySet(),
    )

    /**
     * Tools that may run on a missing transcript.
     *
     * `look` is read-only and its worst case is a wasted photo and a shutter
     * click. Anything that plays, writes, deploys or installs is not allowed to
     * proceed on no evidence — a voice tool call with no speech behind it is
     * precisely the bug, not an edge case.
     */
    private val ALLOWED_WITHOUT_SPEECH = setOf(ToolDeclarations.LOOK)

    /** Fraction of the request's content words that must appear in speech. */
    private const val OVERLAP_FLOOR = 0.3

    data class Verdict(val ok: Boolean, val reason: String = "")

    fun check(toolName: String, args: Map<String, Any?>): Verdict {
        val heard = UserSpeech.recent()
        val said = contentWords(heard)

        if (said.isEmpty()) {
            return if (toolName in ALLOWED_WITHOUT_SPEECH) {
                Verdict(true)
            } else {
                Log.w(TAG, "$toolName refused: no transcript to justify it")
                Verdict(false, "I did not hear you ask for that, so I have not done it.")
            }
        }

        // Anchored by intent — the strong signal, and the one that survives a
        // mangled song title.
        val anchors = ANCHORS[toolName].orEmpty()
        if (anchors.isNotEmpty() && said.any { w -> anchors.any { a -> w == a || w.startsWith(a) } }) {
            return Verdict(true)
        }

        // `ciralia`: real speech is enough. The model rewrites short replies into
        // its own words ("doosra wala" -> "Use Playfair Display"; Hinglish arrives
        // in Devanagari), so lexical overlap refused requests the wearer really
        // made. The worker grounds every request against `user_said` itself, acts
        // on the transcript when they differ, and holds live changes to the exact
        // phrase, so the consequential check still happens where it always did.
        if (toolName == ToolDeclarations.CIRALIA) return Verdict(true)

        // Otherwise fall back to the worker's rule: does the request share any
        // real words with what was actually said?
        val asked = contentWords(args.values.joinToString(" ") { it?.toString().orEmpty() })
        if (asked.isEmpty()) return Verdict(true)     // nothing to contradict

        val hits = asked.count { w -> said.any { s -> w == s || w.contains(s) || s.contains(w) } }
        val ratio = hits.toDouble() / asked.size
        if (ratio >= OVERLAP_FLOOR) return Verdict(true)

        Log.w(TAG, "$toolName refused: heard=\"${heard.take(60)}\" args=$args overlap=$ratio")
        return Verdict(false,
            "That did not match what you said, so I have not done it. Ask me again.")
    }

    private fun contentWords(s: String?): Set<String> =
        // Letters of any script, not just a-z: a Devanagari transcript used to strip
        // to nothing and every Hindi request was refused as "no transcript".
        (s ?: "").lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N} ]"), " ").split(Regex("\\s+"))
            .filter { (it.length > 2 || it.any { c -> c.code > 0x7F }) && it !in STOPWORDS }
            .toSet()
}
