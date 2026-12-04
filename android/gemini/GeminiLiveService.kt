package com.meta.wearable.dat.externalsampleapps.cameraaccess.gemini

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.GeminiToolCall
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.GeminiToolCallCancellation
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.ToolDeclarations
import java.io.ByteArrayOutputStream
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.VertexLive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

sealed class GeminiConnectionState {
    data object Disconnected : GeminiConnectionState()
    data object Connecting : GeminiConnectionState()
    data object SettingUp : GeminiConnectionState()
    data object Ready : GeminiConnectionState()
    data class Error(val message: String) : GeminiConnectionState()
}

class GeminiLiveService {
    companion object {
        private const val TAG = "GeminiLiveService"
    }

    private val _connectionState = MutableStateFlow<GeminiConnectionState>(GeminiConnectionState.Disconnected)
    val connectionState: StateFlow<GeminiConnectionState> = _connectionState.asStateFlow()

    private val _isModelSpeaking = MutableStateFlow(false)
    val isModelSpeaking: StateFlow<Boolean> = _isModelSpeaking.asStateFlow()

    var onAudioReceived: ((ByteArray) -> Unit)? = null
    var onTurnComplete: (() -> Unit)? = null
    var onInterrupted: (() -> Unit)? = null
    var onDisconnected: ((String?) -> Unit)? = null
    var onInputTranscription: ((String) -> Unit)? = null
    var onOutputTranscription: ((String) -> Unit)? = null
    var onToolCall: ((GeminiToolCall) -> Unit)? = null
    var onToolCallCancellation: ((GeminiToolCallCancellation) -> Unit)? = null

    // Latency tracking
    private var lastUserSpeechEnd: Long = 0
    private var responseLatencyLogged = false

    private var webSocket: WebSocket? = null
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private var connectCallback: ((Boolean) -> Unit)? = null
    private var timeoutTimer: Timer? = null

    /** For the Vertex token fetch, which must happen before the socket opens. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        // OkHttp uses the ping interval as the pong deadline too, so this is a
        // "kill the session after N seconds of no reply" setting, not just a
        // keepalive rate. At 10s it killed live sessions that were working: a
        // large frame ahead of the ping in the writer queue was enough to push
        // the pong past the deadline. 30s still detects a genuinely dead link
        // well inside the two-minute silence timeout.
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    /** Set when connected via Vertex, so the setup message uses a resource path. */
    private var vertexSession: VertexLive.Session? = null

    /**
     * Guards the one retry allowed after Vertex rejects the credential.
     *
     * Without a cap, a genuinely bad service account produces an endless
     * mint-connect-reject loop instead of an error the wearer can hear.
     */
    private var vertexAuthRetried = false

    fun connect(callback: (Boolean) -> Unit) {
        // Vertex first when available: it bills the GCP project, which has
        // credit, rather than the Developer API's separate prepay balance.
        if (VertexLive.isConfigured) {
            vertexAuthRetried = false
            scope.launch {
                val session = VertexLive.session()
                if (session != null) {
                    vertexSession = session
                    Log.d(TAG, "connecting via Vertex Live: ${session.location}/${session.model}")
                    openWebSocket(
                        url = session.websocketUrl,
                        bearer = session.token,
                        callback = callback,
                    )
                } else {
                    Log.w(TAG, "Vertex token unavailable, falling back to Developer API")
                    connectDeveloperApi(callback)
                }
            }
            return
        }
        connectDeveloperApi(callback)
    }

    private fun connectDeveloperApi(callback: (Boolean) -> Unit) {
        vertexSession = null
        val url = GeminiConfig.websocketURL()
        if (url == null) {
            _connectionState.value = GeminiConnectionState.Error("No API key configured")
            callback(false)
            return
        }
        openWebSocket(url = url, bearer = null, callback = callback)
    }

    private fun openWebSocket(url: String, bearer: String?, callback: (Boolean) -> Unit) {
        _connectionState.value = GeminiConnectionState.Connecting
        connectCallback = callback

        // Close anything still open before opening another. Two sockets against
        // one service is not a state this class can represent.
        webSocket?.runCatching { close(1000, null) }

        val request = Request.Builder().url(url)
            .apply { bearer?.let { addHeader("Authorization", "Bearer $it") } }
            .build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            /**
             * Ignore anything from a socket this service has moved on from.
             *
             * A stop immediately followed by a start leaves the first connect
             * still in flight. Its `onOpen` used to fire afterwards and call
             * `sendSetupMessage()`, which writes to the *field* — by then the
             * second, already-established socket. A `setup` message on a live
             * session is not one of realtime_input, client_content or
             * tool_response, so Vertex closed it:
             *
             *   1007 Invalid client message. One of realtime_input,
             *        client_content, or tool_response must be set.
             *
             * The socket that was working got killed by the arrival of a socket
             * nobody wanted any more.
             */
            private fun isCurrent(ws: WebSocket) = ws === this@GeminiLiveService.webSocket

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrent(webSocket)) {
                    Log.d(TAG, "ignoring open from a superseded socket")
                    webSocket.runCatching { close(1000, null) }
                    return
                }
                Log.d(TAG, "WebSocket opened")
                _connectionState.value = GeminiConnectionState.SettingUp
                // Targeted at the socket that opened, never at whatever the
                // field happens to point at by the time this runs.
                sendSetupMessage(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrent(webSocket)) return
                handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!isCurrent(webSocket)) return
                handleMessage(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrent(webSocket)) {
                    Log.d(TAG, "ignoring failure from a superseded socket")
                    return
                }
                val msg = t.message ?: "Unknown error"
                Log.e(TAG, "WebSocket failure: $msg")
                _connectionState.value = GeminiConnectionState.Error(msg)
                _isModelSpeaking.value = false
                resolveConnect(false)
                onDisconnected?.invoke(msg)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrent(webSocket)) {
                    Log.d(TAG, "ignoring close $code from a superseded socket")
                    return
                }
                Log.d(TAG, "WebSocket closing: $code $reason")

                val current = vertexSession

                // Vertex closes with 1008 when the bearer token is not a
                // valid access token — which, since the token is cached both in
                // the worker and here, most often means "expired", not "wrong".
                // Treating it as fatal made every tap fail identically until an
                // unrelated timer happened to refresh the token; discarding the
                // cached credential and minting a new one recovers in one hop.
                val authRejected = code == 1008 && current != null &&
                    (reason.contains("authentication", true) ||
                        reason.contains("UNAUTHENTICATED", true) ||
                        reason.contains("access token", true))

                if (authRejected && !vertexAuthRetried) {
                    vertexAuthRetried = true
                    Log.w(TAG, "Vertex rejected the token — minting a fresh one and retrying")
                    VertexLive.invalidate()
                    _connectionState.value = GeminiConnectionState.Connecting
                    scope.launch {
                        val fresh = VertexLive.session(force = true)
                        if (fresh != null) {
                            // Keep the model we had already settled on, so an
                            // auth blip does not restart the model walk.
                            val retry = fresh.copy(modelIndex = current!!.modelIndex
                                .coerceAtMost(fresh.models.lastIndex))
                            vertexSession = retry
                            openWebSocket(retry.websocketUrl, retry.token, connectCallback ?: {})
                        } else {
                            Log.e(TAG, "could not mint a fresh Vertex token")
                            _connectionState.value =
                                GeminiConnectionState.Error("Vertex authentication failed")
                            resolveConnect(false)
                            onDisconnected?.invoke("Vertex authentication failed")
                        }
                    }
                    return
                }
                if (authRejected) {
                    // Say which part is missing rather than "connection closed".
                    Log.e(TAG, "Vertex still rejecting the credential after a refresh: $reason")
                    _connectionState.value = GeminiConnectionState.Disconnected
                    _isModelSpeaking.value = false
                    resolveConnect(false)
                    onDisconnected?.invoke(
                        "Vertex rejected the service account credential — check the token, " +
                            "not the network"
                    )
                    return
                }

                // Vertex also closes with 1008 when the publisher model id does
                // not exist in that region. The ids differ from the Developer
                // API's and the native-audio variants get renamed, so walk the
                // candidate list instead of failing the whole session.
                if (code == 1008 && reason.contains("not found", true) && current != null) {
                    val next = current.nextModel()
                    if (next != null) {
                        Log.w(TAG, "model ${current.model} not available — trying ${next.model}")
                        vertexSession = next
                        _connectionState.value = GeminiConnectionState.Connecting
                        scope.launch {
                            openWebSocket(next.websocketUrl, next.token, connectCallback ?: {})
                        }
                        return
                    }
                    Log.e(TAG, "no Vertex Live model available in ${current.location}: ${current.models}")
                }

                _connectionState.value = GeminiConnectionState.Disconnected
                _isModelSpeaking.value = false
                resolveConnect(false)
                onDisconnected?.invoke("Connection closed (code $code: $reason)")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrent(webSocket)) return
                Log.d(TAG, "WebSocket closed: $code $reason")
                _connectionState.value = GeminiConnectionState.Disconnected
                _isModelSpeaking.value = false
            }
        })

        // Timeout after 15 seconds (use Timer so we don't block sendExecutor)
        timeoutTimer = Timer().apply {
            schedule(object : TimerTask() {
                override fun run() {
                    if (_connectionState.value == GeminiConnectionState.Connecting
                        || _connectionState.value == GeminiConnectionState.SettingUp) {
                        Log.e(TAG, "Connection timed out")
                        _connectionState.value = GeminiConnectionState.Error("Connection timed out")
                        resolveConnect(false)
                    }
                }
            }, 15000)
        }
    }

    fun disconnect() {
        timeoutTimer?.cancel()
        timeoutTimer = null
        webSocket?.close(1000, null)
        webSocket = null
        onToolCall = null
        onToolCallCancellation = null
        _connectionState.value = GeminiConnectionState.Disconnected
        _isModelSpeaking.value = false
        resolveConnect(false)
    }

    fun sendAudio(data: ByteArray) {
        if (_connectionState.value != GeminiConnectionState.Ready) return
        sendExecutor.execute {
            val base64 = Base64.encodeToString(data, Base64.NO_WRAP)
            val json = JSONObject().apply {
                put("realtimeInput", JSONObject().apply {
                    put("audio", JSONObject().apply {
                        put("mimeType", "audio/pcm;rate=16000")
                        put("data", base64)
                    })
                })
            }
            webSocket?.send(json.toString())
        }
    }

    /**
     * Send one deliberate photo and wait until it is actually on the wire.
     *
     * [sendVideoFrame] hands off to an executor and returns immediately, which
     * is right for a 2 fps stream and wrong here: the `look` tool returns its
     * result the moment this call comes back, and if the tool response reaches
     * Gemini before the image does, the model answers about a photo it has not
     * been given. Ordering matters, so this blocks until the send completes.
     *
     * Quality is also higher than the stream's. The whole point of an explicit
     * photo is usually to read something — a screen, a label, a page — and JPEG
     * 50 turns small text into mush.
     */
    /**
     * Send one still frame as realtime video input.
     *
     * Downscaled first, and not out of tidiness. The Glance stream path yields
     * 504x896 frames of ~30 KB; the capturePhoto fallback yields 1080x1440,
     * which at quality 85 was 258 KB of JPEG — about 344 KB once base64'd, on
     * the same socket that is simultaneously carrying 16 kHz audio up and
     * native audio down. Writing that much through OkHttp's single writer
     * delayed the keepalive ping past its own 10s deadline and the client tore
     * down a working session with "sent ping but didn't receive pong". The
     * model gets nothing useful from the extra pixels; it cost the whole turn.
     */
    suspend fun sendPhoto(bitmap: Bitmap, quality: Int = 70): Boolean =
        sendPhotoInternal(bitmap, quality, asOrderedTurn = false, maxEdge = 1024)

    /**
     * Send a still frame as an ordered conversation turn.
     *
     * `realtimeInput` is the streaming door: the API documents it as optimised
     * for responsiveness at the cost of deterministic ordering, which is right
     * for a video feed and wrong for "look at this, then answer". A photo sent
     * that way can still be in flight when the function response arrives, so
     * the model answers a question about an image it has not been given — and
     * what it produces then is a guess from the conversation, not from the
     * photo. That is how a desktop chat window got described as a GitHub pull
     * request, then a Telegram chat, then GitHub again.
     *
     * `clientContent` is the ordered door: content is appended to the
     * conversation before anything that follows it. `turnComplete` stays false
     * so the image joins the context without asking for a reply — the reply is
     * triggered by the tool response that follows.
     */
    suspend fun sendPhotoAsTurn(bitmap: Bitmap, quality: Int = 85): Boolean =
        // A larger cap than the streaming path, because this is the one whose
        // job is reading. 1280 at quality 85 lands around 120 KB — a third of
        // the 344 KB that used to stall the keepalive, and legible where 768
        // was not.
        sendPhotoInternal(bitmap, quality, asOrderedTurn = true, maxEdge = 1280)

    private suspend fun sendPhotoInternal(
        bitmap: Bitmap,
        quality: Int,
        asOrderedTurn: Boolean,
        maxEdge: Int,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (_connectionState.value != GeminiConnectionState.Ready) {
                Log.w(TAG, "sendPhoto: session not ready")
                return@withContext false
            }
            try {
                val scaled = downscaleForUpload(bitmap, maxEdge)
                val sentW = scaled.width
                val sentH = scaled.height
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                if (scaled !== bitmap) scaled.recycle()
                val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

                val json = if (asOrderedTurn) {
                    JSONObject().apply {
                        put("clientContent", JSONObject().apply {
                            put("turns", JSONArray().put(JSONObject().apply {
                                put("role", "user")
                                put("parts", JSONArray().put(JSONObject().apply {
                                    put("inlineData", JSONObject().apply {
                                        put("mimeType", "image/jpeg")
                                        put("data", base64)
                                    })
                                }))
                            }))
                            put("turnComplete", false)
                        })
                    }
                } else {
                    JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("video", JSONObject().apply {
                                put("mimeType", "image/jpeg")
                                put("data", base64)
                            })
                        })
                    }
                }

                val sent = webSocket?.send(json.toString()) ?: false
                Log.d(
                    TAG,
                    "sendPhoto: ${bitmap.width}x${bitmap.height} -> " +
                        "${sentW}x${sentH}, ${baos.size()} bytes, q=$quality, " +
                        "channel=${if (asOrderedTurn) "clientContent" else "realtimeInput"}, " +
                        "queued=$sent",
                )
                sent
            } catch (e: Throwable) {
                Log.w(TAG, "sendPhoto failed: ${e.message}")
                false
            }
        }

    /**
     * Cap the long edge before upload.
     *
     * 1024 is chosen to match what the Glance stream already delivers, so the
     * two vision paths put comparable load on the socket instead of one being
     * eight times heavier than the other and only failing on the fallback.
     */
    private fun downscaleForUpload(bitmap: Bitmap, maxEdge: Int = 1024): Bitmap {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longEdge
        val w = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val h = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    fun sendVideoFrame(bitmap: Bitmap) {
        if (_connectionState.value != GeminiConnectionState.Ready) return
        sendExecutor.execute {
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, GeminiConfig.VIDEO_JPEG_QUALITY, baos)
            val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            val json = JSONObject().apply {
                put("realtimeInput", JSONObject().apply {
                    put("video", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", base64)
                    })
                })
            }
            webSocket?.send(json.toString())
        }
    }

    fun sendToolResponse(response: JSONObject) {
        sendExecutor.execute {
            webSocket?.send(response.toString())
        }
    }

    fun sendTextMessage(text: String) {
        if (_connectionState.value != GeminiConnectionState.Ready) return
        sendExecutor.execute {
            val json = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", text)
                        }))
                    }))
                })
            }
            webSocket?.send(json.toString())
        }
    }

    // Private

    private fun resolveConnect(success: Boolean) {
        val cb = connectCallback
        connectCallback = null  // null out BEFORE invoking to prevent re-entrancy
        timeoutTimer?.cancel()
        timeoutTimer = null
        cb?.invoke(success)
    }

    private fun sendSetupMessage(target: WebSocket) {
        val setup = JSONObject().apply {
            put("setup", JSONObject().apply {
                // Vertex wants projects/../locations/../publishers/google/models/..
                put("model", vertexSession?.modelPath ?: GeminiConfig.MODEL)
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("thinkingConfig", JSONObject().apply {
                        put("thinkingBudget", 0)
                    })
                    // Without this the model guesses the language from an 8 kHz
                    // beamformed mic and lands on Korean or Japanese — observed
                    // transcribing English speech as "생일 축하해".
                    // Only on the glasses mic. On the phone's wideband mic, detection is reliable and
                    // leaving the language free is what lets Hindi and English both work.
                    if (com.meta.wearable.dat.externalsampleapps.cameraaccess.settings.SettingsManager.useGlassesMic) {
                        put("speechConfig", JSONObject().apply {
                            put("languageCode", GeminiConfig.LANGUAGE_CODE)
                        })
                    }
                })
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", GeminiConfig.systemInstruction)
                    }))
                })
                put("tools", JSONArray().put(JSONObject().apply {
                    put("functionDeclarations", ToolDeclarations.allDeclarationsJSON())
                }))
                put("realtimeInputConfig", JSONObject().apply {
                    put("automaticActivityDetection", JSONObject().apply {
                        put("disabled", false)
                        put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                        put("silenceDurationMs", 500)
                        put("prefixPaddingMs", 40)
                    })
                    put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                    put("turnCoverage", "TURN_INCLUDES_ALL_INPUT")
                })
                // Both values set explicitly. VisionClaw set only targetTokens
                // (80000); Vertex defaults triggerTokens to 32000 and requires
                // target <= trigger, so it rejects the session with
                //   1007 Context window target tokens must be less than or
                //        equal to trigger tokens
                // The Developer API used a different default and let it pass.
                // trigger = when compression kicks in, target = what it
                // compresses down to, so target must always be the smaller.
                put("contextWindowCompression", JSONObject().apply {
                    put("triggerTokens", 32000)
                    put("slidingWindow", JSONObject().apply {
                        put("targetTokens", 16000)
                    })
                })
                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
            })
        }
        // Send directly (not via sendExecutor) to ensure it's the first message
        target.send(setup.toString())
    }

    private fun handleMessage(text: String) {
        try {
            val json = JSONObject(text)

            // Setup complete
            if (json.has("setupComplete")) {
                _connectionState.value = GeminiConnectionState.Ready
                resolveConnect(true)
                return
            }

            // GoAway
            if (json.has("goAway")) {
                val goAway = json.getJSONObject("goAway")
                val seconds = goAway.optJSONObject("timeLeft")?.optInt("seconds", 0) ?: 0
                _connectionState.value = GeminiConnectionState.Disconnected
                _isModelSpeaking.value = false
                onDisconnected?.invoke("Server closing (time left: ${seconds}s)")
                return
            }

            // Tool call
            val toolCall = GeminiToolCall.fromJSON(json)
            if (toolCall != null) {
                Log.d(TAG, "Tool call received: ${toolCall.functionCalls.size} function(s)")
                onToolCall?.invoke(toolCall)
                return
            }

            // Tool call cancellation
            val cancellation = GeminiToolCallCancellation.fromJSON(json)
            if (cancellation != null) {
                Log.d(TAG, "Tool call cancellation: ${cancellation.ids.joinToString()}")
                onToolCallCancellation?.invoke(cancellation)
                return
            }

            // Server content
            if (json.has("serverContent")) {
                val serverContent = json.getJSONObject("serverContent")

                if (serverContent.optBoolean("interrupted", false)) {
                    _isModelSpeaking.value = false
                    onInterrupted?.invoke()
                    return
                }

                if (serverContent.has("modelTurn")) {
                    val modelTurn = serverContent.getJSONObject("modelTurn")
                    if (modelTurn.has("parts")) {
                        val parts = modelTurn.getJSONArray("parts")
                        for (i in 0 until parts.length()) {
                            val part = parts.getJSONObject(i)
                            if (part.has("inlineData")) {
                                val inlineData = part.getJSONObject("inlineData")
                                val mimeType = inlineData.optString("mimeType", "")
                                if (mimeType.startsWith("audio/pcm")) {
                                    val base64Data = inlineData.optString("data", "")
                                    if (base64Data.isNotEmpty()) {
                                        val audioData = Base64.decode(base64Data, Base64.DEFAULT)
                                        if (!_isModelSpeaking.value) {
                                            _isModelSpeaking.value = true
                                            if (lastUserSpeechEnd > 0 && !responseLatencyLogged) {
                                                val latency = System.currentTimeMillis() - lastUserSpeechEnd
                                                Log.d(TAG, "[Latency] ${latency}ms (user speech end -> first audio)")
                                                responseLatencyLogged = true
                                            }
                                        }
                                        onAudioReceived?.invoke(audioData)
                                    }
                                }
                            } else if (part.has("text")) {
                                Log.d(TAG, part.getString("text"))
                            }
                        }
                    }
                }

                if (serverContent.optBoolean("turnComplete", false)) {
                    _isModelSpeaking.value = false
                    responseLatencyLogged = false
                    onTurnComplete?.invoke()
                }

                if (serverContent.has("inputTranscription")) {
                    val transcription = serverContent.getJSONObject("inputTranscription")
                    val transcriptText = transcription.optString("text", "")
                    if (transcriptText.isNotEmpty()) {
                        Log.d(TAG, "You: $transcriptText")
                        lastUserSpeechEnd = System.currentTimeMillis()
                        responseLatencyLogged = false
                        onInputTranscription?.invoke(transcriptText)
                    }
                }

                if (serverContent.has("outputTranscription")) {
                    val transcription = serverContent.getJSONObject("outputTranscription")
                    val transcriptText = transcription.optString("text", "")
                    if (transcriptText.isNotEmpty()) {
                        Log.d(TAG, "AI: $transcriptText")
                        onOutputTranscription?.invoke(transcriptText)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing message: ${e.message}")
        }
    }
}
