package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One conversation, whether it arrives by voice or by typing.
 *
 * The server already keeps a single unbroken thread — that was a deliberate
 * decision after Meta AI's habit of forgetting everything between sessions —
 * so the app has no business keeping a second, separate history per input
 * method. Speaking a question and typing the follow-up should be the same
 * conversation, because to the person having it, it is.
 *
 * Held in an object rather than a view model so it survives the screen being
 * closed and the phone going in a pocket, which is the normal case.
 *
 * WHY THERE IS A LOCAL COPY AT ALL
 * -------------------------------
 * The obvious answer to "where does the history live" is the server, and that
 * is where Ciralia's memory lives. But it is not sufficient here, for two
 * reasons that only became clear once the app was actually used:
 *
 *  1. Most of a spoken conversation never reaches the server. Voice goes to
 *     Gemini Live directly; the Ciralia worker only ever sees a turn if a tool
 *     was called. Ask Gemini a general question and the server has no idea it
 *     happened. Hydrating from the server would restore a handful of Ciralia
 *     actions and silently drop everything else — worse than showing nothing,
 *     because it looks complete.
 *  2. The server thread keeps 14 verbatim turns and folds the rest into a
 *     summary. That is right for a planner prompt and wrong for a transcript.
 *
 * So: the file is the transcript, the server is the memory, and hydrate()
 * merges what the server knows that this device does not.
 */
object CiraliaChat {

    private const val TAG = "CiraliaChat"
    private const val MAX_MESSAGES = 200

    enum class Source { Voice, Typed, System }

    data class Message(
        val fromUser: Boolean,
        val text: String,
        val source: Source,
        val ts: Long = System.currentTimeMillis(),
        val pending: Boolean = false,
        /** One line of what the agent did for this reply: intent · model · time. */
        val trace: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @Volatile private var store: File? = null

    /**
     * Load the transcript from disk. Call once, from Application/Activity start.
     *
     * An incremental install keeps app data, so this survives a rebuild — which
     * is the case that prompted it. A full uninstall does not, and nothing can
     * change that.
     */
    fun init(context: Context) {
        if (store != null) return
        val f = File(context.applicationContext.filesDir, "ciralia_chat.json")
        store = f
        scope.launch(Dispatchers.IO) {
            val loaded = readFrom(f)
            if (loaded.isNotEmpty()) {
                // Anything already said in this process wins the tail.
                val live = _messages.value
                _messages.value = (loaded + live).takeLast(MAX_MESSAGES)
                Log.d(TAG, "restored ${loaded.size} messages from disk")
            }
        }
    }

    private fun readFrom(f: File): List<Message> = try {
        if (!f.exists()) emptyList() else {
            val arr = JSONArray(f.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(Message(
                        fromUser = o.optBoolean("u"),
                        text = o.optString("t"),
                        source = runCatching { Source.valueOf(o.optString("s")) }
                            .getOrDefault(Source.Voice),
                        ts = o.optLong("ts"),
                        trace = o.optString("tr", "").ifBlank { null },
                    ))
                }
            }
        }
    } catch (e: Exception) {
        // A corrupt transcript must not take the app down with it.
        Log.w(TAG, "could not read transcript: ${e.message}")
        emptyList()
    }

    /**
     * Written on every change, off the main thread.
     *
     * Deliberately a whole-file rewrite rather than an append: the list is
     * capped at 200 messages, so the file stays tens of kilobytes, and a
     * truncated append would be far harder to recover from than a rewrite.
     */
    private fun persist() {
        val f = store ?: return
        val snapshot = _messages.value
        scope.launch(Dispatchers.IO) {
            try {
                val arr = JSONArray()
                snapshot.forEach {
                    arr.put(JSONObject().apply {
                        put("u", it.fromUser)
                        put("t", it.text)
                        it.trace?.let { tr -> put("tr", tr) }
                        put("s", it.source.name)
                        put("ts", it.ts)
                    })
                }
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.writeText(arr.toString())
                tmp.renameTo(f)          // atomic swap; never a half-written file
            } catch (e: Exception) {
                Log.w(TAG, "could not save transcript: ${e.message}")
            }
        }
    }

    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()

    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending.asStateFlow()

    fun add(message: Message) {
        _messages.value = (_messages.value + message).takeLast(MAX_MESSAGES)
        persist()
    }

    fun user(text: String, source: Source = Source.Voice) {
        if (text.isBlank()) return
        add(Message(fromUser = true, text = text.trim(), source = source))
    }

    fun ciralia(text: String, source: Source = Source.Voice, trace: String? = null) {
        if (text.isBlank()) return
        add(Message(fromUser = false, text = text.trim(), source = source, trace = trace))
    }

    fun system(text: String) {
        add(Message(fromUser = false, text = text, source = Source.System))
    }

    fun clear() {
        _messages.value = emptyList()
        persist()
    }

    @Volatile private var hydrated = false

    /**
     * Pull the conversation that already exists on the server.
     *
     * The thread is deliberately server-side and continuous — a decision made
     * because starting from nothing every session was the single most annoying
     * thing about the assistant this replaces. But the app kept its own empty
     * in-memory list, so opening it showed a blank screen as though none of it
     * had happened. The history was there the whole time; nothing was asking
     * for it.
     *
     * Runs once per process, and merges rather than replaces: the local
     * transcript is now the fuller record, so anything the server returns that
     * this device already has is dropped. Without that check, every launch
     * after a restore would show the last few turns twice.
     */
    fun hydrate(force: Boolean = false) {
        if (hydrated && !force) return
        hydrated = true
        scope.launch {
            val turns = CiraliaClient.thread() ?: run {
                hydrated = false          // let a later open try again
                return@launch
            }
            if (turns.isEmpty()) return@launch

            val restored = buildList {
                for (t in turns) {
                    // CI notifications are recorded in the thread as things
                    // Ciralia was told, with no spoken reply. They belong in the
                    // history as events, not as either side of the conversation.
                    val isCi = t.via == "github-actions" || t.via == "notification"
                    if (isCi) {
                        if (t.user.isNotBlank()) add(
                            Message(false, t.user, Source.System, t.ts))
                        continue
                    }
                    // What Ciralia understood, never the raw transcript; old turns have only `user`.
                    val said = t.understood.ifBlank { t.user }
                    if (said.isNotBlank()) add(
                        Message(true, said, Source.Voice, t.ts))
                    if (t.speak.isNotBlank()) add(
                        Message(false, t.speak, Source.Voice, t.ts))
                }
            }

            // Keyed on side + text rather than timestamp: the server's ts is
            // when the worker recorded the turn, the local one is when the
            // phone did, and they are never equal.
            val local = _messages.value
            val seen = local.mapTo(HashSet()) { it.fromUser to it.text }
            val fresh = restored.filter { (it.fromUser to it.text) !in seen }
            if (fresh.isEmpty()) {
                Log.d(TAG, "server thread had nothing this device was missing")
                return@launch
            }

            // Merge by time so a turn restored from the server sits where it
            // actually happened, not bolted on at the front.
            _messages.value = (local + fresh)
                .sortedBy { it.ts }
                .takeLast(MAX_MESSAGES)
            Log.d(TAG, "merged ${fresh.size} turns from the server thread")
            persist()
        }
    }

    /**
     * Send a typed message.
     *
     * Typed input deliberately does NOT carry `user_said`. That field is the
     * microphone transcript and exists to prove a confirmation phrase came from
     * the wearer's mouth; a typed message is already unambiguously the user's
     * own words, and the server treats a missing transcript as "not a voice
     * client" and falls back to matching the text itself.
     */
    fun send(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || _sending.value) return

        user(trimmed, Source.Typed)
        _sending.value = true

        scope.launch {
            val reply = try {
                CiraliaClient.send(trimmed, type = "text")
            } catch (e: Exception) {
                Log.w(TAG, "send failed", e)
                null
            }
            _sending.value = false

            if (reply == null) {
                system("Could not reach Ciralia.")
                return@launch
            }
            ciralia(reply.speak, Source.Typed, CiraliaClient.lastIfFresh()?.trace)

            // Typed changes get followed too, but silently — you are looking at
            // the screen, so the stages belong on it, not in your ear.
            if (reply.ok && !reply.needsConfirm &&
                (reply.intent == "deploy" || reply.intent == "rollback")) {
                DeployWatch.start(scope, speak = false)
            }
        }
    }
}
