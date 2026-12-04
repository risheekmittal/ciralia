package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.MediaStore
import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.openclaw.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Music, by voice.
 *
 * Two halves, because Android gives you two different things:
 *
 *  - **Starting** something. There is no API to drive the YouTube app, but
 *    YouTube Music honours `INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH`, which starts
 *    playback from a spoken query without anyone touching the screen.
 *  - **Controlling** what is already playing. `MediaSessionManager` exposes the
 *    active session of whatever app is playing — YouTube Music, Spotify, a
 *    podcast — and its transport controls. It needs notification-listener
 *    access, which this app already holds for the notification digest, so it
 *    costs no new permission.
 *
 * ── The part that is not obvious ────────────────────────────────────────────
 *
 * While a voice session is open the glasses are in hands-free mode: the
 * microphone works because the link is HFP/SCO, and SCO is a narrowband
 * bidirectional channel meant for speech. Music played into that sounds like a
 * telephone, and the two uses fight over the same route.
 *
 * So starting music ends the conversation first. That is not a workaround —
 * you cannot listen to an album and talk to an assistant through one mono 8 kHz
 * channel, and pretending otherwise would produce something that technically
 * plays and is unpleasant to hear.
 */
object MusicTool {

    private const val TAG = "MusicTool"

    private const val YT_MUSIC = "com.google.android.apps.youtube.music"
    private const val YT = "com.google.android.youtube"

    /** Binding a cold service is slower than a live session; still under a breath. */
    private const val BROWSER_CONNECT_MS = 5_000L
    private const val CONFIRM_POLLS = 6
    private const val CONFIRM_POLL_MS = 400L

    /** Players known to actually act on a spoken query, best first. */
    private val PREFERRED_PLAYERS = listOf(
        YT_MUSIC,
        "com.spotify.music",
        "com.amazon.mp3",
        "com.apple.android.music",
    )

    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    suspend fun handle(args: Map<String, Any?>): ToolResult {
        if (!::appContext.isInitialized) {
            return ToolResult.Failure("Music control is not initialised on the phone.")
        }
        val action = args["action"]?.toString()?.trim()?.lowercase().orEmpty()
        val query = args["query"]?.toString()?.trim().orEmpty()

        return when (action) {
            "play" -> if (query.isNotEmpty()) playSearch(query) else resume()
            "pause" -> transport("pause")
            "resume" -> resume()
            "next" -> transport("next")
            "previous", "back" -> transport("previous")
            "stop" -> transport("stop")
            else -> ToolResult.Success(
                "I did not understand that music command. Ask me to play something, " +
                    "or to pause, resume, skip or go back.")
        }
    }

    // ── starting something ──────────────────────────────────────────────────

    /**
     * Play something, in order of how little it disturbs the wearer.
     *
     * Three routes, tried in this order, because they are not equivalent —
     * they differ in whether a screen lights up and an app takes the
     * foreground, which is the whole difference between an assistant and a
     * remote control:
     *
     *  1. **The live session.** If a player already holds a media session —
     *     which it does for a long while after you pause, not merely while
     *     playing — it can be told to play a query directly. Nothing opens,
     *     the screen stays dark, and it is instant. `dumpsys media_session`
     *     confirmed YouTube Music advertises `PLAY_FROM_SEARCH` (bit 11 of
     *     `actions=2600887`) on a session that was merely PAUSED.
     *  2. **The browse service.** No session means the app is not running.
     *     `MediaBrowser` binds its `MediaBrowserService` — a *service*, so
     *     still no Activity and still no screen — and the session token that
     *     comes back takes the same `playFromSearch`. The app may refuse the
     *     connection in `onGetRoot`; that is why this returns null rather
     *     than throwing, and why route 3 exists.
     *  3. **The intent.** Opens the app. Last resort, and honest about it.
     *
     * Route 1 is synchronous. Routes 2 and 3 are not, hence `suspend` — which
     * the earlier version could not afford, because it called `closeSession()`
     * FIRST, which runs `stopSession()`, which calls `toolCallRouter
     * .cancelAll()` and so cancelled the very coroutine running this function.
     * Suspending is safe now only because the teardown happens at the end, on
     * the trigger service's scope, where nothing here can be caught by it.
     */
    private suspend fun playSearch(query: String): ToolResult {
        // Release SCO first so the music does not arrive on the narrowband
        // voice link.
        AudioRoute.restore()

        playOnLiveSession(query)?.let { return it }

        withTimeoutOrNull(BROWSER_CONNECT_MS) { playViaBrowser(query) }?.let { return it }

        return playViaIntent(query)
    }

    // ── route 1: a session that already exists ──────────────────────────────

    private suspend fun playOnLiveSession(query: String): ToolResult? {
        val c = controller() ?: return null
        if (!acceptsSearch(c.playbackState?.actions)) {
            Log.d(TAG, "live session ${c.packageName} does not advertise PLAY_FROM_SEARCH")
            return null
        }
        return runCatching {
            c.transportControls.playFromSearch(query, null)
            Log.d(TAG, "playFromSearch \"$query\" on live session ${c.packageName}")
            handOffAudio()
            confirmStarted(query, c.packageName)
        }.getOrElse {
            Log.w(TAG, "live-session playFromSearch failed: ${it.message}")
            null
        }
    }

    /**
     * Does this session take a spoken query? Asked of the session itself
     * rather than assumed from the package name — the same mistake that put
     * "play love story" into an app that ignores it.
     */
    private fun acceptsSearch(actions: Long?): Boolean =
        actions != null && (actions and PlaybackState.ACTION_PLAY_FROM_SEARCH) != 0L

    // ── route 2: wake the service, not the app ──────────────────────────────

    private suspend fun playViaBrowser(query: String): ToolResult? {
        val component = PREFERRED_PLAYERS.firstNotNullOfOrNull { browseService(it) }
            ?: run { Log.d(TAG, "no browsable media service among preferred players"); return null }

        // MediaBrowser must be created and connected on the main looper.
        val token = withContext(Dispatchers.Main) { connect(component) } ?: return null

        val c = MediaController(appContext, token)
        if (!acceptsSearch(c.playbackState?.actions)) {
            // A cold session often reports no actions until it has something
            // to play, so absence here is not a refusal — try anyway and let
            // confirmStarted be the judge.
            Log.d(TAG, "cold session ${component.packageName} advertises no actions yet — trying")
        }
        return runCatching {
            c.transportControls.playFromSearch(query, null)
            Log.d(TAG, "playFromSearch \"$query\" via browse service ${component.packageName}")
            handOffAudio()
            confirmStarted(query, component.packageName)
        }.getOrElse {
            Log.w(TAG, "browse playFromSearch failed: ${it.message}")
            null
        }
    }

    private suspend fun connect(component: ComponentName): MediaSession.Token? =
        suspendCancellableCoroutine { cont ->
            var browser: MediaBrowser? = null
            val callback = object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    if (cont.isActive) cont.resume(runCatching { browser?.sessionToken }.getOrNull())
                }
                // The documented refusal path: onGetRoot returned null for us.
                override fun onConnectionFailed() {
                    Log.d(TAG, "${component.packageName} refused the browse connection")
                    if (cont.isActive) cont.resume(null)
                }
                override fun onConnectionSuspended() {
                    if (cont.isActive) cont.resume(null)
                }
            }
            // Held in a val for the calls: `browser` is a captured local var,
            // so it cannot smart-cast to non-null inside these lambdas.
            val b = MediaBrowser(appContext, component, callback, null)
            browser = b
            cont.invokeOnCancellation { runCatching { b.disconnect() } }
            runCatching { b.connect() }
                .onFailure { if (cont.isActive) cont.resume(null) }
        }

    /** The browse service each preferred player exposes, if any. */
    private fun browseService(pkg: String): ComponentName? {
        val pm = appContext.packageManager
        val intent = Intent("android.media.browse.MediaBrowserService").setPackage(pkg)
        return runCatching { pm.queryIntentServices(intent, 0) }
            .getOrDefault(emptyList())
            .firstOrNull()
            ?.serviceInfo
            ?.let { ComponentName(it.packageName, it.name) }
    }

    // ── route 3: open the app, and say so ───────────────────────────────────

    private fun playViaIntent(query: String): ToolResult {
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(android.app.SearchManager.QUERY, query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val target = resolvePlayer(intent)

        // The plain YouTube app is the trap. It registers a handler for
        // play-from-search and then ignores the query — which is how "play
        // love story" opened YouTube playing nothing of the sort, and then
        // said "Playing love story."
        if (target == null || target == YT) {
            return openYoutubeSearch(query, becauseNoRealPlayer = target == null)
        }

        return try {
            intent.setPackage(target)
            appContext.startActivity(intent)
            Log.d(TAG, "play-from-search intent \"$query\" -> $target (app will open)")
            handOffAudio()
            ToolResult.Success("Playing $query.")
        } catch (e: Throwable) {
            // Never claim it is playing. A silent failure here means the wearer
            // stands there waiting for music that was never started.
            Log.w(TAG, "play-from-search failed: ${e.message}")
            ToolResult.Failure(
                "I could not start playback — no installed app accepted it. Say that " +
                    "plainly and do not claim the music is playing.")
        }
    }

    // ── shared tail ─────────────────────────────────────────────────────────

    /**
     * Give the audio link to the music and take the buttons back.
     *
     * Without the reclaim the next double tap skips the track that just
     * started instead of opening a session. Both run on the trigger service's
     * scope, after this tool result is delivered, so neither can be cancelled
     * by the teardown it triggers.
     */
    private fun handOffAudio() {
        // Gate the microphone for the few seconds before the session actually
        // closes, so the opening bars are not transcribed as a fresh request.
        MediaGate.ciraliaStartedPlayback()
        CiraliaTriggerService.reclaimMediaButtons()
        CiraliaTriggerService.endSessionForMusic()
    }

    /**
     * Did it actually start?
     *
     * Asking rather than assuming, because a command accepted is not a song
     * playing — the last version reported success on the strength of
     * `startActivity` not throwing, and cheerfully announced music that was
     * never audible. A player needs a moment to resolve a query and buffer,
     * so this waits, briefly, and then says what is true either way.
     */
    private suspend fun confirmStarted(query: String, pkg: String?): ToolResult {
        val label = pkg?.substringAfterLast('.') ?: "the player"
        repeat(CONFIRM_POLLS) {
            delay(CONFIRM_POLL_MS)
            val state = controller()?.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                return ToolResult.Success("Playing $query.")
            }
        }
        Log.d(TAG, "no playback within ${CONFIRM_POLLS * CONFIRM_POLL_MS}ms of asking $label for \"$query\"")
        return ToolResult.Success(
            "I asked $label to play $query but it has not started yet. Say exactly " +
                "that — do not claim it is playing.")
    }

    /**
     * Which installed app will actually act on a play-from-search intent.
     *
     * Asked rather than assumed. The old code hardcoded two package names and
     * took the first one installed, which silently produced the wrong answer
     * the moment the good one was missing. The system already knows who
     * handles this intent; the list also lands in the log, so "why did it pick
     * that" is answerable without a rebuild.
     */
    private fun resolvePlayer(intent: Intent): String? {
        val pm = appContext.packageManager
        val handlers = runCatching { pm.queryIntentActivities(intent, 0) }
            .getOrDefault(emptyList())
            .mapNotNull { it.activityInfo?.packageName }
            .distinct()

        Log.d(TAG, "play-from-search handlers: ${handlers.joinToString().ifEmpty { "none" }}")

        // Preferred first, then anything that is not the app known to swallow
        // the query. An unknown player that honours the intent beats a known
        // one that does not.
        return PREFERRED_PLAYERS.firstOrNull { it in handlers }
            ?: handlers.firstOrNull { it != YT }
            ?: handlers.firstOrNull()
    }

    /** Last resort: the right search results, described honestly. */
    private fun openYoutubeSearch(query: String, becauseNoRealPlayer: Boolean): ToolResult {
        val url = "https://www.youtube.com/results?search_query=" + Uri.encode(query)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            appContext.startActivity(intent)
            Log.d(TAG, "no player honours play-from-search; opened YouTube search for \"$query\"")
            CiraliaTriggerService.reclaimMediaButtons()
            CiraliaTriggerService.endSessionForMusic()
            ToolResult.Success(
                "I could not start playback directly — nothing installed plays a " +
                    "spoken request. I have opened the YouTube search for $query on the " +
                    "phone; tap the first result. Say exactly this. Do NOT say it is " +
                    "playing, because it is not." +
                    if (becauseNoRealPlayer) "" else
                        " Installing YouTube Music would let this work by voice alone.")
        } catch (e: Throwable) {
            Log.w(TAG, "could not open YouTube search: ${e.message}")
            ToolResult.Failure(
                "I could not start playback or open a search. Say that plainly.")
        }
    }

    // ── controlling what is already playing ─────────────────────────────────

    /**
     * The active media session belonging to some OTHER app.
     *
     * Ciralia holds a silent media session of its own so the touchpad gestures
     * route here; without this filter every "pause" would find that session
     * first and pause silence, reporting success while the music kept playing.
     */
    private fun controller() = runCatching {
        val msm = appContext.getSystemService(MediaSessionManager::class.java)
        val listener = ComponentName(appContext, NotificationRelay::class.java)
        msm.getActiveSessions(listener)
            .firstOrNull { it.packageName != appContext.packageName }
    }.onFailure {
        // getActiveSessions throws SecurityException without notification access.
        Log.w(TAG, "no media session access: ${it.message}")
    }.getOrNull()

    // ── giving way to a conversation ────────────────────────────────────────

    /** Package we paused to make room for a voice session, and when. */
    @Volatile private var pausedFor: String? = null
    @Volatile private var pausedAt = 0L

    /** Only offer to resume something we ourselves paused, and recently. */
    private const val RESUME_WINDOW_MS = 15 * 60 * 1000L

    fun isExternalPlaying(): Boolean =
        controller()?.playbackState?.state == PlaybackState.STATE_PLAYING

    /**
     * Pause whatever is playing so the wearer can talk.
     *
     * @return the app that was paused, or null if nothing was.
     */
    fun pauseForVoice(): String? {
        val c = controller() ?: return null
        if (c.playbackState?.state != PlaybackState.STATE_PLAYING) return null
        return runCatching {
            c.transportControls.pause()
            pausedFor = c.packageName
            pausedAt = System.currentTimeMillis()
            Log.d(TAG, "paused ${c.packageName} for a voice session")
            c.packageName
        }.getOrNull()
    }

    /**
     * Put the music back after the conversation, if we were the one who
     * stopped it. Deliberately narrow: resuming something the wearer paused
     * themselves, or paused an hour ago, is the assistant deciding what they
     * wanted.
     */
    fun resumeAfterVoice() {
        val pkg = pausedFor ?: return
        pausedFor = null
        if (System.currentTimeMillis() - pausedAt > RESUME_WINDOW_MS) return

        val c = controller()
        if (c == null || c.packageName != pkg) return
        if (c.playbackState?.state == PlaybackState.STATE_PLAYING) return
        runCatching {
            c.transportControls.play()
            Log.d(TAG, "resumed $pkg after the voice session")
        }
    }

    private fun transport(what: String): ToolResult {
        val c = controller()
            ?: return ToolResult.Success(
                "Nothing is playing that I can control, or notification access is off " +
                    "for this app. Do not pretend the command worked.")

        val label = c.packageName?.substringAfterLast('.') ?: "the player"
        return runCatching {
            when (what) {
                "pause" -> c.transportControls.pause()
                "next" -> c.transportControls.skipToNext()
                "previous" -> c.transportControls.skipToPrevious()
                "stop" -> c.transportControls.stop()
                else -> c.transportControls.play()
            }
            ToolResult.Success("Done — $what on $label.")
        }.getOrElse {
            ToolResult.Failure("The player refused that. Say so rather than assuming it worked.")
        }
    }

    private fun resume(): ToolResult {
        val c = controller() ?: return ToolResult.Success(
            "Nothing is paused that I can resume. Ask me to play something by name.")
        val playing = c.playbackState?.state == PlaybackState.STATE_PLAYING
        if (playing) return ToolResult.Success("It is already playing.")
        return transport("resume")
    }

}
