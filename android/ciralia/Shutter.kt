package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * A camera-shutter click, played into the glasses.
 *
 * Not [android.media.MediaActionSound]. That routes to STREAM_SYSTEM_ENFORCED,
 * which is the phone's own speaker by design — it exists so a phone in a pocket
 * cannot photograph someone silently. Here the phone IS in a pocket, and the
 * person who needs to hear it is wearing the glasses, so the sound has to go
 * out over A2DP as ordinary media.
 *
 * Synthesised rather than shipped as an asset: it is two short filtered noise
 * bursts, which is what a shutter is, and it keeps the APK free of a sound file
 * whose licence someone would eventually have to check.
 */
object Shutter {

    private const val TAG = "Shutter"
    private const val RATE = 44100

    /** Fire and forget. Safe to call from any thread; never throws. */
    fun click() {
        thread(name = "ciralia-shutter") {
            try { play(render()) } catch (e: Throwable) { Log.w(TAG, "shutter failed: ${e.message}") }
        }
    }

    /**
     * Two clicks 90 ms apart — mirror up, mirror down. A single click reads as
     * a UI beep; the pair is unmistakably a camera, which is the point: the
     * wearer should never be unsure whether a photo was taken.
     */
    private fun render(): ShortArray {
        val gapSamples = (RATE * 0.09).toInt()
        val first = burst(0.012, 2400.0, 1.0)
        val second = burst(0.020, 1500.0, 0.8)
        val out = ShortArray(gapSamples + second.size)
        first.copyInto(out, 0)
        second.copyInto(out, gapSamples)
        return out
    }

    /** A decaying tone with a hard attack: click, not beep. */
    private fun burst(seconds: Double, hz: Double, gain: Double): ShortArray {
        val n = (RATE * seconds).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / RATE
            val envelope = exp(-t * 260.0)
            val tone = sin(2 * PI * hz * t)
            val grit = sin(2 * PI * hz * 2.7 * t) * 0.35
            out[i] = (Short.MAX_VALUE * 0.55 * gain * envelope * (tone + grit) / 1.35).toInt().toShort()
        }
        return out
    }

    private fun play(samples: ShortArray) {
        val minBuf = AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build())
            .setBufferSizeInBytes(maxOf(minBuf, samples.size * 2))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(samples, 0, samples.size)
        track.play()
        // MODE_STATIC plays from its own buffer, so wait it out before release.
        Thread.sleep((samples.size * 1000L / RATE) + 120)
        track.runCatching { stop(); release() }
    }
}
