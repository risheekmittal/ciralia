package com.meta.wearable.dat.externalsampleapps.cameraaccess.gemini

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.AudioRoute
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import java.io.ByteArrayOutputStream

class AudioManager {
    companion object {
        private const val TAG = "AudioManager"
        private const val MIN_SEND_BYTES = 3200 // 100ms at 16kHz mono Int16 = 1600 frames * 2 bytes

        /**
         * Bytes of unbroken digital silence before we call the microphone dead.
         *
         * 16 kHz mono PCM16 is 32,000 B/s, so this is ~6 seconds.
         *
         * It was 2.5s and that was wrong. `setCommunicationDevice` reporting
         * the headset as active is not the same as the SCO link carrying
         * samples: the route settled at 01:45:48.138, capture opened 64 ms
         * later, and the first ~2.5 s of buffers were still zeros while the
         * link warmed up. The wearer was told the microphone was dead and then
         * spoke a sentence that was heard perfectly. A warning that fires when
         * nothing is wrong is worse than no warning, because the next one gets
         * ignored.
         *
         * Six seconds is longer than any SCO warm-up and still shorter than
         * the time it takes to repeat yourself twice and wonder.
         */
        private const val DEAD_MIC_BYTES = 192_000L

        /** How long after the last played chunk the mic is still presumed muted. */
        private const val PLAYBACK_GRACE_MS = 1_500L

        private fun isAllZero(buf: ByteArray, len: Int): Boolean {
            for (i in 0 until len) if (buf[i].toInt() != 0) return false
            return true
        }
    }

    var onAudioCaptured: ((ByteArray) -> Unit)? = null

    /**
     * Fired once per session when the microphone is delivering pure silence,
     * which in practice means background mic access was refused. Wired by the
     * session so the wearer is told, rather than left talking to nothing.
     */
    var onMicDead: (() -> Unit)? = null

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var captureThread: Thread? = null
    @Volatile
    private var isCapturing = false
    private val accumulatedData = ByteArrayOutputStream()
    private val accumulateLock = Any()

    /** When the far end last sent us audio. See the silence check in startCapture. */
    @Volatile private var lastPlaybackAtMs = 0L

    @SuppressLint("MissingPermission")
    fun startCapture() {
        if (isCapturing) return

        // Before AudioRecord exists, not after.
        //
        // The source is bound to a route at construction, so a recorder created
        // while the communication device is still the handset keeps reading the
        // handset even once SCO comes up a second later.
        val route = if (com.meta.wearable.dat.externalsampleapps.cameraaccess.settings.SettingsManager.useGlassesMic)
            AudioRoute.toGlasses() else AudioRoute.toPhone()

        val bufferSize = AudioRecord.getMinBufferSize(
            GeminiConfig.INPUT_AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            GeminiConfig.INPUT_AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize
        )

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(GeminiConfig.OUTPUT_AUDIO_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(
                AudioTrack.getMinBufferSize(
                    GeminiConfig.OUTPUT_AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ) * 2
            )
            .build()

        audioRecord?.startRecording()
        audioTrack?.play()
        isCapturing = true
        Log.d(TAG, "capture source: ${AudioRoute.activeName} (route=$route)")

        synchronized(accumulateLock) {
            accumulatedData.reset()
        }

        captureThread = Thread({
            val buffer = ByteArray(bufferSize)
            var tapCount = 0
            var silentBytes = 0L
            var deadMicReported = false

            while (isCapturing) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: break
                if (read > 0) {
                    tapCount++

                    // Distinguish "nobody spoke" from "the microphone is not
                    // actually giving us audio".
                    //
                    // Denied background mic access does not fail. read()
                    // returns the full buffer and every sample is zero, which
                    // is byte-for-byte identical to a silent room — so the
                    // session waits politely for speech that can never arrive
                    // and the wearer is told nothing at all. That is absent
                    // data presented as a fact, and it is the one thing this
                    // system is not allowed to do.
                    //
                    // A real room is never digitally silent: even a quiet one
                    // has a noise floor. Exactly-zero for seconds on end means
                    // the samples are synthetic.
                    // SCO is not full duplex in practice. While Ciralia's own
                    // voice is coming back through the glasses, the microphone
                    // path is suppressed and returns exact zeros — so a
                    // twenty-second answer looks identical to a dead mic. It
                    // fired at 01:56:29 during a reply the wearer could hear
                    // perfectly well.
                    //
                    // Silence only counts when nothing is being played at us.
                    val quietFarEnd = System.currentTimeMillis() - lastPlaybackAtMs > PLAYBACK_GRACE_MS

                    if (isAllZero(buffer, read) && quietFarEnd) {
                        silentBytes += read
                        if (!deadMicReported && silentBytes > DEAD_MIC_BYTES) {
                            deadMicReported = true
                            Log.w(TAG, "microphone returned ${silentBytes}B of pure silence — " +
                                "no real audio is reaching the session")
                            onMicDead?.invoke()
                        }
                    } else {
                        silentBytes = 0
                    }

                    synchronized(accumulateLock) {
                        accumulatedData.write(buffer, 0, read)
                        if (accumulatedData.size() >= MIN_SEND_BYTES) {
                            val chunk = accumulatedData.toByteArray()
                            accumulatedData.reset()
                            if (tapCount <= 3) {
                                Log.d(TAG, "Sending chunk: ${chunk.size} bytes (~${chunk.size / 32}ms)")
                            }
                            onAudioCaptured?.invoke(chunk)
                        }
                    }
                }
            }
        }, "audio-capture").also { it.start() }

        Log.d(TAG, "Audio capture started (16kHz mono PCM16)")
    }

    fun playAudio(data: ByteArray) {
        if (!isCapturing || data.isEmpty()) return
        lastPlaybackAtMs = System.currentTimeMillis()
        audioTrack?.write(data, 0, data.size)
    }

    fun stopPlayback() {
        audioTrack?.pause()
        audioTrack?.flush()
        audioTrack?.play()
    }

    fun stopCapture() {
        if (!isCapturing) return
        isCapturing = false

        captureThread?.join(1000)
        captureThread = null

        // Flush remaining accumulated audio
        synchronized(accumulateLock) {
            if (accumulatedData.size() > 0) {
                val chunk = accumulatedData.toByteArray()
                accumulatedData.reset()
                onAudioCaptured?.invoke(chunk)
            }
        }

        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null

        audioTrack?.stop()
        audioTrack?.release()
        audioTrack = null

        // Always, and after the recorder is released. Leaving the phone in
        // MODE_IN_COMMUNICATION with the headset claimed makes every later
        // phone call and every other app's audio behave strangely, and the
        // cause would be several hours away from the symptom.
        AudioRoute.restore()

        Log.d(TAG, "Audio capture stopped")
    }
}
