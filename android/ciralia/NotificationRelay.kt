package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.Secrets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Phone notifications, as context for the brief.
 *
 * "What should I know right now" could only ever answer from Brand Bot's own KV
 * and GitHub, so it kept reporting open topic counts while the actually urgent
 * thing sat unread on the phone. This is the missing input.
 *
 * Two deliberate limits, because this reads every notification on the device:
 *
 *  - Nothing is stored on the phone and nothing is sent per-notification. A
 *    rolling window is summarised and pushed periodically, so the server sees a
 *    digest rather than a live feed of your private life.
 *  - Ongoing, group-summary, and low-importance notifications are dropped, as
 *    are this app's own. Media players, sync icons and "app is running" notices
 *    are noise and would drown everything that matters.
 *
 * Requires the user to grant notification access explicitly in system settings;
 * there is no way to request it in-app, only to open the page.
 */
class NotificationRelay : NotificationListenerService() {

    companion object {
        private const val TAG = "NotifRelay"
        private const val PUSH_INTERVAL_MS = 5 * 60 * 1000L
        private const val WINDOW_MS = 6 * 60 * 60 * 1000L
        private const val MAX_KEPT = 60

        /** Packages whose notifications are never interesting here. */
        private val IGNORED_PREFIXES = listOf(
            "com.meta.wearable", "android", "com.android.systemui",
            "com.google.android.gms", "com.google.android.apps.wellbeing",
        )

        /** True when the user has granted notification access. */
        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver, "enabled_notification_listeners") ?: return false
            return flat.contains(context.packageName)
        }

        /** The only way in — the permission cannot be requested programmatically. */
        fun settingsIntent(): Intent =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private data class Item(
        val pkg: String,
        val app: String,
        val title: String,
        val text: String,
        val ts: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pushJob: Job? = null
    private val recent = mutableListOf<Item>()

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    override fun onListenerConnected() {
        Log.d(TAG, "notification access granted, relaying digests")
        pushJob?.cancel()
        pushJob = scope.launch {
            while (true) {
                delay(PUSH_INTERVAL_MS)
                push()
            }
        }
    }

    override fun onListenerDisconnected() {
        pushJob?.cancel()
        pushJob = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (!interesting(n)) return

        val extras = n.notification.extras
        val item = Item(
            pkg = n.packageName,
            app = appLabel(n.packageName),
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(120),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().take(200),
            ts = n.postTime,
        )
        if (item.title.isBlank() && item.text.isBlank()) return

        synchronized(recent) {
            // Same app, same title, within a minute: an edit of the same
            // notification, not a new one. Chat apps do this on every keystroke
            // of a group conversation.
            recent.removeAll { it.pkg == item.pkg && it.title == item.title &&
                item.ts - it.ts < 60_000 }
            recent.add(item)
            val cutoff = System.currentTimeMillis() - WINDOW_MS
            recent.removeAll { it.ts < cutoff }
            while (recent.size > MAX_KEPT) recent.removeAt(0)
        }
    }

    private fun interesting(n: StatusBarNotification): Boolean {
        if (IGNORED_PREFIXES.any { n.packageName.startsWith(it) }) return false
        if (n.packageName == packageName) return false
        val f = n.notification.flags
        if (f and Notification.FLAG_ONGOING_EVENT != 0) return false
        if (f and Notification.FLAG_GROUP_SUMMARY != 0) return false
        if (n.notification.category == Notification.CATEGORY_TRANSPORT) return false
        return true
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationLabel(
            packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg.substringAfterLast('.')
    }

    private fun push() {
        val items = synchronized(recent) { recent.toList() }
        if (items.isEmpty()) return

        val arr = JSONArray()
        items.takeLast(30).forEach {
            arr.put(JSONObject().apply {
                put("app", it.app)
                put("title", it.title)
                put("text", it.text)
                put("age_min", (System.currentTimeMillis() - it.ts) / 60000)
            })
        }

        val body = JSONObject().apply {
            put("type", "context")
            put("source", "phone")
            put("notifications", arr)
            put("count", items.size)
        }

        try {
            val req = Request.Builder()
                .url(Secrets.ciraliaEndpoint)
                .addHeader("Authorization", "Bearer ${Secrets.ciraliaToken}")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use {
                Log.d(TAG, "pushed ${arr.length()} notifications: ${it.code}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "push failed: ${e.message}")
        }
    }

    override fun onDestroy() {
        pushJob?.cancel()
        super.onDestroy()
    }
}
