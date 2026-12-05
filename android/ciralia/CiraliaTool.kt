package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.ToolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Handles Gemini `ciralia` tool calls by forwarding them to the user's worker.
 *
 * The declaration itself lives in ToolDeclarations (ToolCallModels.kt) so it
 * sits in the same functionDeclarations array as `execute` — Gemini Live does
 * not merge a second `tools` entry.
 */
object CiraliaTool {

    private const val TAG = "CiraliaTool"

    /**
     * Outlives the tool call. Watching a deploy takes minutes; the coroutine
     * that made the call returns in seconds, and tying the watch to it would
     * cancel the announcements immediately.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * @param args the raw args map from GeminiFunctionCall.
     * @return what Gemini should say. Always a Success unless the call itself
     *   failed — a refusal ("say ship it to confirm") is a legitimate answer,
     *   not a tool error, and marking it Failure would trip the router's
     *   circuit breaker after three confirmations.
     */
    suspend fun handle(args: Map<String, Any?>): ToolResult {
        val request = args["request"]?.toString()?.trim().orEmpty()
        if (request.isEmpty()) {
            // Never invent a request. An empty one used to reach the planner,
            // which then inferred intent from conversation history alone — that
            // is how a stray keystroke once triggered a production rollback.
            return ToolResult.Success("I did not catch what you wanted.")
        }

        // The camera is off unless something asked for it. A request that turns
        // on "this" or "that" gets one photo — shutter, capture, close — and
        // everything else travels as text. That is the whole difference between
        // 30 minutes of battery and a day of it.
        val wantsImage = args["needs_image"] == true || args["needs_image"] == "true"
        // Encode the bitmap Glance actually returned, not whatever is sitting
        // in LatestFrame — a failed capture would otherwise quietly ship the
        // last image from an hour ago and be answered with total confidence.
        //
        // Full resolution, same as `look` and for the same reason: this image
        // goes to the planner, and the planner stages deploys from it. It is
        // now under instructions to READ the target element, not recognise the
        // page shape — a 504x896 stream frame is how "this line" became "the
        // hero heading".
        val frame = if (wantsImage) {
            LatestFrame.encode(Glance.capture(fullResolution = true))
        } else null
        Log.d(TAG, "request=\"$request\" needsImage=$wantsImage frame=${frame?.length ?: 0}B")

        if (wantsImage && frame == null) {
            // No glasses picture. At the desk, "isko dekho" means the element under
            // the cursor, which the worker already has from the Chrome extension, so
            // the request still goes, as text only. The worker answers from what it
            // has and never from an old frame (LatestFrame is not used here).
            Log.w(TAG, "no glasses frame for \"$request\" — sending without an image")
        }

        val reply = CiraliaClient.send(request, frame)
        Log.d(
            TAG,
            "intent=${reply.intent} confirm=${reply.needsConfirm} " +
                "servedBy=${reply.servedBy} offTopic=${reply.offTopic} " +
                "grounded=${reply.grounded}",
        )

        // A grounded answer must survive the trip intact.
        //
        // The figure came from live search precisely because the model holding
        // the microphone would otherwise say a number from memory — 7.99 lakh
        // for a car that costs 7.40. Left as a plain sentence, that model is
        // free to "helpfully" round it, add a caveat of its own, or replace it
        // with what it already believed. Say it as given.
        if (reply.grounded) {
            return ToolResult.Success(
                "Looked this up live just now — say it as written, do not change the " +
                    "figure or add your own: " + reply.speak)
        }

        // Hand it back rather than speak a refusal.
        //
        // Gemini answered "what does a Kia Seltos cost" correctly from its own
        // knowledge, then a minute later routed the same question here. The
        // planner replied "I cannot provide real-time pricing, my capabilities
        // are focused on your work tasks" — written in the first person — and
        // that got read aloud. The wearer heard a refusal for a question that
        // had already been answered. The tool result now says whose job it is.
        if (reply.offTopic) {
            return ToolResult.Success(
                "Not a Ciralia question — nothing about the user's own work, products or " +
                    "sites is involved. Answer it yourself from your own knowledge, and do " +
                    "not tell the user you are unable to.")
        }

        // A change is now running in CI. Follow it and speak each stage as the
        // job reports it, so nobody has to keep asking "is it done yet" and get
        // the same non-answer back.
        if (reply.ok && !reply.needsConfirm && startsWork(reply.intent)) {
            DeployWatch.start(scope)
        }

        // Network/transport failure is a real tool failure; everything else,
        // including "that was too vague", is an answer worth speaking.
        if (!reply.ok && reply.errorDetail != null && reply.intent == "none" &&
            reply.speak.startsWith("I could not reach")) {
            return ToolResult.Failure(reply.speak)
        }
        return ToolResult.Success(reply.speak)
    }

    /**
     * Call after a deploy so the wearer is told when it lands. A production
     * change takes 60-90 seconds — GitHub Actions boot, the coding agent, then a
     * Pages rebuild — and none of that is tunable, so report rather than wait.
     */
    suspend fun awaitDeployResult(): String? = CiraliaClient.awaitDeployResult()

    /** True when the reply describes a change that is now running in CI. */
    private fun startsWork(intent: String) = intent == "deploy" || intent == "rollback"
}
