package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ciralia in the Android share sheet.
 *
 * The cheapest high-value input channel there was. Everything interesting you
 * encounter on a phone already has a share button — a Threads post, an article,
 * a video, a tweet — and until now the only way to get any of it to Ciralia was
 * to describe it out loud or paste it somewhere later. Saving a post to Threads
 * puts it on a pile that nothing ever reads.
 *
 * Share → Ciralia is the same one tap as bookmarking, except the thing lands
 * somewhere that does something with it.
 *
 * No UI. The activity is transparent, does its work off the main thread, shows
 * one line, and finishes — so the share sheet closes and you are back in
 * whatever app you were reading. Deliberately not a screen: a capture flow you
 * have to look at is a capture flow you stop using.
 */
class ShareReceiverActivity : Activity() {

    companion object { private const val TAG = "ShareReceiver" }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val shared = extractShared(intent)
        if (shared.isNullOrBlank()) {
            toast("Nothing to capture from that share.")
            finish()
            return
        }

        // Told immediately, before the network call. The share sheet is closing
        // underneath us and a toast that arrives after it is gone reads as
        // nothing having happened at all.
        toast("Captured. Reading it now…")

        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        scope.launch {
            val summary = runCatching { CiraliaClient.capture(shared, subject) }
                .onFailure { Log.w(TAG, "capture failed: ${it.message}") }
                .getOrNull()

            withContext(Dispatchers.Main) {
                // Say what it actually is, or say that we could not tell —
                // never a cheerful "saved!" for something that failed to send.
                toast(summary ?: "Saved, but I could not read it just now.")
            }
        }

        finish()
    }

    /**
     * Threads, X and Chrome all share as text/plain with the URL in EXTRA_TEXT,
     * sometimes with the post text alongside it. Take the lot — the worker
     * decides what is a link and what is a note.
     */
    private fun extractShared(i: Intent?): String? {
        if (i == null) return null
        if (i.action != Intent.ACTION_SEND) return null
        return i.getStringExtra(Intent.EXTRA_TEXT)
            ?: i.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)?.toString()
    }

    private fun toast(text: String) {
        Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
    }
}
