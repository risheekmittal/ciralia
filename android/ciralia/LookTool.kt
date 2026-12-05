package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.graphics.Bitmap
import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.ToolResult

/**
 * The `look` tool: take one photo and put it in front of the model.
 *
 * A function response in the Live API is text — there is no way to hand back an
 * image as the tool's return value. So the photo goes in the other door: it is
 * pushed into the session as realtime video input, exactly like a frame from a
 * running stream, and the tool returns a sentence telling the model to look at
 * what just arrived. The image is in context before the model's next turn.
 *
 * [frameSink] is wired by GeminiSessionViewModel while a session is open. It is
 * null when nothing is listening, and the tool says so rather than pretending a
 * photo was delivered.
 */
object LookTool {

    private const val TAG = "LookTool"

    @Volatile private var frameSink: (suspend (Bitmap) -> Boolean)? = null

    fun attach(sink: suspend (Bitmap) -> Boolean) { frameSink = sink }

    fun detach() { frameSink = null }

    suspend fun handle(args: Map<String, Any?>): ToolResult {
        val reason = args["reason"]?.toString()?.trim().orEmpty()
        Log.d(TAG, "look requested: ${reason.ifBlank { "(no reason given)" }}")

        val sink = frameSink
        if (sink == null) {
            // Should be unreachable — the tool is only declared inside a live
            // session — but saying it plainly beats a silent no-op.
            return ToolResult.Success("I can't send you a photo right now, the session isn't ready.")
        }

        if (!Glance.isReady) {
            return ToolResult.Success(
                "The glasses camera isn't connected. Open the app and make sure the glasses " +
                "are paired, then ask me again.")
        }

        // Force a fresh frame. "Look at this" means now, and reusing an
        // eight-second-old capture is how you end up confidently describing
        // the last thing they pointed at instead of this one.
        // A real still, not a video frame. `look` exists to read things —
        // screens, labels, error messages — and 504x896 over Bluetooth is
        // enough to see that there is text without being able to read it.
        val bitmap = Glance.capture(reuseRecent = false, fullResolution = true)
        if (bitmap == null) {
            Log.w(TAG, "capture failed")
            // Usually the glasses are simply not connected, at a desk. Steer to the path that
            // works there instead of announcing a failure the wearer did not cause.
            return ToolResult.Failure(
                "No photo: the glasses camera is not available (the glasses may not be connected). " +
                "If the user means something on their computer, call ciralia with their words: it " +
                "sees what is under their mouse cursor. Otherwise say the glasses camera is not " +
                "available, and do not guess what they are looking at.")
        }

        // Awaited, not fired and forgotten. This function's return value IS the
        // tool response, and if it got back to Gemini before the image did, the
        // model would answer about a photo it had not been given.
        return try {
            val delivered = sink(bitmap)
            if (!delivered) {
                Log.w(TAG, "frame not delivered")
                return ToolResult.Failure(
                    "The photo was taken but could not be sent to you. Say the photo did not " +
                    "come through; do not describe what you think it showed.")
            }
            Log.d(TAG, "frame ${bitmap.width}x${bitmap.height} delivered to the live session")
            // Describe, don't identify.
            //
            // This is a phone camera pointed at a laptop from arm's length: the
            // layout is clear and the text usually is not. Asked what was on
            // screen, the model called a desktop chat window a GitHub pull
            // request, then a Telegram chat, then GitHub again — each time
            // inferring the product from "dark UI, list on the left, title at
            // the top" rather than from anything it could actually read. Naming
            // an app you cannot see the name of is the same failure as
            // reporting absent data as a fact.
            ToolResult.Success(
                "Photo taken and sent to you. Answer only from what is visible in it.\n" +
                "Do NOT name an app, site or product unless you can actually read its name or " +
                "see its logo in the image — layout alone is not identification, and a dark " +
                "interface with a sidebar could be any of a dozen things.\n" +
                "Say what you can make out: colours, layout, and any text large enough to read. " +
                "If the text is too small or blurred to read, say that plainly and ask the user " +
                "to tell you what it is or to move closer.\n" +
                "If you cannot see an image at all, say so rather than guessing.")
        } catch (e: Throwable) {
            Log.w(TAG, "frame push failed: ${e.message}")
            ToolResult.Failure("The photo was taken but could not be sent to you.")
        }
    }
}
