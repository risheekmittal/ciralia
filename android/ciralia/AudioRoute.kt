package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.content.Context
import android.media.AudioDeviceInfo
import android.util.Log
import android.media.AudioManager as SysAudio

/**
 * Points the microphone at the glasses instead of the phone.
 *
 * `MediaRecorder.AudioSource.VOICE_COMMUNICATION` does not mean "use the
 * headset". It means "use whatever Android currently considers the
 * communication device", and unless something says otherwise that is the
 * phone's own built-in mic. Nothing in this app ever said otherwise, so every
 * session since the beginning has been recording from the handset — the glasses
 * were a speaker and a camera and never an ear.
 *
 * It is a quiet failure because it works. Audio arrives, Gemini answers, the
 * transcript is plausible. It only looks wrong when you notice you have been
 * holding a phone to your mouth while wearing a microphone on your face.
 *
 * The fix on API 31+ is one call — `setCommunicationDevice()` with the
 * Bluetooth headset — and no `startBluetoothSco()` dance. minSdk here is 31, so
 * the legacy path is not needed at all.
 *
 * Two consequences worth knowing:
 *
 *  - Selecting the headset puts the link into HFP/SCO, which is why the
 *    touchpad stops delivering media keys for the duration of a session. That
 *    constraint was already documented; this is the code that causes it.
 *  - SCO is a narrowband bidirectional channel, so Ciralia's own voice comes
 *    back over it rather than over A2DP. Lower fidelity, correct destination.
 */
object AudioRoute {

    private const val TAG = "AudioRoute"

    /**
     * How long we are willing to block waiting for SCO to come up.
     *
     * This runs on the main thread — the touchpad handler posts startSession()
     * there — so it is a UX budget, not a correctness one. Typical setup is
     * 200–500 ms. Anything past this is left to settle on its own rather than
     * janking the tap acknowledgement or risking an ANR.
     */
    private const val SETTLE_BUDGET_MS = 800L
    private const val SETTLE_POLL_MS = 50L

    private lateinit var appContext: Context
    private var previousMode: Int = SysAudio.MODE_NORMAL

    /**
     * Whether the last routing attempt actually reached the glasses.
     *
     * Read after starting a session. False means the wearer is talking into
     * their phone, which they need to be told rather than left to discover.
     */
    @Volatile var usingGlasses: Boolean = false
        private set

    /** Human-readable name of whatever won, for the log and for the wearer. */
    @Volatile var activeName: String = "unknown"
        private set

    /**
     * Outcome of the last routing attempt. Only PHONE is worth telling the
     * wearer about — PENDING resolves itself, and warning on it would train
     * them to ignore the warning that means something.
     */
    @Volatile var lastResult: Result = Result.PHONE
        private set

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun audio(): SysAudio? =
        if (::appContext.isInitialized) appContext.getSystemService(SysAudio::class.java) else null

    enum class Result {
        /** The glasses have the route and the link is up. */
        GLASSES,

        /** Accepted, still coming up. Not an error — do not warn the wearer. */
        PENDING,

        /** No headset offered at all. The wearer is talking into their phone. */
        PHONE,
    }

    /**
     * Route capture and playback to the glasses for the duration of a session.
     *
     * Three outcomes rather than two, because "not confirmed yet" and "not
     * happening" deserve different treatment. Warning on a slow Bluetooth stack
     * would train the wearer to ignore the warning that matters.
     */
    fun toGlasses(): Result = route().also { lastResult = it }

    /**
     * Phone microphone in, phone speaker out. Wideband capture is what lets the model tell Hindi
     * from English; the speaker means Ciralia can be heard by whoever is in the room or on a call.
     * Set explicitly, because with the glasses paired the platform would otherwise pick them for
     * a communication stream on its own.
     */
    fun toPhone(): Result {
        val am = audio() ?: return Result.PHONE.also { lastResult = it }
        previousMode = am.mode
        am.mode = SysAudio.MODE_IN_COMMUNICATION
        val speaker = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        if (speaker != null && !am.setCommunicationDevice(speaker)) {
            Log.w(TAG, "setCommunicationDevice refused the phone speaker")
        }
        usingGlasses = false
        activeName = "phone microphone"
        Log.d(TAG, "microphone: phone, output: ${if (speaker != null) "speaker" else "default"}")
        return Result.PHONE.also { lastResult = it }
    }

    private fun route(): Result {
        val am = audio()
        if (am == null) {
            Log.w(TAG, "no audio service — AudioRoute.init was never called")
            usingGlasses = false
            activeName = "phone (not initialised)"
            return Result.PHONE
        }

        previousMode = am.mode
        // Without this the platform will not offer a headset as a
        // communication device at all, and setCommunicationDevice quietly fails.
        am.mode = SysAudio.MODE_IN_COMMUNICATION

        val candidates = am.availableCommunicationDevices
        Log.d(TAG, "available: " + candidates.joinToString {
            "${describeType(it.type)}/${it.productName}"
        })

        // BLE_HEADSET as well as BLUETOOTH_SCO: which one the Ray-Bans present
        // depends on the phone's Bluetooth stack and whether LE Audio is on, and
        // matching only the classic type would work on one handset and silently
        // fall back on another.
        val headset = candidates.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: candidates.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }

        if (headset == null) {
            Log.w(TAG, "no bluetooth headset among communication devices — staying on the phone mic")
            am.mode = previousMode
            usingGlasses = false
            activeName = "phone microphone"
            return Result.PHONE
        }

        if (!am.setCommunicationDevice(headset)) {
            Log.w(TAG, "setCommunicationDevice refused ${headset.productName}")
            am.mode = previousMode
            usingGlasses = false
            activeName = "phone microphone"
            return Result.PHONE
        }

        // Accepting the request is not the same as the link being up. An
        // AudioRecord opened before SCO settles reads the handset regardless of
        // what was asked for — the same class of mistake as treating a 204 from
        // a workflow dispatch as proof that a run exists.
        val settled = waitForRoute(am, headset.id)
        activeName = headset.productName?.toString()?.ifBlank { "glasses" } ?: "glasses"
        usingGlasses = settled

        return if (settled) {
            Log.d(TAG, "microphone routed to $activeName (${describeType(headset.type)})")
            Result.GLASSES
        } else {
            // Deliberately NOT rolled back. The request stands and the platform
            // will complete it; tearing it down here would guarantee the phone
            // mic on exactly the handsets that are slowest to bring SCO up.
            Log.w(TAG, "route to $activeName requested, not confirmed within ${SETTLE_BUDGET_MS}ms")
            Result.PENDING
        }
    }

    private fun waitForRoute(am: SysAudio, wantId: Int): Boolean {
        val deadline = System.currentTimeMillis() + SETTLE_BUDGET_MS
        while (System.currentTimeMillis() < deadline) {
            if (am.communicationDevice?.id == wantId) return true
            Thread.sleep(SETTLE_POLL_MS)
        }
        return am.communicationDevice?.id == wantId
    }

    /** Hand the phone back. Leaving MODE_IN_COMMUNICATION set breaks calls. */
    fun restore() {
        val am = audio() ?: return
        runCatching { am.clearCommunicationDevice() }
        runCatching { am.mode = previousMode }
        usingGlasses = false
        activeName = "unrouted"
        lastResult = Result.PHONE
        Log.d(TAG, "audio route restored")
    }

    private fun describeType(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "EARPIECE"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED"
        else -> "type$type"
    }
}
