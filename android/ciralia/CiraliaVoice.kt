package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale

/**
 * Speech for Ciralia.
 *
 * Two things the default TextToSpeech setup gets wrong for glasses:
 *
 * 1. It picks whatever voice is first, which on most devices is the small
 *    on-device "compact" voice — thin and synthetic through open-ear speakers.
 *    We pick the highest quality installed voice instead.
 *
 * 2. It says nothing until the network round trip finishes. A Ciralia call
 *    takes 2-7 seconds, during which the wearer has no idea whether anything
 *    heard them. [acknowledge] speaks immediately so the gesture always has an
 *    audible effect.
 */
object CiraliaVoice {

    private const val TAG = "CiraliaVoice"

    /** Slightly slower than default: 8 kHz open-ear speakers blur fast speech. */
    private const val RATE = 0.95f
    private const val PITCH = 1.0f

    private var tts: TextToSpeech? = null
    @Volatile private var ready = false

    /**
     * True while Ciralia is talking.
     *
     * The live session's microphone is open at the same time as these speakers,
     * both on the same pair of glasses, so without this every word Ciralia says
     * is transcribed back as something the wearer said. That matters more than
     * it sounds: the confirmation gate matches phrases against the wearer's
     * transcript, and a self-heard "say ship it to confirm" would put the
     * passphrase into it.
     */
    @Volatile private var speaking = false
    val isSpeaking: Boolean get() = speaking

    fun init(context: Context, onReady: (() -> Unit)? = null) {
        if (tts != null) return
        tts = TextToSpeech(context) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (!ready) {
                Log.e(TAG, "TTS init failed ($status) — nothing will be audible")
                return@TextToSpeech
            }
            tts?.apply {
                setSpeechRate(RATE)
                setPitch(PITCH)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)          // A2DP → glasses
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                pickBestVoice(this)
                setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { speaking = true }
                    override fun onDone(utteranceId: String?) { speaking = false }
                    @Deprecated("required override")
                    override fun onError(utteranceId: String?) { speaking = false }
                    override fun onError(utteranceId: String?, errorCode: Int) { speaking = false }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) { speaking = false }
                })
            }
            onReady?.invoke()
        }
    }

    /**
     * Highest quality English voice available.
     *
     * Android exposes a quality score per voice; the network ones are markedly
     * better than the bundled compact ones and are what people recognise as the
     * "good" Google voice. We prefer quality first, then network, then a female
     * en-GB/en-US voice as a tiebreak simply because those tend to be the most
     * fully realised on stock installs.
     */
    private fun pickBestVoice(engine: TextToSpeech) {
        val voices: Set<Voice> = runCatching { engine.voices }.getOrNull() ?: return
        val english = voices.filter { it.locale.language == Locale.ENGLISH.language }
        if (english.isEmpty()) return

        val best = english.sortedWith(
            compareByDescending<Voice> { it.quality }
                .thenByDescending { it.name.contains("network", ignoreCase = true) }
                .thenBy { it.latency }
                .thenByDescending { it.name.contains("-x-", ignoreCase = true) }
        ).firstOrNull() ?: return

        val result = engine.setVoice(best)
        Log.d(TAG, "voice=${best.name} quality=${best.quality} latency=${best.latency} " +
                   "network=${best.isNetworkConnectionRequired} set=$result")
        Log.d(TAG, "alternatives: " + english.sortedByDescending { it.quality }
            .take(6).joinToString { "${it.name}(q${it.quality})" })
    }

    /**
     * Immediate, before any network call. The wearer needs to know the gesture
     * landed — silence for five seconds is indistinguishable from a dead app.
     */
    fun acknowledge(text: String = "One moment") {
        speak(text, flush = true, id = "ciralia-ack")
    }

    fun speak(text: String, flush: Boolean = true, id: String = "ciralia") {
        val engine = tts
        if (engine == null || !ready) {
            Log.w(TAG, "not ready, dropping: ${text.take(60)}")
            return
        }
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        // Set before the call, not in onStart: the listener fires on a binder
        // thread a few tens of milliseconds later, and the mic gate has to be
        // closed by the time the first syllable reaches the speakers.
        speaking = true
        val result = engine.speak(text, mode, Bundle(), id)
        if (result != TextToSpeech.SUCCESS) speaking = false
    }

    fun shutdown() {
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        ready = false
    }
}
