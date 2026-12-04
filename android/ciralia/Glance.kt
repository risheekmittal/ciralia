package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addStream
import com.meta.wearable.dat.camera.removeStream
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.DeviceSelector
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import com.meta.wearable.dat.camera.types.VideoFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One photo, on demand, then everything shuts down again.
 *
 * Continuous streaming is what the glasses cannot afford: it is effectively
 * continuous video recording over Bluetooth Classic and Gen 1 gives about
 * 30-40 minutes of it before the battery is gone and the frames are warm. But
 * a request like "what does this say" or "change the font on this" is
 * meaningless without an image.
 *
 * So the camera runs for roughly the two seconds it takes to open a session,
 * take a frame and close it. The DAT SDK only exposes capturePhoto() on a live
 * StreamSession, hence the open/capture/close dance rather than a one-shot API.
 *
 * Independent of StreamViewModel on purpose: that view model only exists while
 * StreamScreen is composed, and the whole point is that this works with the
 * phone in a pocket and the app never opened past the device list.
 */
object Glance {

    private const val TAG = "Glance"

    /**
     * Long enough for a cold link, short enough to give up on.
     *
     * Measured on Gen 1: a capture from idle walks the glasses up through
     * BLE -> Bluetooth Classic -> Wi-Fi Direct, and the logs show about 5.4
     * seconds from session start to the HIGH link being ready. 15 gives that
     * real headroom without leaving a blocking tool call hanging forever.
     */
    private const val START_TIMEOUT_MS = 15_000L
    private const val CAPTURE_TIMEOUT_MS = 10_000L

    /**
     * How long to wait for a video frame before falling back to capturePhoto.
     *
     * At 2 fps the first frame lands within about half a second of STREAMING.
     * Two seconds is generous; past that something is wrong with the stream and
     * the slow path is worth taking.
     */
    private const val FRAME_WAIT_MS = 2_500L

    /**
     * How long the camera stays open after a capture.
     *
     * A cold capture costs three seconds of link negotiation before a single
     * pixel moves — BLE up to Bluetooth Classic up to Wi-Fi Direct. Follow-up
     * questions are the common case ("what is this" then "change that"), and
     * paying that three seconds again for a question asked ten seconds later is
     * pure waste. Held open, a second glance is effectively instant.
     *
     * Twenty-five seconds is a deliberate compromise: long enough to cover a
     * follow-up, short enough that the camera is not quietly running while the
     * wearer has moved on. It closes itself; nothing depends on being told to.
     */
    private const val KEEP_WARM_MS = 25_000L

    /**
     * How recent a frame has to be to answer for the present moment.
     *
     * Covers two cases at once: a second glance inside one spoken request, and
     * the case where the wearer does have a video stream running — LatestFrame
     * is then milliseconds old and firing the shutter would be pure waste.
     */
    private const val FRESH_MS = 8_000L

    @Volatile private var appContext: Context? = null

    /**
     * The app's live DeviceSelector, not a fresh one.
     *
     * This is why on-demand capture never worked. AutoDeviceSelector only picks
     * a device as a side effect of something collecting its activeDevice flow,
     * and exactly one collector exists — WearablesViewModel.startMonitoring().
     * A newly constructed AutoDeviceSelector, as this used to build, is never
     * collected by anyone, so it never resolves a device, so startStreamSession
     * had nothing to bind to and sat there until the 12-second timeout. The
     * failure looked like a camera problem and was a plumbing problem.
     */
    @Volatile private var selector: DeviceSelector? = null

    private val lock = Mutex()

    /** The session held open between captures, and the job that closes it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /**
     * DAT 0.7 split the old StreamSession in two: a DeviceSession (the link to the glasses) and a
     * Stream added to it (the camera). Kept together so a warm capture reuses both and closing
     * always tears both down, stream first.
     */
    private class CameraLink(val session: DeviceSession, val stream: Stream) {
        fun close() {
            runCatching { session.removeStream() }
            runCatching { session.stop() }
        }
    }

    @Volatile private var warmSession: CameraLink? = null
    @Volatile private var latestStreamFrame: Bitmap? = null
    private var frameJob: Job? = null
    private var closeJob: Job? = null

    fun init(context: Context, deviceSelector: DeviceSelector? = null) {
        appContext = context.applicationContext
        deviceSelector?.let { selector = it }
    }

    /** Called once the wearables view model exists and is monitoring. */
    fun useSelector(deviceSelector: DeviceSelector) {
        selector = deviceSelector
        Log.d(TAG, "device selector attached")
    }

    /** False when a capture would certainly fail, so callers can say why. */
    val isReady: Boolean get() = appContext != null && selector != null

    /**
     * Take one photo through the glasses.
     *
     * Plays the shutter before the camera opens, not after: the sound is there
     * so the wearer (and anyone in front of them) knows a photo is being taken,
     * and a capture can take a couple of seconds. Announcing it afterwards
     * would be a notification, not a shutter.
     *
     * @param reuseRecent if a photo was taken within the last few seconds,
     *   return that instead of opening the camera again — a single spoken
     *   request can reach here twice.
     * @param fullResolution take a real still (1080x1440) rather than accepting
     *   a 504x896 video frame. Costs about six seconds instead of one, so it is
     *   only worth it when the answer depends on reading text.
     * @return the captured frame, or null if there is no device, no session, or
     *   the capture failed. Callers should degrade gracefully; a missing image
     *   is a worse answer, not an error.
     */
    suspend fun capture(
        reuseRecent: Boolean = true,
        fullResolution: Boolean = false,
    ): Bitmap? = lock.withLock {
        val ctx = appContext
        if (ctx == null) {
            Log.w(TAG, "not initialised — no application context")
            return@withLock null
        }
        val sel = selector
        if (sel == null) {
            Log.w(TAG, "no device selector — the app has not started monitoring yet")
            return@withLock null
        }

        // A cached frame is only as good as the frame that was cached. Asked for
        // a still because text needs reading, handing back a recent 504x896
        // video frame defeats the request silently.
        val age = LatestFrame.ageMs()
        if (reuseRecent && !fullResolution && age < FRESH_MS) {
            LatestFrame.peek()?.let {
                Log.d(TAG, "reusing frame from ${age}ms ago")
                return@withLock it
            }
        }

        Shutter.click()

        withContext(Dispatchers.IO) {
            try {
                val session = session(ctx, sel) ?: return@withContext null
                grab(session, fullResolution)
            } catch (e: Throwable) {
                Log.w(TAG, "glance failed: ${e.message}")
                closeNow()
                null
            } finally {
                // Not closed here. The session is held open briefly so a
                // follow-up question does not pay the link negotiation again.
                scheduleClose()
            }
        }
    }

    /**
     * The open session, reused if one is already warm.
     *
     * @return null if the camera never reached STREAMING.
     */
    private suspend fun session(ctx: Context, sel: DeviceSelector): CameraLink? {
        warmSession?.let {
            Log.d(TAG, "reusing warm camera session")
            return it
        }

        val device = Wearables.createSession(sel).getOrNull() ?: run {
            Log.w(TAG, "no device session — is a pair of glasses connected?")
            return null
        }
        device.start()
        val linked = withTimeoutOrNull(START_TIMEOUT_MS) {
            device.state.first { it == DeviceSessionState.STARTED || it == DeviceSessionState.STOPPED }
        }
        if (linked != DeviceSessionState.STARTED) {
            Log.w(TAG, "device session never started (state=$linked)")
            runCatching { device.stop() }
            return null
        }
        // MEDIUM, not LOW. This session lives for seconds, not hours, so the battery argument
        // that governs continuous streaming does not apply — and the frame is now the photo, so
        // its resolution is the whole point. LOW is 360x640, which cannot resolve text on a screen.
        val stream = device.addStream(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, 2)).getOrNull() ?: run {
            Log.w(TAG, "camera stream refused")
            runCatching { device.stop() }
            return null
        }
        stream.start()
        val session = CameraLink(device, stream)
        warmSession = session

        // ── Ignore the STOPPED you get for free ──────────────────────────────
        // session.state is a StateFlow, and its value at the moment
        // startStreamSession returns is still STOPPED — the link has not even
        // begun negotiating. A plain `first { STREAMING || STOPPED }` therefore
        // matched STOPPED instantly and gave up 37ms in, while the glasses were
        // still switching from BLE to Bluetooth Classic to Wi-Fi Direct. That
        // whole handshake takes about three seconds.
        //
        // So STOPPED only counts once the session has actually been somewhere
        // else first. StreamViewModel does the same thing a different way — it
        // requires `currentState != prevState`.
        var seenStarting = false
        val state = withTimeoutOrNull(START_TIMEOUT_MS) {
            session.stream.state.first { s ->
                Log.d(TAG, "camera state -> $s")
                when (s) {
                    StreamState.STREAMING -> true
                    StreamState.STARTING -> { seenStarting = true; false }
                    StreamState.STOPPED -> seenStarting
                    else -> false
                }
            }
        }
        if (state != StreamState.STREAMING) {
            Log.w(TAG, "camera never reached STREAMING (state=$state, seenStarting=$seenStarting)")
            closeNow()
            return null
        }

        // Frames start arriving now; keep the newest so a warm capture is
        // instant rather than waiting for the next one at 2 fps.
        frameJob?.cancel()
        frameJob = scope.launch {
            runCatching {
                session.stream.videoStream.collect { frame ->
                    toBitmap(frame)?.let { latestStreamFrame = it }
                }
            }
        }
        return session
    }

    /**
     * A frame, by whichever route is quicker.
     *
     * capturePhoto() is the obvious call and it is slow: measured at 5.9 seconds
     * from STREAMING to a decoded bitmap, because it takes a full-resolution
     * still, encodes it as HEIC on the glasses, ships it over the link and
     * decodes it here. The video stream is already flowing by then and the first
     * frame lands in well under a second.
     *
     * So the stream wins by default and capturePhoto is the fallback for when no
     * frame arrives. That trades some resolution for roughly two thirds of the
     * total wait.
     *
     * [fullResolution] inverts that. A 504x896 video frame is plenty to tell a
     * laptop from a kettle, and nowhere near enough to read the text on the
     * laptop — which is how "what's on my screen" got answered with a product
     * name inferred from the layout. When the answer depends on reading
     * something, the still is worth the extra seconds, and the stream frame
     * becomes the fallback so a failed capture still returns *something*
     * rather than losing the turn.
     */
    private suspend fun grab(session: CameraLink, fullResolution: Boolean = false): Bitmap? {
        if (fullResolution) {
            capturePhoto(session)?.let {
                Log.d(TAG, "full-resolution still: ${it.width}x${it.height}")
                return it
            }
            Log.w(TAG, "capturePhoto failed — falling back to a stream frame")
            return grabFromStream() ?: run {
                Log.w(TAG, "no stream frame either")
                null
            }
        }
        return grabFromStream() ?: run {
            Log.d(TAG, "no stream frame in ${FRAME_WAIT_MS}ms — falling back to capturePhoto")
            capturePhoto(session)
        }
    }

    private suspend fun grabFromStream(): Bitmap? {
        // Discard whatever the warm session last saw. "Look at this" means now,
        // and a reused session can be holding a frame up to the whole warm
        // window old — the wearer has moved since. At 2 fps the replacement
        // arrives within half a second.
        latestStreamFrame = null

        val fromStream = withTimeoutOrNull(FRAME_WAIT_MS) {
            while (latestStreamFrame == null) delay(100)
            latestStreamFrame
        }
        if (fromStream != null) {
            LatestFrame.set(fromStream)
            Log.d(TAG, "frame from stream: ${fromStream.width}x${fromStream.height}")
            return fromStream
        }
        return null
    }

    /** I420 out of the SDK, Bitmap in. Same conversion StreamViewModel uses. */
    private fun toBitmap(frame: VideoFrame): Bitmap? = try {
        val buffer = frame.buffer
        val bytes = ByteArray(buffer.remaining())
        val pos = buffer.position()
        buffer.get(bytes)
        buffer.position(pos)

        val nv21 = i420ToNv21(bytes, frame.width, frame.height)
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, frame.width, frame.height, null)
            .compressToJpeg(Rect(0, 0, frame.width, frame.height), 90, out)
        BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
    } catch (e: Throwable) {
        Log.w(TAG, "frame conversion failed: ${e.message}")
        null
    }

    private fun i420ToNv21(input: ByteArray, width: Int, height: Int): ByteArray {
        val output = ByteArray(input.size)
        val size = width * height
        val quarter = size / 4
        input.copyInto(output, 0, 0, size)          // Y is unchanged
        for (n in 0 until quarter) {
            output[size + n * 2] = input[size + quarter + n]   // V
            output[size + n * 2 + 1] = input[size + n]         // U
        }
        return output
    }

    /** Close after the warm window, unless another capture resets the clock. */
    private fun scheduleClose() {
        closeJob?.cancel()
        closeJob = scope.launch {
            delay(KEEP_WARM_MS)
            Log.d(TAG, "warm window expired — closing camera")
            closeNow()
        }
    }

    /** Shut the camera down now. Safe to call when nothing is open. */
    fun closeNow() {
        closeJob?.cancel(); closeJob = null
        frameJob?.cancel(); frameJob = null
        latestStreamFrame = null
        warmSession?.runCatching { close() }
        warmSession = null
        Log.d(TAG, "camera closed")
    }

    private suspend fun capturePhoto(session: CameraLink): Bitmap? {
        val result = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { session.stream.capturePhoto() } ?: run {
            Log.w(TAG, "capturePhoto timed out")
            return null
        }
        val bitmap = result.getOrNull()?.let { decode(it) }
        if (bitmap == null) {
            Log.w(TAG, "capturePhoto returned nothing usable")
            return null
        }
        LatestFrame.set(bitmap)
        Log.d(TAG, "captured ${bitmap.width}x${bitmap.height}")
        return bitmap
    }

    private fun decode(photo: PhotoData): Bitmap? = when (photo) {
        is PhotoData.Bitmap -> photo.bitmap
        is PhotoData.HEIC -> {
            val bytes = ByteArray(photo.data.remaining()).also { photo.data.get(it) }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }
}
