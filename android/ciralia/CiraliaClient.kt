package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.Secrets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Talks to POST /api/ciralia. One event in, one spoken sentence out.
 *
 * The only stateful thing here is [confirmToken]: when Ciralia asks you to
 * confirm a production change it returns a signed token, and the next request
 * must echo it back. Without that the server falls back to a KV lookup that is
 * eventually consistent — which in practice meant every "ship it" had to be
 * said twice.
 */
object CiraliaClient {

    private const val TAG = "Ciralia"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)   // planner + Vertex + a stage compare (render on phone and desktop)
        .build()

    /** One thread server-side, so this only groups requests. */
    private val sessionId: String = UUID.randomUUID().toString().take(12)

    @Volatile private var confirmToken: String? = null

    data class Reply(
        val ok: Boolean,
        val speak: String,
        val intent: String,
        val needsConfirm: Boolean,
        /** "ship it" for production changes, "yes" otherwise, null if none. */
        val confirmWith: String?,
        val servedBy: String?,
        val errorDetail: String?,
        /**
         * The request had nothing to do with the user's own work.
         *
         * Not an error and not a refusal — the planner is a tool, and a car
         * price is simply not its subject. The voice model that called it can
         * answer from its own knowledge, and did so correctly for the same
         * question before it started routing them here.
         */
        val offTopic: Boolean = false,
        /** The sentence came from live search rather than a model's weights. */
        val grounded: Boolean = false,
        /** Where the grounded answer came from. For the log, not for speech. */
        val groundedSources: List<String> = emptyList(),
        /** What Ciralia understood the request to be (shown instead of the raw transcript). */
        val understood: String = "",
    )

    /**
     * The last reply, for the screen: what was understood and a one-line agent trace
     * ("stage_compare · gemini-3.5-flash-lite · 12.6 s"). Read right after a voice turn ends.
     */
    data class Last(val understood: String, val trace: String, val at: Long)
    @Volatile var last: Last? = null
    fun lastIfFresh(ms: Long = 30_000): Last? = last?.takeIf { System.currentTimeMillis() - it.at < ms }

    /**
     * @param text      what the wearer said, verbatim — do not summarise it.
     * @param imageB64  optional JPEG from Stream.capturePhoto().
     */
    /**
     * @param attachTranscript false for requests the APP composes rather than
     *   the wearer speaking — the brief on triple tap, for instance. The server
     *   now compares `text` against `user_said` and prefers the transcript when
     *   they disagree, which is right for a model-authored request and wrong
     *   for a canned one: it would replace "what should I know right now" with
     *   whatever happened to be left in the speech buffer.
     */
    suspend fun send(
        text: String,
        imageB64: String? = null,
        type: String = "voice",
        battery: Int? = null,
        attachTranscript: Boolean = true,
    ): Reply = withContext(Dispatchers.IO) {
        val sentAt = System.currentTimeMillis()
        val body = JSONObject().apply {
            put("type", type)
            put("text", text)
            put("session_id", sessionId)
            imageB64?.let { put("image_b64", it) }
            confirmToken?.let { put("confirm_token", it) }
            // Raw microphone transcript. The server matches confirmation
            // phrases against THIS, not against `text` — `text` is whatever
            // the model chose to send and it has been caught inventing
            // "ship it" after the wearer merely said "Yes".
            //
            // Voice only. A typed message is already the user's own words, and
            // attaching a stale transcript from a session that happens to be
            // open would mean a typed "ship it" is judged against something
            // said out loud a minute ago — in either direction.
            if (type == "voice" && attachTranscript) {
                UserSpeech.recent().takeIf { it.isNotBlank() }?.let { put("user_said", it) }
            }
            put("device", JSONObject().apply {
                put("name", "rayban-gen1")
                battery?.let { put("battery", it) }
            })
        }

        val req = Request.Builder()
            .url(Secrets.ciraliaEndpoint)
            .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
            .post(body.toString().toRequestBody(JSON))
            .build()

        try {
            http.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (raw.isBlank()) return@withContext fail("Ciralia sent nothing back.")
                val j = JSONObject(raw)

                // Carry the token forward; clear it once nothing is pending so a
                // stale confirmation can never be replayed later.
                confirmToken = j.optString("confirm_token", "").ifBlank { null }

                // Burn the transcript once it has been acted on. Otherwise a
                // "ship it" said thirty seconds ago is still sitting in the
                // buffer, and the *next* change to a live site would confirm
                // itself off the previous one's consent.
                val intent = j.optString("intent", "none")
                // A stage reply keeps the short-word window open (StageWords).
                if (intent in StageWords.STAGE_INTENTS) StageWords.arm()
                if (!j.optBoolean("needs_confirm", false) &&
                    (intent == "deploy" || intent == "rollback")
                ) UserSpeech.clear()

                Reply(
                    ok = j.optBoolean("ok", false),
                    speak = j.optString("speak", "").ifBlank { "No answer." },
                    intent = j.optString("intent", "none"),
                    needsConfirm = j.optBoolean("needs_confirm", false),
                    confirmWith = j.optString("confirm_with", "").ifBlank { null },
                    servedBy = j.optString("served_by", "").ifBlank { null },
                    errorDetail = j.optString("error_detail", "").ifBlank { null },
                    offTopic = j.optBoolean("off_topic", false),
                    grounded = j.optBoolean("grounded", false),
                    groundedSources = j.optJSONArray("grounded_sources")?.let { arr ->
                        buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
                            .filter { s -> s.isNotBlank() }
                    } ?: emptyList(),
                    understood = j.optString("understood", ""),
                ).also {
                    val secs = (System.currentTimeMillis() - sentAt) / 1000.0
                    last = Last(
                        understood = it.understood,
                        trace = listOfNotNull(
                            it.intent.takeIf { i -> i.isNotBlank() && i != "none" }?.replace('_', ' '),
                            it.servedBy?.substringAfter(':'),
                            if (it.grounded) "Google Search" else null,
                            String.format(java.util.Locale.US, "%.1f s", secs),
                        ).joinToString("  ·  "),
                        at = System.currentTimeMillis(),
                    )
                    Log.d(
                        TAG,
                        "intent=${it.intent} servedBy=${it.servedBy} " +
                            "confirm=${it.needsConfirm} offTopic=${it.offTopic} " +
                            "grounded=${it.grounded}" +
                            if (it.groundedSources.isEmpty()) ""
                            else " sources=${it.groundedSources.joinToString(", ")}",
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "send failed", e)
            fail("I could not reach Ciralia.")
        }
    }

    /**
     * A production change takes 60–90 seconds: GitHub Actions has to boot, run
     * the coding agent, push, and wait for the site to rebuild. Nothing to speed up,
     * so poll and speak the outcome rather than making the wearer wonder.
     *
     * @return the completion sentence, or null if it never reported.
     */
    suspend fun awaitDeployResult(
        timeoutMs: Long = 210_000,
        pollMs: Long = 10_000,
    ): String? = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        var seen: String? = latestCiMessage()          // ignore whatever is already there

        while (System.currentTimeMillis() - started < timeoutMs) {
            delay(pollMs)
            val now = latestCiMessage()
            if (now != null && now != seen) return@withContext now
            seen = seen ?: now
        }
        null
    }

    /**
     * The current state of whatever production change is in flight.
     *
     * Reads the same `?deploys=1` endpoint, but the shape that matters here is
     * `live` — the open ledger entry with the stage the GitHub job last
     * reported. Returns null on any transport problem so the caller keeps
     * polling rather than concluding something.
     */
    /**
     * Tell the stage whether this phone's voice session is on, so the Mac overlay only says
     * "Listening" when it is. One request at start, one at stop; failures are ignored (the
     * overlay then shows "Mic off", the safe side).
     */
    suspend fun presence(listening: Boolean) = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${Secrets.ciraliaEndpoint.removeSuffix("/ciralia")}/stage/presence")
                .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
                .post(JSONObject().put("listening", listening).toString().toRequestBody(JSON)).build()
            http.newCall(req).execute().use { Log.d(TAG, "presence listening=$listening -> ${it.code}") }
        }.onFailure { Log.w(TAG, "presence failed: ${it.message}") }
    }

    /**
     * Send something shared from another app to the capture inbox.
     *
     * @return a one-line description of what it turned out to be, or null when
     *   the round trip failed. Null is reported to the wearer as "I could not
     *   read it", never as a success — a share that silently vanished is worse
     *   than one that visibly failed, because nothing prompts you to retry.
     */
    suspend fun capture(text: String, subject: String = ""): String? =
        withContext(Dispatchers.IO) {
            try {
                val body = JSONObject().apply {
                    put("text", text.take(4000))
                    if (subject.isNotBlank()) put("subject", subject.take(300))
                    put("source", "share")
                }.toString().toRequestBody(JSON)

                val req = Request.Builder()
                    .url("${Secrets.ciraliaEndpoint.removeSuffix("/ciralia")}/capture")
                    .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
                    .post(body).build()

                http.newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    if (!res.isSuccessful || raw.isBlank()) {
                        Log.w(TAG, "capture failed: ${res.code}")
                        return@withContext null
                    }
                    val j = JSONObject(raw)
                    j.optString("summary").ifBlank { "Captured." }
                }
            } catch (e: Exception) {
                Log.w(TAG, "capture error: ${e.message}")
                null
            }
        }

    /**
     * Tell the server this surface is alive, and collect anything queued for it.
     *
     * Without this the server's `ciralia_presence` key is never written, so
     * every surface reads "never seen" — which is what the dashboard was
     * correctly reporting. The outbox could route to `app`, but nothing ever
     * claimed to be the app, so `chooseSurface` could only ever fall through
     * to push or to nothing.
     *
     * @param surface "app" while the phone is awake. The glasses report as
     *   "glasses" only while a voice session is actually open — claiming the
     *   glasses are present because the phone is paired would send spoken
     *   messages to a headset sitting on a desk.
     * @return messages the server decided belong on this surface, each with
     *   its id. Delivery is NOT confirmed here; the caller confirms after it
     *   has actually spoken them, so a crash between fetch and speech cannot
     *   silently consume an urgent message.
     */
    data class Queued(val id: String, val text: String)

    suspend fun presence(surface: String = "app"): List<Queued> = withContext(Dispatchers.IO) {
        try {
            val body = JSONObject().apply {
                put("type", "presence")
                put("surface", surface)
            }.toString().toRequestBody(JSON)

            val req = Request.Builder()
                .url(Secrets.ciraliaEndpoint)
                .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
                .post(body).build()

            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    Log.w(TAG, "presence failed: ${res.code}")
                    return@withContext emptyList()
                }
                val arr = JSONObject(res.body?.string().orEmpty()).optJSONArray("messages")
                    ?: return@withContext emptyList()
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optString("id")
                    val text = o.optString("text")
                    // A message with no id cannot be confirmed, so speaking it
                    // would mean repeating it on every heartbeat forever.
                    if (id.isBlank() || text.isBlank()) null else Queued(id, text)
                }
            }
        } catch (e: Exception) {
            // A failed heartbeat is not worth surfacing. It means the phone is
            // offline, which the wearer already knows.
            Log.d(TAG, "presence error: ${e.message}")
            emptyList()
        }
    }

    /**
     * Mark messages as actually heard.
     *
     * Separate from [presence] on purpose. If fetching also consumed, a reply
     * that failed to speak would still count as delivered and the wearer would
     * never hear it — the server would believe it had been said. Confirmation
     * belongs to the surface that produced the sound.
     */
    suspend fun confirmDelivered(ids: List<String>, surface: String = "app") =
        withContext(Dispatchers.IO) {
            if (ids.isEmpty()) return@withContext
            try {
                val body = JSONObject().apply {
                    put("type", "delivered")
                    put("surface", surface)
                    put("ids", org.json.JSONArray(ids))
                }.toString().toRequestBody(JSON)

                val req = Request.Builder()
                    .url(Secrets.ciraliaEndpoint)
                    .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
                    .post(body).build()

                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) Log.w(TAG, "confirm failed: ${res.code}")
                }
            } catch (e: Exception) {
                // Unconfirmed means it gets offered again next heartbeat.
                // Repeating a message is recoverable; losing one is not.
                Log.d(TAG, "confirm error: ${e.message}")
            }
        }

    suspend fun deployProgress(): DeployWatch.Progress? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("${Secrets.ciraliaEndpoint}?deploys=1")
                .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
                .get().build()

            http.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (raw.isBlank()) return@withContext null
                val j = JSONObject(raw)

                j.optJSONObject("live")?.let { live ->
                    return@withContext DeployWatch.Progress(
                        active = true,
                        kind = live.optString("kind", "deploy"),
                        site = live.optString("domain").ifBlank { live.optString("site") },
                        what = live.optString("what"),
                        stage = live.optString("stage"),
                        say = live.optString("say"),
                        next = live.optString("next"),
                        etaSeconds = live.optInt("eta_s"),
                        step = live.optInt("step"),
                        steps = live.optInt("steps"),
                        startedAtMs = System.currentTimeMillis(),
                    )
                }

                // Nothing open: report the most recent verdict instead.
                val last = j.optJSONArray("deploys")?.optJSONObject(0)
                    ?: return@withContext DeployWatch.Progress(active = false)
                DeployWatch.Progress(
                    active = false,
                    kind = last.optString("kind", "deploy"),
                    site = last.optString("domain").ifBlank { last.optString("site") },
                    what = last.optString("instruction"),
                    outcome = last.optString("outcome").ifBlank { null },
                    outcomeText = last.optString("outcome_text").ifBlank { null },
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "deploy poll failed: ${e.message}")
            null
        }
    }

    data class Turn(val ts: Long, val via: String, val user: String, val speak: String, val understood: String = "")

    /** The server-side conversation, oldest first. Null on any failure. */
    suspend fun thread(): List<Turn>? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("${Secrets.ciraliaEndpoint}?thread=1")
                .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
                .get().build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@withContext null
                val arr = JSONObject(res.body?.string().orEmpty())
                    .optJSONArray("turns") ?: return@withContext emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val t = arr.getJSONObject(i)
                        add(Turn(
                            ts = parseTs(t.optString("ts")),
                            via = t.optString("via", "voice"),
                            user = t.optString("user"),
                            speak = t.optString("speak"),
                            understood = t.optString("understood"),
                        ))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "thread fetch failed: ${e.message}")
            null
        }
    }

    /** ISO-8601 from the worker; fall back to now rather than to 1970. */
    private fun parseTs(iso: String): Long = try {
        java.time.Instant.parse(iso).toEpochMilli()
    } catch (e: Exception) {
        System.currentTimeMillis()
    }

    private fun latestCiMessage(): String? = try {
        val req = Request.Builder()
            .url("${Secrets.ciraliaEndpoint}?deploys=1")
            .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
            .get().build()
        http.newCall(req).execute().use { res ->
            JSONObject(res.body?.string().orEmpty())
                .optJSONObject("last_ci_message")?.optString("text")?.ifBlank { null }
        }
    } catch (e: Exception) {
        Log.w(TAG, "poll failed: ${e.message}")
        null
    }

    private fun fail(msg: String) = Reply(
        ok = false, speak = msg, intent = "none",
        needsConfirm = false, confirmWith = null, servedBy = null, errorDetail = msg,
    )
}
