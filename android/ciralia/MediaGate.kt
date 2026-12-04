package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Is something playing out of the speakers right now?
 *
 * `CiraliaVoice.isSpeaking` already stops Ciralia's own TTS being transcribed
 * back as wearer speech. Music is the same problem and was not covered: the
 * song plays through the glasses, the glasses microphone hears it, Gemini Live
 * transcribes it as words, and a tool call gets built out of the result. The
 * logged case — `You: base separate` → `music {query=Safe and Sound}` — is a
 * lyric being heard as an instruction.
 *
 * ToolGuard catches what gets through. This stops it being generated: nothing
 * that the phone itself is playing reaches the model as speech.
 *
 * WHY THIS IS NARROW, AND MUST STAY NARROW
 * ----------------------------------------
 * The first version gated on `isMusicActive()` alone. That is wrong, and wrong
 * in a way worth recording: it is true for playback started by anything, so
 * opening Spotify by hand and then double-tapping to talk gave a session that
 * announced "Listening" and then dropped every chunk. Silence that looks like
 * attention is the failure this whole project keeps closing, and muting the
 * microphone to prevent echo would have reintroduced it — while also removing
 * the ability to say "pause" or "what song is this" over playback, which is one
 * of the more obviously useful things to say to glasses.
 *
 * So the gate only applies to playback CIRALIA ITSELF started, and only for a
 * short window afterwards. That window exists because MusicTool hands the audio
 * link over and closes the session 1.2 seconds later — this covers the gap
 * before that lands, and nothing else. Music you started is your business.
 */
object MediaGate {

    private const val TAG = "MediaGate"

    /** Long enough to matter for battery, short enough to feel immediate. */
    private const val CACHE_MS = 400L

    /**
     * How long after Ciralia starts playback the microphone stays gated.
     *
     * MusicTool closes the session 1.2s after handing off the audio link. Five
     * seconds covers that plus a slow close, and expires long before anyone
     * would reopen a session to talk over the music they just asked for.
     */
    private const val ECHO_WINDOW_MS = 5_000L

    @Volatile private var audio: AudioManager? = null
    @Volatile private var cachedAt = 0L
    @Volatile private var cached = false

    /** When Ciralia last started playback itself. */
    @Volatile private var startedAt = 0L

    /** Called by MusicTool the moment it hands the audio link to a player. */
    fun ciraliaStartedPlayback() {
        startedAt = System.currentTimeMillis()
        Log.d(TAG, "gating the mic for ${ECHO_WINDOW_MS}ms — playback we started")
    }

    fun init(context: Context) {
        if (audio != null) return
        audio = context.applicationContext
            .getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        Log.d(TAG, "media gate ready (audio=${audio != null})")
    }

    /**
     * True while the device is playing audio.
     *
     * Returns false when uninitialised rather than true: failing closed here
     * would mute the microphone permanently on a setup mistake, which is a far
     * worse outcome than the noise this is meant to filter.
     */
    val isPlaying: Boolean
        get() {
            // Outside the window this is somebody else's music, and the wearer
            // is allowed to talk over it.
            if (System.currentTimeMillis() - startedAt > ECHO_WINDOW_MS) return false
            val am = audio ?: return false
            val now = System.currentTimeMillis()
            if (now - cachedAt < CACHE_MS) return cached
            cached = try { am.isMusicActive } catch (e: Throwable) { false }
            cachedAt = now
            return cached
        }
}
