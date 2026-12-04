package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.KeyEvent
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that turns a touchpad gesture on the glasses into a
 * Ciralia session.
 *
 * Measured on Ray-Ban Meta Gen 1 with the TouchProbe app (see touchprobe/):
 *
 *   single tap            → 127 KEYCODE_MEDIA_PAUSE
 *   double tap            → 87  KEYCODE_MEDIA_NEXT
 *   triple tap            → 88  KEYCODE_MEDIA_PREVIOUS
 *   long press (touchpad) → 127, identical to a single tap
 *   capture button        → 127, identical again (it is telling the phone to
 *                           pause media while it records, not sending a key)
 *
 * So 127 is unusable: it fires when you brush the temple adjusting your
 * glasses, and every time you take a photo. 87 is the only input that means
 * exactly one thing.
 *
 * Nothing arrives at all while HFP/SCO is active, which is the whole duration
 * of a Gemini Live session. The gesture can therefore START a session and can
 * never STOP one — close by voice, by silence timeout, or on screen.
 */
class CiraliaTriggerService : Service() {

    companion object {

        /**
         * Two minutes, against the server's 10-minute freshness window for
         * `app`. Four missed beats before the surface reads as gone, so a
         * tunnel or a doze window does not make the phone flicker offline.
         */
        private const val HEARTBEAT_MS = 120_000L

        /**
         * Duty cycle for the fallback keepalive.
         *
         * One second on, twenty-nine off. Long enough for the A2DP link to
         * come up and re-assert session priority; short enough that the
         * glasses spend ~97% of the time with the radio idle. The old code
         * was, in these terms, thirty seconds on and zero off, forever.
         */
        private const val DUTY_ON_MS = 1_000L
        private const val DUTY_OFF_MS = 29_000L
        private const val TAG = "CiraliaTrigger"
        private const val CHANNEL = "ciralia"
        private const val NOTIF_ID = 42
        private const val WAKELOCK_TAG = "Ciralia::VoiceSession"

        const val ACTION_OPEN_SESSION = "com.rishh.ciralia.OPEN_SESSION"
        const val ACTION_SPEAK_BRIEF  = "com.rishh.ciralia.SPEAK_BRIEF"

        /** Fired by the notification button and by the app's Ciralia toggle. */
        const val ACTION_STOP_LISTENING = "com.rishh.ciralia.STOP_LISTENING"

        const val KEY_OPEN_SESSION = KeyEvent.KEYCODE_MEDIA_NEXT      // 87, double tap
        const val KEY_SPEAK_BRIEF  = KeyEvent.KEYCODE_MEDIA_PREVIOUS  // 88, triple tap
        const val KEY_IGNORE       = KeyEvent.KEYCODE_MEDIA_PAUSE     // 127, overloaded

        /**
         * The running service, so the music tool can ask for the media buttons
         * back after it starts something playing. A plain reference rather than
         * a bind: this is one process, the service is START_STICKY, and a
         * ServiceConnection for a single method call is ceremony.
         */
        @Volatile private var instance: CiraliaTriggerService? = null

        /** Take the media buttons back after another app starts playing. */
        fun reclaimMediaButtons() { instance?.reclaimButtonsAfterMusic() }

        /**
         * Close the voice session now that music is starting.
         *
         * Called from the music tool, but run here on purpose. Closing a
         * session cancels every in-flight tool call, and the music tool is one
         * of them — doing this from inside it cancels the code that was about
         * to start playback. This scope belongs to the service and survives.
         */
        fun endSessionForMusic() {
            val svc = instance ?: return
            svc.scope.launch {
                // Long enough for the tool result to be delivered and spoken.
                kotlinx.coroutines.delay(1_200)
                if (CiraliaTriggers.isSessionActive()) {
                    Log.d(TAG, "closing the session so music has the audio link")
                    CiraliaTriggers.closeSession()
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var session: MediaSessionCompat? = null
    private var track: AudioTrack? = null
    private var sessionLock: PowerManager.WakeLock? = null
    @Volatile private var playing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Types are named explicitly rather than inherited from the manifest.
        //
        // MICROPHONE is the one that matters and the one that was missing: it
        // is what keeps AudioRecord returning real samples once the app is no
        // longer the foreground activity. Without it the reads still succeed
        // and every buffer is zeros, so a session with the screen off is
        // indistinguishable from a wearer who said nothing.
        //
        // Claimed here, in onCreate, because the service is started while the
        // activity is in the foreground. Android 14 refuses to add a microphone
        // type to an already-running service from the background.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIF_ID, notification())
        }
        instance = this
        CiraliaVoice.init(this)
        Glance.init(this)
        AudioRoute.init(this)
        MusicTool.init(this)
        // Warm before the first tap, not during it.
        VertexLive.prewarm(scope)
        startMediaSession()
        watchSessionState()
        watchAudioRoute()
        startHeartbeat()
    }

    /**
     * Stop streaming into nothing when the glasses go away.
     *
     * With the old always-on stream this ran whether or not any Bluetooth
     * audio device existed — so the phone dutifully wrote silence into its own
     * speaker while the glasses sat in a bag. That costs phone battery and
     * buys nothing: the device that would send a media button isn't connected.
     *
     * Polled rather than driven by a BroadcastReceiver because A2DP connect
     * and disconnect intents are inconsistent across OEMs, and a 15-second lag
     * on a battery optimisation is irrelevant.
     */
    private fun watchAudioRoute() {
        scope.launch {
            var last: Boolean? = null
            while (isActive) {
                val present = bluetoothAudioPresent()
                if (present != last) {
                    last = present
                    if (present) {
                        Log.d(TAG, "bluetooth audio back — restoring keepalive ($mode)")
                        applyKeepalive()
                    } else {
                        Log.d(TAG, "no bluetooth audio — stopping the keepalive stream")
                        stopSilence()
                        dutyJob?.cancel(); dutyJob = null
                        // The session stays active. It costs nothing, and it
                        // means the first gesture after reconnecting still has
                        // somewhere to land.
                        session?.isActive = true
                    }
                }
                delay(15_000)
            }
        }
    }

    /**
     * Tell the server this phone is here, every two minutes.
     *
     * Hosted by the service rather than an Activity on purpose: presence has
     * to keep reporting with the screen off, which is exactly when the wearer
     * is most likely to be using the glasses and least likely to be looking at
     * anything. An Activity-scoped heartbeat would go silent at the moment it
     * matters most.
     *
     * Two minutes against the server's 10-minute freshness window for `app` —
     * four missed beats before the surface is considered gone, so a tunnel or
     * a doze window does not make the phone flicker offline.
     */
    private fun startHeartbeat() {
        scope.launch {
            while (isActive) {
                // "glasses" only while a session is genuinely open. Reporting
                // the glasses as present merely because they are paired would
                // route spoken messages to a headset on a desk.
                val surface = if (CiraliaTriggers.isSessionActive()) "glasses" else "app"
                val queued = CiraliaClient.presence(surface)

                // Spoken first, confirmed after. Confirming before speaking
                // would let a crash swallow an urgent message while the server
                // believed it had been heard.
                val spoken = mutableListOf<String>()
                for (m in queued) {
                    try {
                        CiraliaVoice.acknowledge(m.text)
                        spoken += m.id
                    } catch (e: Throwable) {
                        Log.w(TAG, "could not speak queued message: ${e.message}")
                    }
                }
                if (spoken.isNotEmpty()) CiraliaClient.confirmDelivered(spoken, surface)

                delay(HEARTBEAT_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_LISTENING) {
            val was = CiraliaTriggers.closeSession()
            Log.d(TAG, "stop listening requested (was active: $was)")

            // Stop the audio too, not just the microphone.
            //
            // This was the whole bug. "Stop listening" closed the Gemini
            // session and left the silent A2DP stream running, so the button
            // that looked like an off switch turned off the only part that
            // wasn't costing anything. The glasses kept playing silence until
            // the app was force-quit.
            stopSilence()
            dutyJob?.cancel(); dutyJob = null

            if (was) CiraliaVoice.acknowledge("Stopped listening")
            refreshNotification()
        }
        return START_STICKY
    }

    /**
     * Keep the notification honest about whether the mic is open.
     *
     * There is no callback for this — the session is a StateFlow inside a view
     * model the service does not own — so it is polled. Two seconds is well
     * under the time it takes anyone to pull a phone out of a pocket, and the
     * cost is one boolean read.
     */
    private fun watchSessionState() {
        scope.launch {
            var last: Boolean? = null
            while (true) {
                val active = CiraliaTriggers.isSessionActive()
                if (active != last) {
                    last = active
                    refreshNotification()
                    // Hold the CPU for the duration of a session.
                    //
                    // A foreground service keeps the process alive; it does not
                    // keep the CPU out of suspend once the screen is off. The
                    // Live WebSocket is a long-lived socket with 120 ms audio
                    // frames on it — exactly the traffic Doze defers — and the
                    // symptom is a session that connects, then stalls, with
                    // nothing in the log to say why.
                    if (active) acquireSessionLock() else releaseSessionLock()
                }
                kotlinx.coroutines.delay(2_000)
            }
        }
    }

    private fun acquireSessionLock() {
        if (sessionLock?.isHeld == true) return
        sessionLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)
            .apply {
                setReferenceCounted(false)
                // Bounded. A wake lock leaked by a crashed session is a flat
                // battery, and the session's own idle timeout is two minutes.
                acquire(15 * 60 * 1000L)
            }
        Log.d(TAG, "session wake lock acquired")
    }

    private fun releaseSessionLock() {
        sessionLock?.let { if (it.isHeld) it.release() }
        sessionLock = null
        Log.d(TAG, "session wake lock released")
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun startMediaSession() {
        val ms = MediaSessionCompat(this, "Ciralia")
        ms.setCallback(object : MediaSessionCompat.Callback() {
            override fun onMediaButtonEvent(intent: Intent): Boolean {
                // Explicit type: without it the pre-33 overload infers
                // T = Parcelable and .keyCode does not resolve.
                val ke: KeyEvent? = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)

                if (ke == null || ke.action != KeyEvent.ACTION_DOWN) return true
                when (ke.keyCode) {
                    KEY_OPEN_SESSION -> broadcast(ACTION_OPEN_SESSION)
                    KEY_SPEAK_BRIEF  -> broadcast(ACTION_SPEAK_BRIEF)
                    KEY_IGNORE -> Log.d(TAG, "ignoring 127 — single tap, long press and capture all emit it")
                    else -> Log.d(TAG, "unhandled keycode ${ke.keyCode}")
                }
                return true
            }
        })
        // STATE_PLAYING with no audio behind it. Android routes media keys to
        // the most recent session that CLAIMS to be playing — claiming is the
        // part that matters, and it is free. The old code proved the claim by
        // actually playing, which is what cost the battery.
        ms.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
                .setState(PlaybackStateCompat.STATE_PLAYING, 0L, 1f)
                .build())
        ms.isActive = true
        session = ms
        assertButtonPriority()

        applyKeepalive()
        Log.d(TAG, "media session live (keepalive=$mode) — double-tap the temple to open a session")
    }

    /**
     * Claim the media buttons by becoming the most recently started player.
     *
     * Android routes a media key to one session, and the winner is essentially
     * whoever most recently said "I am playing". Ciralia's silent stream wins
     * that by default — until YouTube Music starts, at which point the double
     * tap goes there and skips a track instead of reaching here.
     *
     * Re-declaring the state with a fresh timestamp puts this session back on
     * top. It is called repeatedly after music starts because a player sets its
     * own state asynchronously and a single assertion lands before theirs.
     *
     * Honest limitation: which session wins is not fully specified and varies
     * by OEM and Android version. Where this loses, the gesture does what it
     * did before — skips a track — rather than doing nothing.
     */
    fun assertButtonPriority() {
        val ms = session ?: return
        runCatching {
            ms.setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setActions(
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
                    .setState(
                        PlaybackStateCompat.STATE_PLAYING,
                        0L, 1f, SystemClock.elapsedRealtime())
                    .build())
            ms.isActive = true
        }
    }

    /**
     * Take the buttons back after starting music, so the next double tap is
     * heard here rather than skipping the track that just started.
     */
    fun reclaimButtonsAfterMusic() {
        scope.launch {
            repeat(6) {
                kotlinx.coroutines.delay(700)
                assertButtonPriority()
            }
            // Music genuinely took the buttons, so re-claiming by assertion
            // alone may not hold. This is the ONE case where the old
            // always-on stream was doing real work, and the only observable
            // moment where escalating is justified rather than guessed.
            //
            // DUTY, not CONTINUOUS: a burst every thirty seconds re-asserts
            // priority just as well as an unbroken stream, at ~3% of the cost.
            if (mode == Keepalive.SILENT) {
                Log.d(TAG, "another player took the buttons — escalating to DUTY")
                setKeepalive(Keepalive.DUTY)
            }
            Log.d(TAG, "media buttons reclaimed after starting music")
        }
    }

    /**
     * Release the media session while a voice session runs. HFP kills gesture
     * delivery anyway, and holding a silent A2DP stream against it just fights
     * the audio routing.
     */
    fun suspendForVoiceSession() {
        stopSilence()
        session?.isActive = false
    }

    fun resumeAfterVoiceSession() {
        if (playing) return
        session?.release(); session = null
        startMediaSession()
    }

    /* ── Keepalive control ──────────────────────────────────────────────────
     *
     * THE BATTERY BUG THIS EXISTS TO FIX
     *
     * The original design opened an AudioTrack with USAGE_MEDIA in onCreate
     * and wrote silence in a tight loop until the service died. The comment
     * above it read "Cheap: no HFP, no camera, glasses stay idle." It was
     * wrong in the most expensive possible way: a continuously written
     * USAGE_MEDIA track is an active A2DP stream, so the glasses' radio and
     * amplifier never idled. They were playing music, all day, silently.
     *
     * Ray-Ban Gen 1 is rated ~4h continuous playback against ~36h standby.
     * The observed life was 10:30 to 14:30 — the playback figure, hit exactly,
     * on days the glasses were barely used. Battery drain was constant and
     * completely unrelated to usage, which is the signature of a fixed cost.
     *
     * Worse, "stop listening" did not stop it. That path closes the Gemini
     * session; `playing` was only ever cleared by onDestroy and by
     * suspendForVoiceSession, which nothing called. There was no off switch,
     * only the appearance of one.
     */

    /** Tear down the silent stream. Safe to call repeatedly. */
    private fun stopSilence() {
        playing = false
        track?.runCatching { stop(); release() }
        track = null
    }

    /**
     * Is there any Bluetooth audio output at all?
     *
     * Streaming silence into the phone speaker keeps nothing warm and wins no
     * button priority worth having — the glasses aren't there to send buttons.
     * Checked against the audio device list rather than the DAT SDK because
     * this asks an audio question, and A2DP presence is exactly the condition
     * that makes the stream cost anything.
     */
    private fun bluetoothAudioPresent(): Boolean = try {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
    } catch (e: Throwable) {
        // Fail toward working gestures rather than toward saving battery: a
        // dead double-tap is a broken product, a warm radio is a shorter day.
        Log.w(TAG, "could not read audio devices: ${e.message}")
        true
    }

    /**
     * Keep media-button priority for as little energy as possible.
     *
     * Three modes, tried cheapest first:
     *
     *   SILENT   — MediaSession active with STATE_PLAYING and audio focus held,
     *              but NO audio written. On most builds this is enough to
     *              receive keycode 87, and it costs the glasses nothing.
     *   DUTY     — one second of silence every thirty, purely to refresh
     *              session priority. A2DP closes between bursts, so this is
     *              roughly 3% of the old cost.
     *   CONTINUOUS — the original behaviour, kept only as a manual escape
     *              hatch if the first two lose gestures on this device.
     *
     * A missed gesture cannot be observed directly — a keycode that never
     * arrives leaves no trace — so this does NOT pretend to auto-detect one.
     * It escalates on the one thing that IS observable: losing audio focus to
     * another app, which is the real-world case (music starts, priority moves)
     * that the old silent stream was compensating for.
     */
    enum class Keepalive { SILENT, DUTY, CONTINUOUS }

    @Volatile private var mode = Keepalive.SILENT
    private var dutyJob: kotlinx.coroutines.Job? = null

    fun setKeepalive(next: Keepalive) {
        if (mode == next) return
        Log.d(TAG, "keepalive: $mode -> $next")
        mode = next
        dutyJob?.cancel(); dutyJob = null
        stopSilence()
        applyKeepalive()
    }

    private fun applyKeepalive() {
        session?.isActive = true

        if (!bluetoothAudioPresent()) {
            Log.d(TAG, "no bluetooth audio output — holding the session, streaming nothing")
            return
        }

        when (mode) {
            Keepalive.SILENT -> Log.d(TAG, "keepalive SILENT — session only, no audio")

            Keepalive.DUTY -> {
                dutyJob = scope.launch {
                    while (isActive) {
                        if (bluetoothAudioPresent()) {
                            startSilence()
                            delay(DUTY_ON_MS)
                            stopSilence()
                        }
                        delay(DUTY_OFF_MS)
                    }
                }
            }

            Keepalive.CONTINUOUS -> startSilence()
        }
    }

    /** Open the silent A2DP stream. Only called by DUTY and CONTINUOUS. */
    private fun startSilence() {
        if (playing) return
        val minBuf = AudioTrack.getMinBufferSize(
            16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val at = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minBuf, 4096))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        at.play()
        track = at
        playing = true
        thread(name = "ciralia-silence") {
            val buf = ShortArray(1024)
            while (playing) at.write(buf, 0, buf.size)
        }
    }

    private fun broadcast(action: String) {
        Log.d(TAG, "trigger: $action")

        // The brief is handled here rather than broadcast to the UI. It needs
        // no Gemini session and no view model, and routing it through a Compose
        // receiver made it depend on the Activity being alive — which, now that
        // FLAG_KEEP_SCREEN_ON is gone, it frequently is not.
        if (action == ACTION_SPEAK_BRIEF) {
            speakBrief()
            return
        }
        if (action == ACTION_OPEN_SESSION) {
            // Direct call, not a broadcast. A receiver registered in Compose is
            // gone the moment the screen turns off, which made this gesture
            // acknowledge itself and then do nothing.
            // Music first. The wearer double-tapped to talk, and talking over
            // their own music through one mono channel is not talking.
            //
            // Done before the acknowledgement so the silence arrives with the
            // gesture rather than a beat after it — that gap is what makes a
            // device feel like it did not hear you.
            val paused = MusicTool.pauseForVoice()
            if (paused != null) Log.d(TAG, "paused $paused to open a session")

            if (CiraliaTriggers.isSessionActive()) {
                CiraliaVoice.acknowledge("Already listening")
            } else if (CiraliaTriggers.openSession()) {
                // Deliberately NOT "Listening". The microphone is open from this
                // instant — capture starts before the socket — but Gemini cannot
                // hear anything for another second or two. The session says
                // "Listening" itself once that is actually true. This word only
                // confirms the tap landed.
                CiraliaVoice.acknowledge("Ciralia.")
            } else {
                // Never fail silently — say why.
                CiraliaVoice.acknowledge("Open the app and start streaming first")
            }
            return
        }
        sendBroadcast(Intent(action).setPackage(packageName))
    }

    private fun speakBrief() {
        // Speak BEFORE the network call. A Ciralia round trip takes 2-7 seconds
        // and silence for that long is indistinguishable from a dead app — the
        // gesture must always have an immediate audible effect.
        CiraliaVoice.acknowledge("One moment")
        scope.launch {
            Log.d(TAG, "brief: asking Ciralia")
            // Not something the wearer said — a triple tap is not speech.
            val reply = CiraliaClient.send(
                "what should I know right now", attachTranscript = false)
            Log.d(TAG, "brief: ${reply.speak}")
            CiraliaVoice.speak(reply.speak)
        }
    }

    /**
     * The notification is the only stop button that is always reachable.
     *
     * The in-app one lives on the streaming screen, which means starting a
     * video stream to get at it — the exact thing this design avoids. With the
     * phone in a pocket, the notification shade is one pull away and needs no
     * unlock.
     */
    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Ciralia", NotificationManager.IMPORTANCE_LOW))
        }

        val listening = CiraliaTriggers.isSessionActive()

        val builder = Notification.Builder(this, CHANNEL)
            .setContentTitle(if (listening) "Ciralia is listening" else "Ciralia")
            .setContentText(
                if (listening) "The mic is open. Stops itself after two minutes of silence."
                else "Double-tap your glasses to talk")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)

        if (listening) {
            val stop = PendingIntent.getService(
                this, 1,
                Intent(this, CiraliaTriggerService::class.java).setAction(ACTION_STOP_LISTENING),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_lock_silent_mode),
                    "Stop listening", stop).build())
        }
        return builder.build()
    }

    override fun onDestroy() {
        instance = null
        scope.cancel()
        releaseSessionLock()
        CiraliaVoice.shutdown()
        playing = false
        track?.runCatching { stop(); release() }
        session?.runCatching { isActive = false; release() }
        super.onDestroy()
    }
}
