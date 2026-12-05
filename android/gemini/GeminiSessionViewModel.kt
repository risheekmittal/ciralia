package com.meta.wearable.dat.externalsampleapps.cameraaccess.gemini

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.OpenClawBridge
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.OpenClawEventClient
import com.meta.wearable.dat.externalsampleapps.cameraaccess.settings.SettingsManager
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.OpenClawConnectionState
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.ToolCallRouter
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.ToolCallStatus
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.StreamingMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.AudioRoute
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.CiraliaChat
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.CiraliaVoice
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.DeployWatch
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.VertexLive
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.Glance
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.MediaGate
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.LatestFrame
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.LookTool
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.MusicTool
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.Narrator
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.UserSpeech
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.StageWords
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia.CiraliaClient

/**
 * What the session is doing, in the wearer's terms rather than the socket's.
 *
 * Exists because "Listening" was being spoken the instant the touchpad was
 * tapped, while the token fetch and the WebSocket handshake still had four or
 * five seconds to run. Everything said in that window went nowhere. The phases
 * are what the app shows and what the announcements are keyed to.
 */
enum class CiraliaPhase(val label: String) {
    Idle("Idle"),
    Starting("Starting Ciralia"),
    Connecting("Opening the audio channel"),
    Listening("Listening"),
    Thinking("Working"),
    Speaking("Speaking");
}

data class GeminiUiState(
    val phase: CiraliaPhase = CiraliaPhase.Idle,
    val isGeminiActive: Boolean = false,
    val connectionState: GeminiConnectionState = GeminiConnectionState.Disconnected,
    val isModelSpeaking: Boolean = false,
    val errorMessage: String? = null,
    val userTranscript: String = "",
    /** What Ciralia understood the wearer to mean; shown instead of the raw transcript. */
    val understood: String = "",
    val aiTranscript: String = "",
    val toolCallStatus: ToolCallStatus = ToolCallStatus.Idle,
    val openClawConnectionState: OpenClawConnectionState = OpenClawConnectionState.NotConfigured,
)

class GeminiSessionViewModel : ViewModel() {
    companion object {
        private const val TAG = "GeminiSessionVM"

        /** Silence after which the mic closes itself. */
        const val IDLE_TIMEOUT_MS = 120_000L

        /**
         * How much pre-connection speech to hold: ~100ms per chunk, so 12
         * seconds. Long enough to cover the worst cold start observed, short
         * enough that a stalled connection cannot replay a whole conversation
         * at Gemini the moment it recovers.
         */
        private const val PREBUFFER_CHUNKS = 120

        /** Past this, say something — the wearer is wondering if the tap took. */
        private const val SLOW_CONNECT_MS = 1_200L

        /** Spoken by the wearer to close the mic, matched locally. */
        /** How long the transcript must be quiet before a stage reply is sent. */
        private const val STAGE_SETTLE_MS = 700L

        private val STOP_PHRASE =
            Regex("\\b(stop|quit|cancel|end)\\s+(the\\s+)?listen(ing)?\\b|\\bstop listening\\b|\\bgo to sleep\\b|\\bthat'?s all for now\\b",
                RegexOption.IGNORE_CASE)
    }

    private val _uiState = MutableStateFlow(GeminiUiState())
    val uiState: StateFlow<GeminiUiState> = _uiState.asStateFlow()

    private val geminiService = GeminiLiveService()
    private val openClawBridge = OpenClawBridge()
    private var toolCallRouter: ToolCallRouter? = null
    private val audioManager = AudioManager()
    private val eventClient = OpenClawEventClient()
    private var lastVideoFrameTime: Long = 0
    private var stateObservationJob: Job? = null

    // ── Listening never runs indefinitely ────────────────────────────────
    // Once open, a Live session streams the glasses mic continuously — every
    // conversation in the room, not just what is aimed at Ciralia. The gesture
    // cannot close it either, because HFP kills media-button delivery. So it
    // closes itself: two minutes of silence and it stops, and says so.
    private var idleTimeoutJob: Job? = null
    private var stageJob: Job? = null
    private var lastHeardAt: Long = 0L

    var streamingMode: StreamingMode = StreamingMode.GLASSES

    fun startSession() {
        if (_uiState.value.isGeminiActive) return

        // Either path is enough. Vertex needs no Gemini API key at all — it
        // authenticates with a token minted by the Ciralia worker.
        if (!GeminiConfig.isConfigured && !VertexLive.isConfigured) {
            _uiState.value = _uiState.value.copy(
                errorMessage = "No Gemini access configured. Add a Gemini API key in Settings, " +
                    "or set ciraliaEndpoint/ciraliaToken in Secrets.kt to use Vertex."
            )
            return
        }

        _uiState.value = _uiState.value.copy(
            isGeminiActive = true, phase = CiraliaPhase.Starting)

        // ── Capture starts now, not when the socket is ready ─────────────────
        // Opening a Live session takes 4-5 seconds: fetch a Vertex token, TLS,
        // WebSocket upgrade, setup exchange. People start talking the moment
        // they hear anything, so everything said in that window used to be
        // dropped on the floor and the request had to be repeated.
        //
        // Now the microphone opens immediately and the audio waits in a bounded
        // queue until the socket can take it. Bounded because holding minutes of
        // speech and then replaying it at Gemini would be worse than losing it.
        val prebuffer = ArrayDeque<ByteArray>()
        var socketReady = false

        audioManager.onAudioCaptured = lambda@{ data ->
            // Never feed Ciralia its own voice. The speakers and the microphone
            // are on the same pair of glasses; without this, everything it says
            // comes straight back as wearer speech.
            if (CiraliaVoice.isSpeaking) return@lambda
            // Same reason, different source. A song playing through the glasses
            // reaches the same microphone, and the model transcribes lyrics as
            // instructions — that is where `music {query=Safe and Sound}` came
            // from when the wearer had said nothing of the kind.
            if (MediaGate.isPlaying) return@lambda
            // Phone mode: mute mic while model speaks to prevent echo
            if (streamingMode == StreamingMode.PHONE && geminiService.isModelSpeaking.value) return@lambda

            if (!socketReady) {
                synchronized(prebuffer) {
                    prebuffer.addLast(data)
                    while (prebuffer.size > PREBUFFER_CHUNKS) prebuffer.removeFirst()
                }
                return@lambda
            }
            geminiService.sendAudio(data)
        }

        // Logged, never spoken. This used to say "I am not getting any sound
        // from the microphone", and it said it every forty-five seconds.
        //
        // The premise was wrong. It assumed a live microphone always returns a
        // noise floor, so exact zeros must mean the audio path is dead. These
        // glasses apply noise suppression on the SCO path and emit *exact
        // zeros* when nobody is speaking — so six seconds of the wearer
        // thinking looks byte-for-byte identical to a dead microphone.
        //
        // On this hardware the two cases cannot be told apart from the samples,
        // which means the sentence was a confident claim about something
        // unknowable — the precise failure this system exists to refuse. The
        // condition it was written for (background recording denied) is now
        // prevented at the manifest level by the microphone service type.
        audioManager.onMicDead = {
            Log.w(TAG, "microphone has been digitally silent for a while — " +
                "expected when nobody is speaking, only a fault if it never recovers")
        }

        // Open the mic before anything network-bound happens.
        try {
            audioManager.startCapture()
        } catch (e: Exception) {
            Log.e(TAG, "mic capture failed", e)
            _uiState.value = _uiState.value.copy(
                errorMessage = "Mic capture failed: ${e.message}",
                isGeminiActive = false, phase = CiraliaPhase.Idle)
            CiraliaVoice.speak("I could not open the microphone.")
            return
        }

        // Say which microphone won.
        //
        // Falling back to the handset is not a crash and not silence — it
        // produces a perfectly good session that simply cannot hear anyone
        // wearing the glasses, which is indistinguishable from the glasses mic
        // being bad until you happen to hold the phone up and watch it start
        // working. One sentence removes that entire class of confusion.
        // PHONE only, never PENDING. A slow Bluetooth stack that takes a second
        // to bring SCO up is not a fallback, and warning about it every time
        // would make the message worthless on the day it is true.
        if (AudioRoute.lastResult == AudioRoute.Result.PHONE) {
            Log.w(TAG, "capturing from ${AudioRoute.activeName}, not the glasses")
            CiraliaVoice.speak(
                "I could not reach the glasses microphone, so I am listening through the " +
                    "phone. Check the glasses are connected for calls, not just media.")
        }

        geminiService.onAudioReceived = { data ->
            // Dropped while a stage reply is with the worker: the model would
            // otherwise answer "rehne do" itself ("I've discarded the changes")
            // before the worker has done anything.
            if (!StageWords.modelMuted) audioManager.playAudio(data)
        }

        // From here on, Ciralia says everything.
        //
        // Deploy narration used to go straight to Android TTS, so a second
        // voice cut across her mid-sentence to announce a build stage. It now
        // goes into the session and comes back in her own voice, in order.
        // Returning false — no socket yet, or she is already mid-sentence and
        // an injected turn would interrupt her — falls back to the phone.
        Narrator.attach { line ->
            val live = geminiService.connectionState.value is GeminiConnectionState.Ready
            if (!live) false
            else runCatching {
                geminiService.sendTextMessage(
                    "Say exactly this to the wearer and nothing else, no preamble, " +
                        "no commentary, do not rephrase it: $line")
                true
            }.getOrDefault(false)
        }

        geminiService.onInterrupted = {
            audioManager.stopPlayback()
        }

        geminiService.onTurnComplete = {
            // Commit the finished turn to the shared conversation, so the app
            // shows what was actually said rather than a live-updating fragment.
            // The bubble shows what Ciralia understood. Only small talk, where no
            // request was formed, falls back to the transcript.
            val last = CiraliaClient.lastIfFresh()
            CiraliaChat.user(
                last?.understood?.ifBlank { null } ?: _uiState.value.understood.ifBlank { _uiState.value.userTranscript },
                CiraliaChat.Source.Voice)
            CiraliaChat.ciralia(_uiState.value.aiTranscript, CiraliaChat.Source.Voice, last?.trace)
            CiraliaClient.last = null
            // A real boundary, and more reliable than any silence timer: what
            // they say next is a new utterance no matter how fast they say it.
            UserSpeech.endUtterance()
            _uiState.value = _uiState.value.copy(userTranscript = "", understood = "")
        }

        geminiService.onInputTranscription = { text ->
            lastHeardAt = System.currentTimeMillis()
            // One source of truth for "what the wearer said".
            //
            // The UI used to keep its own running string, concatenated the same
            // naive way UserSpeech did, and reset only on turn completion. So
            // the screen showed the same fused nonsense the confirmation gate
            // was choking on — "deployKeep 98." — while the log printed each
            // clean utterance and looked completely fine. Two accumulators
            // meant two chances to be wrong; now there is one.
            UserSpeech.append(text)
            val heard = UserSpeech.current()
            _uiState.value = _uiState.value.copy(userTranscript = heard, aiTranscript = "")

            // "Stop listening" is handled here, not as a tool call.
            //
            // Asking the model to close the microphone means the request has to
            // survive a round trip through the thing you are trying to switch
            // off — and Gemini frequently answers "okay, I've stopped listening"
            // while the socket stays wide open. This is the one command that
            // must never depend on the model's cooperation.
            if (STOP_PHRASE.containsMatchIn(heard)) {
                Log.d(TAG, "wearer asked to stop listening")
                CiraliaVoice.speak("Stopped listening.")
                stopSession()
            }

            // Stage replies ("doosra wala", "ruko", "deploy kar do", "rehne do")
            // go to the worker from here, not through a tool call the model may
            // never make. Debounced so the whole utterance is in before it goes.
            stageJob?.cancel()
            if (StageWords.matches(heard)) Log.d(TAG, "stage word? armed=${StageWords.armed} heard=\"$heard\"")
            if (StageWords.armed && StageWords.matches(heard)) {
                stageJob = viewModelScope.launch {
                    delay(STAGE_SETTLE_MS)
                    // recent(), not current(): a fast turn boundary may already have
                    // moved the utterance into the grace copy.
                    val said = UserSpeech.recent()
                    if (!StageWords.matches(said) || StageWords.justHandled) {
                        Log.d(TAG, "stage word not sent: said=\"$said\" handled=${StageWords.justHandled}")
                        return@launch
                    }
                    Log.d(TAG, "stage reply straight to the worker: \"$said\"")
                    _uiState.value = _uiState.value.copy(understood = StageWords.meaning(said))
                    StageWords.markHandled()
                    StageWords.muteModelUntil = System.currentTimeMillis() + 15_000
                    audioManager.stopPlayback()
                    val reply = CiraliaClient.send(said)
                    StageWords.muteModelUntil = 0
                    StageWords.markHandled()
                    Narrator.say(reply.speak)
                }
            }
        }

        geminiService.onOutputTranscription = { text ->
            // Text of a reply whose audio was dropped (StageWords) must not show either:
            // a caption with no voice behind it is what the wearer saw and reported.
            if (!StageWords.modelMuted) {
                _uiState.value = _uiState.value.copy(
                    aiTranscript = _uiState.value.aiTranscript + text
                )
            }
        }

        geminiService.onDisconnected = { reason ->
            if (_uiState.value.isGeminiActive) {
                stopSession()
                _uiState.value = _uiState.value.copy(
                    errorMessage = "Connection lost: ${reason ?: "Unknown error"}"
                )
                // Say it. A Toast is useless with the phone in your pocket, and
                // "Listening" followed by silence is indistinguishable from a
                // broken app.
                CiraliaVoice.speak(describeGeminiFailure(reason))
            }
        }

        // Check OpenClaw and start session
        viewModelScope.launch {
            openClawBridge.checkConnection()
            openClawBridge.resetSession()

            // Wire tool call handling
            toolCallRouter = ToolCallRouter(openClawBridge, viewModelScope)

            geminiService.onToolCall = { toolCall ->
                for (call in toolCall.functionCalls) {
                    // The model's own reading of the request is the "understood" line,
                    // unless the app already labelled a stage reply itself.
                    val asked = call.args["request"]?.toString()?.trim().orEmpty()
                    if (asked.isNotEmpty() && _uiState.value.understood.isBlank() && !StageWords.justHandled) {
                        _uiState.value = _uiState.value.copy(understood = asked)
                    }
                    toolCallRouter?.handleToolCall(call) { response ->
                        geminiService.sendToolResponse(response)
                    }
                }
            }

            geminiService.onToolCallCancellation = { cancellation ->
                toolCallRouter?.cancelToolCalls(cancellation.ids)
            }

            // How a photo reaches the model. A function response carries text
            // only, so the image goes in as realtime video input and the tool
            // result just tells the model to look at it.
            // The ordered channel, not the streaming one. A `look` photo has to
            // be in the conversation before the tool response that tells the
            // model to look at it; realtime video input makes no such promise.
            LookTool.attach { bitmap ->
                LatestFrame.set(bitmap)
                geminiService.sendPhotoAsTurn(bitmap)
            }

            // Auto-close on silence.
            lastHeardAt = System.currentTimeMillis()
            idleTimeoutJob = viewModelScope.launch {
                while (isActive) {
                    delay(5_000)
                    if (!_uiState.value.isGeminiActive) break
                    val idleMs = System.currentTimeMillis() - lastHeardAt
                    if (idleMs > IDLE_TIMEOUT_MS) {
                        // Not while a production change is running.
                        //
                        // The touchpad cannot reopen a session — HFP swallows
                        // the media keys — so closing here means the one word
                        // that matters most, "roll back", cannot be said. It
                        // fired at 02:31:29 during a live deploy: the watch
                        // survived on its own scope and kept narrating into an
                        // ear that could no longer answer back.
                        if (DeployWatch.isWatching) {
                            Log.d(TAG, "idle ${idleMs}ms but a deploy is in flight — staying open")
                            lastHeardAt = System.currentTimeMillis()
                            continue
                        }
                        Log.d(TAG, "idle ${idleMs}ms — closing session, mic off")
                        CiraliaVoice.speak("Stopped listening.")
                        stopSession()
                        break
                    }
                }
            }

            // Observe service state
            stateObservationJob = viewModelScope.launch {
                while (isActive) {
                    delay(100)
                    val s = _uiState.value
                    val speaking = geminiService.isModelSpeaking.value
                    _uiState.value = s.copy(
                        connectionState = geminiService.connectionState.value,
                        isModelSpeaking = speaking,
                        toolCallStatus = openClawBridge.lastToolCallStatus.value,
                        openClawConnectionState = openClawBridge.connectionState.value,
                        phase = when {
                            !s.isGeminiActive -> CiraliaPhase.Idle
                            s.phase == CiraliaPhase.Starting ||
                                s.phase == CiraliaPhase.Connecting -> s.phase
                            s.toolCallStatus.isActive -> CiraliaPhase.Thinking
                            speaking -> CiraliaPhase.Speaking
                            else -> CiraliaPhase.Listening
                        },
                    )
                }
            }

            // If connecting is quick, say nothing — an extra sentence is worse
            // than a second of silence. If it drags, narrate, because by then
            // the wearer is wondering whether the tap registered at all.
            val narrator = viewModelScope.launch {
                delay(SLOW_CONNECT_MS)
                if (_uiState.value.isGeminiActive && !socketReady) {
                    _uiState.value = _uiState.value.copy(phase = CiraliaPhase.Connecting)
                    CiraliaVoice.speak("Opening the audio channel.")
                }
            }

            // Connect to Gemini
            geminiService.connect { setupOk ->
                narrator.cancel()
                if (setupOk) viewModelScope.launch { CiraliaClient.presence(true) }
                if (!setupOk) {
                    val msg = when (val state = geminiService.connectionState.value) {
                        is GeminiConnectionState.Error -> state.message
                        else -> "Failed to connect to Gemini"
                    }
                    _uiState.value = _uiState.value.copy(errorMessage = msg)
                    CiraliaVoice.speak(describeGeminiFailure(msg))
                    audioManager.stopCapture()
                    geminiService.disconnect()
                    stateObservationJob?.cancel()
                    _uiState.value = _uiState.value.copy(
                        isGeminiActive = false,
                        phase = CiraliaPhase.Idle,
                        connectionState = GeminiConnectionState.Disconnected
                    )
                    return@connect
                }

                // Now — and only now — is it true.
                CiraliaVoice.speak("Listening.")
                _uiState.value = _uiState.value.copy(phase = CiraliaPhase.Listening)

                // Release everything said while the socket was still opening,
                // oldest first, so the request arrives in the order it was made.
                val held = synchronized(prebuffer) {
                    val copy = prebuffer.toList()
                    prebuffer.clear()
                    socketReady = true
                    copy
                }
                if (held.isNotEmpty()) {
                    Log.d(TAG, "flushing ${held.size} chunks (~${held.size * 100}ms) captured before connect")
                    held.forEach { geminiService.sendAudio(it) }
                }

                // Connect to OpenClaw event stream for proactive notifications
                if (SettingsManager.proactiveNotificationsEnabled) {
                    eventClient.onNotification = { text ->
                        val state = _uiState.value
                        if (state.isGeminiActive && state.connectionState == GeminiConnectionState.Ready) {
                            geminiService.sendTextMessage(text)
                        }
                    }
                    eventClient.connect()
                }
            }
        }
    }

    /**
     * Plain-language version of a Gemini failure, for speech.
     *
     * The quota case is called out specifically because it matters: the Ciralia
     * endpoint runs on Vertex and is unaffected, so the brief still works even
     * when the live voice session cannot start. "Out of credit" tells you that;
     * "connection lost" does not.
     */
    private fun describeGeminiFailure(raw: String?): String {
        val r = (raw ?: "").lowercase()
        return when {
            r.contains("credit") || r.contains("quota") || r.contains("exhausted") ->
                "Voice chat is out of credit. The brief still works, triple tap for that."
            r.contains("api key") || r.contains("unauthor") || r.contains("permission") ->
                "Voice chat could not authenticate."
            // A keepalive timeout is not a failure to connect — the session was
            // up and talking. Saying "could not connect" sent me looking at
            // credentials for a link that had already worked for thirty
            // seconds. Name what actually happened.
            r.contains("pong") || r.contains("ping") ->
                "Voice chat lost the connection mid-answer. Tap to start again."
            r.contains("timeout") || r.contains("timed out") ->
                "Voice chat timed out. Tap to start again."
            r.isBlank() -> "Voice chat disconnected."
            else -> "Voice chat could not connect."
        }
    }

    fun stopSession() {
        // The overlay on the Mac stops saying "Listening" (CiraliaClient.presence).
        kotlinx.coroutines.GlobalScope.launch { CiraliaClient.presence(false) }
        // Hand the voice back to the phone. A DeployWatch outlives the session
        // it was started from, and without this it would keep trying to speak
        // through a socket that is closing.
        Narrator.detach()
        UserSpeech.endUtterance()

        // Put the music back on, if opening this session is what stopped it.
        // Only ever something we paused ourselves, and only within the window —
        // resuming what the wearer paused by hand is the assistant deciding
        // what they wanted.
        MusicTool.resumeAfterVoice()

        // The camera must not outlive the conversation. Glance keeps the session
        // warm for a follow-up question; once there is nobody to ask one, that
        // is just the radio running for no reason.
        Glance.closeNow()
        LookTool.detach()
        UserSpeech.clear()
        idleTimeoutJob?.cancel()
        idleTimeoutJob = null
        eventClient.disconnect()
        toolCallRouter?.cancelAll()
        toolCallRouter = null
        audioManager.stopCapture()
        geminiService.disconnect()
        stateObservationJob?.cancel()
        stateObservationJob = null
        _uiState.value = GeminiUiState()
    }

    fun sendVideoFrameIfThrottled(bitmap: Bitmap) {
        // Keep the newest frame regardless of throttling or session state, so a
        // Ciralia tool call can attach what the wearer is actually looking at.
        // Gemini sees the stream but only words reach the tool, so "change the
        // font on this" would otherwise arrive with no referent at all.
        LatestFrame.set(bitmap)

        if (!SettingsManager.videoStreamingEnabled) return
        if (!_uiState.value.isGeminiActive) return
        if (_uiState.value.connectionState != GeminiConnectionState.Ready) return
        val now = System.currentTimeMillis()
        if (now - lastVideoFrameTime < GeminiConfig.VIDEO_FRAME_INTERVAL_MS) return
        lastVideoFrameTime = now
        geminiService.sendVideoFrame(bitmap)
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }

    override fun onCleared() {
        super.onCleared()
        stopSession()
    }
}
