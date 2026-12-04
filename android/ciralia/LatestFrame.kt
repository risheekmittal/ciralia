package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream

/**
 * Holds the most recent camera frame so a Ciralia tool call can attach it.
 *
 * Gemini Live sees the video stream, but only the transcribed words reach the
 * tool — so "change the font on this" arrives at the server with no idea what
 * "this" is. The frame is the fallback: even if Gemini fails to resolve the
 * reference in text, the planner can see the screen the wearer is pointing at.
 *
 * Deliberately tiny: one bitmap, overwritten. Not a buffer, not a history.
 */
object LatestFrame {

    @Volatile private var frame: Bitmap? = null
    @Volatile private var setAt = 0L

    fun set(bitmap: Bitmap) {
        frame = bitmap
        setAt = System.currentTimeMillis()
    }

    /** The frame itself, without encoding it. Null if nothing has been seen. */
    fun peek(): Bitmap? = frame

    /** How old the held frame is, or Long.MAX_VALUE if there is none. */
    fun ageMs(): Long = if (frame == null) Long.MAX_VALUE else System.currentTimeMillis() - setAt

    /**
     * JPEG at quality 80, capped at ~1280px on the long edge.
     *
     * Was 60, chosen when the input was a 360x640 Bluetooth stream frame and
     * there was nothing worth preserving. Now the input is a full-resolution
     * still and the consumer is the deploy planner, which is required to read
     * the exact element it is about to change — q60 smears exactly the small
     * screen text that decision depends on. ~150 KB over HTTP, not the Live
     * socket, so nothing time-critical is queued behind it.
     */
    fun asBase64(): String? = encode(frame)

    /** Same encoding, for a bitmap that is not the stored one. */
    fun encode(bitmap: Bitmap?): String? {
        val b = bitmap ?: return null
        return try {
            val scaled = scale(b, 1280)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (e: Throwable) {
            null
        }
    }

    private fun scale(b: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = maxOf(b.width, b.height)
        if (longEdge <= maxEdge) return b
        val ratio = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            b, (b.width * ratio).toInt(), (b.height * ratio).toInt(), true)
    }
}
