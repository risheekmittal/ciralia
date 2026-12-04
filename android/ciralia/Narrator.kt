package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.util.Log

/**
 * Decides which voice says a thing.
 *
 * There are two of them and they sound nothing alike: Gemini Live's native
 * audio, which is the one you are having a conversation with, and Android's
 * TTS, which the app uses for acknowledgements. Before this, deploy stage
 * narration went unconditionally to the phone — so mid-sentence, while you were
 * talking to Ciralia, a completely different voice cut across her to announce
 * "The coding agent is making the change now."
 *
 * Rule: **while a live session is up, Ciralia says everything.** The stage line
 * is injected into the session and spoken in her voice, in order, without
 * interrupting.
 *
 * The exception is anything the live session structurally cannot report:
 * the microphone being dead, the socket failing, the session closing. Those
 * are marked critical and still go to the phone, because a model that is not
 * receiving audio cannot tell you it is not receiving audio.
 */
object Narrator {

    private const val TAG = "Narrator"

    /**
     * Wired by the session view model while a socket is open. Returns true if
     * the line was handed to the live session; false means fall back to the
     * phone. Null when there is no session at all.
     */
    @Volatile var liveSay: ((String) -> Boolean)? = null

    fun attach(sink: (String) -> Boolean) { liveSay = sink }

    fun detach() { liveSay = null }

    /**
     * @param critical true for things the live model cannot know or cannot say.
     *   These always use phone TTS, even mid-conversation, because the
     *   alternative is silence about a broken microphone.
     */
    fun say(text: String, critical: Boolean = false) {
        if (text.isBlank()) return

        if (!critical) {
            val live = liveSay
            if (live != null && runCatching { live(text) }.getOrDefault(false)) {
                Log.d(TAG, "spoken by Ciralia: ${text.take(60)}")
                return
            }
        }
        Log.d(TAG, "spoken by phone${if (critical) " (critical)" else ""}: ${text.take(60)}")
        CiraliaVoice.speak(text)
    }
}
