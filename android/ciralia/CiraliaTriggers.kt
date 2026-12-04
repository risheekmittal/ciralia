package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.gemini.GeminiSessionViewModel

/**
 * Direct handle from the trigger service to the Gemini session.
 *
 * This replaces a sendBroadcast + BroadcastReceiver registered inside a Compose
 * DisposableEffect. That worked on paper and failed in practice: the receiver
 * only exists while StreamScreen is composed, and with FLAG_KEEP_SCREEN_ON
 * removed the screen goes off, so the trigger fired into nothing — audibly
 * acknowledged, then silent.
 *
 * A hard reference is deliberate. The view model outlives composition, so the
 * gesture keeps working with the phone in your pocket, which is the entire
 * point of the device.
 */
object CiraliaTriggers {

    private const val TAG = "CiraliaTriggers"
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var gemini: GeminiSessionViewModel? = null

    fun register(viewModel: GeminiSessionViewModel) {
        gemini = viewModel
        Log.d(TAG, "gemini session handle registered")
    }

    /** Only clear if it is still ours — a newer screen may have replaced it. */
    fun unregister(viewModel: GeminiSessionViewModel) {
        if (gemini === viewModel) {
            gemini = null
            Log.d(TAG, "gemini session handle cleared")
        }
    }

    /**
     * @return true if a session was started or was already running.
     */
    fun openSession(): Boolean {
        val vm = gemini
        if (vm == null) {
            Log.w(TAG, "no gemini handle — the app has not reached the stream screen yet")
            return false
        }
        // startSession touches StateFlow and the view model scope; it must run
        // on the main thread, and the media button callback does not.
        main.post {
            if (vm.uiState.value.isGeminiActive) {
                Log.d(TAG, "session already active, ignoring")
            } else {
                Log.d(TAG, "starting gemini session")
                vm.startSession()
            }
        }
        return true
    }

    /**
     * Close the mic.
     *
     * The touchpad cannot do this: HFP owns the Bluetooth link for the whole
     * duration of a Live session, so no media button is delivered while one is
     * running. Stopping therefore has to come from the phone — the notification
     * action or the app — or from the silence timeout.
     *
     * @return true if a session was actually running.
     */
    fun closeSession(): Boolean {
        val vm = gemini ?: return false
        if (!vm.uiState.value.isGeminiActive) return false
        main.post {
            Log.d(TAG, "closing gemini session on request")
            vm.stopSession()
        }
        return true
    }

    fun isSessionActive(): Boolean = gemini?.uiState?.value?.isGeminiActive == true
}
