package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.Secrets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Vertex AI Live, as an alternative to the Gemini Developer API.
 *
 * They are separate products with separate billing. The Developer API bills a
 * prepay balance bought in AI Studio; Vertex bills the GCP project. Credits on
 * one do nothing for the other, and no amount of IAM makes a service account
 * spend GCP credit on the Developer API — hence this.
 *
 * Differences from the Developer API endpoint:
 *   - regional host, not generativelanguage.googleapis.com
 *   - OAuth bearer token in a header, not ?key= in the URL
 *   - model is a full resource path, not "models/x"
 *
 * The token is minted by the Ciralia worker, which already signs service
 * account JWTs. The private key never reaches the phone; this only ever holds
 * an access token that expires within the hour.
 */
object VertexLive {

    private const val TAG = "VertexLive"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    data class Session(
        val token: String,
        val project: String,
        val location: String,
        /** Candidates, tried in order — see [modelPath] and [nextModel]. */
        val models: List<String>,
        val modelIndex: Int = 0,
        val fetchedAt: Long = System.currentTimeMillis(),
        /**
         * Seconds of life the token had left when the worker handed it over.
         *
         * Not the same thing as an hour. The worker caches tokens, so a token
         * arriving here can already be most of the way through its lifetime.
         * Assuming a fresh hour meant holding an expired credential and
         * failing every session with a 1008 close — an absent fact reported
         * as a known one, again.
         */
        val expiresInSeconds: Long = 3600,
    ) {
        val model: String get() = models.getOrElse(modelIndex) { models.first() }

        /** Next candidate, or null when they are exhausted. */
        fun nextModel(): Session? =
            if (modelIndex + 1 < models.size) copy(modelIndex = modelIndex + 1) else null

        /**
         * Refresh with two minutes of the token's own life to spare.
         *
         * Derived from what the worker reported, not from a constant, so a
         * token that arrives with ten minutes left is treated as having ten
         * minutes left.
         */
        val isStale: Boolean
            get() {
                val ageMs = System.currentTimeMillis() - fetchedAt
                val usableMs = (expiresInSeconds - 120).coerceAtLeast(0) * 1000L
                return ageMs >= usableMs
            }

        val websocketUrl: String
            get() = "wss://$location-aiplatform.googleapis.com/ws/" +
                    "google.cloud.aiplatform.v1.LlmBidiService/BidiGenerateContent"

        /** Vertex wants the full resource path, not a bare model id. */
        val modelPath: String
            get() = "projects/$project/locations/$location/publishers/google/models/$model"
    }

    @Volatile private var cached: Session? = null

    /** True when Secrets points at a Ciralia endpoint that can mint tokens. */
    val isConfigured: Boolean
        get() = Secrets.ciraliaToken.isNotBlank() &&
                Secrets.ciraliaEndpoint.startsWith("http")

    suspend fun session(force: Boolean = false): Session? = withContext(Dispatchers.IO) {
        cached?.let { if (!force && !it.isStale) return@withContext it }

        try {
            val req = Request.Builder()
                .url("${Secrets.ciraliaEndpoint}?vertex_token=1")
                .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
                .get().build()

            http.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    Log.e(TAG, "token fetch ${res.code}: ${body.take(200)}")
                    return@withContext null
                }
                val j = JSONObject(body)
                val token = j.optString("token")
                if (token.isBlank()) {
                    Log.e(TAG, "no token in response: ${body.take(200)}")
                    return@withContext null
                }
                val arr = j.optJSONArray("models")
                val models = buildList {
                    if (arr != null) for (i in 0 until arr.length()) add(arr.getString(i))
                    if (isEmpty()) add(j.optString("model", "gemini-live-2.5-flash-native-audio"))
                }
                val expiresIn = j.optLong("expires_in", 0L).takeIf { it > 0 } ?: 3600L
                Session(
                    token = token,
                    project = j.optString("project"),
                    location = j.optString("location", "us-central1"),
                    models = models,
                    expiresInSeconds = expiresIn,
                ).also {
                    cached = it
                    Log.d(
                        TAG,
                        "session for ${it.project}/${it.location} " +
                            "models=${it.models} expires_in=${expiresIn}s",
                    )
                    // A short-lived token is not an error, but it is the shape
                    // of the bug that made every tap fail, so say so.
                    if (expiresIn < 300) {
                        Log.w(TAG, "token arrived with only ${expiresIn}s left")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "token fetch failed", e)
            null
        }
    }

    fun invalidate() { cached = null }

    /**
     * Fetch the token before anyone needs it.
     *
     * Session start was 4-5 seconds and this was most of it: a round trip to
     * the worker, which itself signs a JWT and exchanges it with Google, all
     * happening after the wearer had already been told "Listening". None of it
     * depends on the wearer, so none of it belongs in that window.
     *
     * Called when the trigger service starts and refreshed on a timer, so a
     * tap usually finds a valid token already in memory.
     */
    fun prewarm(scope: CoroutineScope) {
        scope.launch {
            while (isActive) {
                var next = 20 * 60 * 1000L
                if (isConfigured) {
                    val s = session()
                    Log.d(TAG, if (s != null) "token warm (${s.project})" else "prewarm failed")
                    // Wake up inside the token's own life rather than on a fixed
                    // cadence. The worker caches, so the token handed over may
                    // have far less than an hour left and a 20-minute timer can
                    // sleep straight through its expiry.
                    if (s != null) {
                        val halfLifeMs = (s.expiresInSeconds / 2).coerceAtLeast(60) * 1000L
                        next = minOf(next, halfLifeMs)
                    } else {
                        next = 60 * 1000L
                    }
                }
                delay(next)
            }
        }
    }
}
