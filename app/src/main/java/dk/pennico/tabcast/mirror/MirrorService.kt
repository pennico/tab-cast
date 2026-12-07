// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import dk.pennico.tabcast.AppLog
import dk.pennico.tabcast.R
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.link.Wire
import dk.pennico.tabcast.tvlink.TvLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 0.5.0 "Mirror screen": whatever the tablet shows (and plays) on the TV, through Tab Cast TV.
 *
 * MediaProjection (whole screen) → VirtualDisplay → ImageReader (RGBA, fitted into 960x720: the tablet is 4:3) →
 * C/NEON conversion → VP8 (MirrorEncoder: Exynos hardware, else c2 software) → the link (Wire.VIDEO, newest kept on a
 * slow Wi-Fi) → Tab Cast TV decodes and shows it. Sound: AudioPlaybackCapture of what other apps play (48 kHz stereo
 * PCM, 20 ms per message) → the TV's AudioTrack with Tab Cast TV's own volume. Both carry capture timestamps; the
 * TV holds the picture back by its sound delay.
 *
 * Light on the CPU: the VirtualDisplay only makes a new image when the screen changes, at most 30 a second; a still
 * screen costs nothing. The screen is kept on while mirroring (a 1-pixel overlay with keep-screen-on, which also turns
 * the backlight down to its minimum: capture is unaffected), restored when it stops; without the overlay permission a
 * dim wake lock keeps it on. The power button (screen off) or Stop ends it cleanly. DRM video shows black: Android
 * leaves protected layers out of every capture.
 */
class MirrorService : Service() {
    data class State(val running: Boolean = false, val tv: String? = null, val fps: Double = 0.0, val kbps: Int = 0,
                     val sound: Boolean = false)

    companion object {
        private const val CH = "mirroring"
        private const val ID = 9
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val A_STOP = "dk.pennico.tabcast.MIRROR_STOP"
        /** The picture box: the tablet's 4:3 screen fits 960x720 exactly (probe 1: ImageReader at 39 fps). */
        const val W = 960
        const val H = 720
        const val BITRATE = 3_000_000

        /** 0.5.2: the encoder levels (see [MirrorRecovery]): the video chip first, then software at a lighter size. */
        private class Level(val label: String, val w: Int, val h: Int, val bitrate: Int, val fps: Int, val names: () -> List<String>)
        private val LEVELS = listOf(
            Level("hardware", W, H, BITRATE, 30, { MirrorEncoder.hardware() }),
            Level("software", 640, 480, 1_200_000, 15, { MirrorEncoder.software() }))
        const val BUSY = "The tablet's video chip is busy with another app"
        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state

        fun start(ctx: Context, code: Int, data: Intent) {
            ctx.startForegroundService(Intent(ctx, MirrorService::class.java).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
        }

        fun stop(ctx: Context) {
            if (_state.value.running) ctx.startService(Intent(ctx, MirrorService::class.java).setAction(A_STOP))
        }
    }

    /**
     * The pipeline's thread. 0.5.2: an exception escaping it (0.5.0: the codec's, from the once-a-second tick) used
     * to kill the whole app; now it ends mirroring with a log line instead.
     */
    private val thread = HandlerThread("mirror").apply {
        setUncaughtExceptionHandler { _, ex ->
            AppLog.e("mirror: the pipeline failed", ex)
            Handler(mainLooper).post { finish("an error in the pipeline (${ex.javaClass.simpleName})", tell = MirrorNotice.PIPELINE) }
        }
        start()
    }
    private val h = Handler(thread.looper)
    private var mp: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var enc: MirrorEncoder? = null
    private var audio: Thread? = null
    @Volatile private var stopping = false
    private var overlay: View? = null
    private var wake: PowerManager.WakeLock? = null
    private var startedAt = 0L
    private var lastImageAt = 0L
    /** 0.5.4: the frames to the TV: live, or sent again from the last key frame when the TV asks on a still screen. */
    private val frames = MirrorFrames(TvLink::mirrorVideo, TvLink::mirrorVideoSure, { TvLink.mirrorBacklog }, { TvLink.mirrorWritten })
    /** The mirroring test options (Settings › Advanced), read at the start. */
    private var tier = MirrorEncoder.TIERS[0]
    private var requests = EncoderRequests()
    /** 0.5.4: the newest picture from the screen until the encoder takes it (the last change is never lost). */
    private var pictures = LatestPicture<Picture>(30_000_000L) { it.img.close() }
    private var notTvMirror = 0
    /** The current picture box (the encoder's size) and the screen's place in it. */
    private var boxW = W
    private var boxH = H
    private var fitted = intArrayOf(W, H, 0, 0)
    private var bitrate = BITRATE
    private val recovery = MirrorRecovery(LEVELS.size)
    private var encoderSince = 0L
    private var framesBefore = 0L
    /** The TV's error line that is an old one (a TV may still show one from a page or film). */
    private var tvErrorOld = MirrorNotice.TvErrorBaseline(null)
    /** 0.5.4: where the next encoder's evenly spaced timeline starts, so the TV's timestamps never go back. */
    private var nextPtsUs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // On the pipeline's own thread, so a frame being encoded isn't cut off mid-way.
        if (intent?.action == A_STOP) { h.post { finish("Stop") }; return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Mirroring", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while the tablet's screen is on the TV"; setShowBadge(false)
        })
        val n = notification()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(ID, n)
            val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
            val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data ?: error("no consent"))
                ?: error("no screen capture")
            mp = p
            p.registerCallback(object : MediaProjection.Callback() {
                // The power button can also end the capture (the screen-off receiver may come second): no message then.
                override fun onStop() { h.post {
                    if (getSystemService(PowerManager::class.java).isInteractive) finish("Android ended the screen capture", tell = MirrorNotice.CAPTURE_ENDED)
                    else finish("the screen was turned off (capture ended)")
                } }
            }, h)
            h.post { begin(p) }
        } catch (e: Exception) {
            AppLog.e("mirror: can't start", e)
            // MirrorActivity has already said "open what you want to show" and stepped aside: say it didn't start.
            finish("start failed", tell = MirrorNotice.startFailed(e))
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------------------------------------ the pipeline

    private fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= 30) wm.maximumWindowMetrics.bounds.let { it.width() to it.height() }
            else android.util.DisplayMetrics().also { @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(it) }.let { it.widthPixels to it.heightPixels }
    }

    private fun fit(sw: Int, sh: Int): IntArray = CaptureGeometry.fit(sw, sh, boxW, boxH)

    private var shownSize = 0 to 0

    /**
     * 0.5.1 (probe 2 run 2): the tablet turned. Android 14 allows one VirtualDisplay per projection, so the same one
     * is resized and gets a new ImageReader of the new shape; the old reader closes after the switch.
     */
    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id != android.view.Display.DEFAULT_DISPLAY || stopping) return
            val size = screenSize()
            if (size == shownSize) return
            if (recapture(size)) AppLog.i("mirror: the screen turned: ${size.first}x${size.second} → ${fitted[0]}x${fitted[1]} in ${boxW}x$boxH")
        }
    }

    /**
     * The same VirtualDisplay, resized for [size] in the current box, onto a new ImageReader (Android 14: never a second
     * VD). [askKey]: a key frame for the new shape (not for a new encoder: it starts with one).
     */
    private fun recapture(size: Pair<Int, Int>, askKey: Boolean = true): Boolean {
        val v = vd ?: return false
        return try {
            val f = fit(size.first, size.second)
            val old = reader
            val r = newReader(f)
            try {
                v.resize(f[0], f[1], resources.displayMetrics.densityDpi)
                v.surface = r.surface
            } catch (e: Exception) {
                // The display still draws into the old reader: it stays the current one (else no picture is taken again).
                runCatching { r.close() }
                throw e
            }
            reader = r
            fitted = f
            pictures.clear() // the old reader's pictures go with it
            runCatching { old?.close() }
            shownSize = size
            // A fresh picture after the turn (the stream itself stays decodable: nothing is held back).
            if (askKey) askKeyFrame()
            true
        } catch (e: Exception) { AppLog.e("mirror: resizing the capture", e); false }
    }

    /** A picture from the capture, open until the encoder has taken it, and where it goes in the box. */
    private class Picture(val img: Image, val w: Int, val h: Int, val x: Int, val y: Int)

    /** A reader for the box [f]; the caller makes it [reader] once the display draws into it. */
    private fun newReader(f: IntArray): ImageReader {
        val (aw, ah, x0, y0) = f
        // 4: the capture keeps going while two pictures wait here (the newest not taken yet and the last one taken).
        val r = ImageReader.newInstance(aw, ah, PixelFormat.RGBA_8888, 4)
        r.setOnImageAvailableListener({ rd ->
            if (stopping || reader !== rd) return@setOnImageAvailableListener
            val img = try { rd.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            lastImageAt = SystemClock.elapsedRealtime()
            // At most the encoder's frame rate (the screen may refresh at 60), and only when it has a free input
            // buffer; a picture that can't go now waits for its slot (0.5.4: it may be the last change before a still
            // screen).
            scheduleRetry(pictures.arrived(Picture(img, aw, ah, x0, y0), System.nanoTime(), ::offer))
        }, h)
        return r
    }

    private fun offer(p: Picture): LatestPicture.Offer {
        val e = enc ?: return LatestPicture.Offer.BUSY // a new encoder is being made: it gets the picture
        return try {
            val pl = p.img.planes[0]
            e.offer(pl.buffer, pl.rowStride, p.w, p.h, p.x, p.y, System.nanoTime() / 1000)
        } catch (ex: Exception) { AppLog.e("mirror: frame", ex); LatestPicture.Offer.BAD }
    }

    private val retry = Runnable { if (!stopping) scheduleRetry(pictures.retry(System.nanoTime(), ::offer)) }

    /** [inNs] from [LatestPicture]: > 0 = offer the waiting picture again then; 0 = when the encoder is ready. */
    private fun scheduleRetry(inNs: Long) {
        h.removeCallbacks(retry)
        if (inNs > 0) h.postDelayed(retry, (inNs + 999_999) / 1_000_000)
    }

    /** The encoder freed an input buffer: a waiting picture can go (at its frame slot). */
    private fun inputFree() { if (pictures.waiting) retry.run() }

    /** Test option: on a still screen the last picture goes to the encoder again, [REFEED_MS] apart. */
    private val refeed = object : Runnable {
        override fun run() {
            if (stopping) return
            pictures.refeed(System.nanoTime(), REFEED_MS * 1_000_000, ::offer)
            h.postDelayed(this, REFEED_MS)
        }
    }

    /** An encoder at [level], or null when none can be made there (logged). */
    private fun makeEncoder(level: Int): MirrorEncoder? {
        val l = LEVELS[level]
        val names = runCatching { l.names() }.getOrDefault(emptyList())
        if (names.isEmpty()) { AppLog.i("mirror: no ${l.label} VP8 encoder on this tablet"); return null }
        return try { MirrorEncoder(l.w, l.h, l.bitrate, l.fps, names, h, ::send, ::encoderLost, nextPtsUs, tier, ::inputFree) }
        catch (ex: Exception) { AppLog.i("mirror: no ${l.label} encoder now (${ex.message})"); null }
    }

    /**
     * At the start: the first level this tablet has an encoder for (software only when there is no hardware one). One
     * that exists but can't be made now (another app holds the video chip) is tried again after a pause, a few times,
     * then mirroring stops with [BUSY]. With an encoder, [running] goes on.
     */
    private fun firstEncoder(p: MediaProjection) {
        if (stopping) return
        while (true) {
            val l = LEVELS[recovery.level]
            if (runCatching { l.names() }.getOrDefault(emptyList()).isEmpty()) {
                AppLog.i("mirror: no ${l.label} VP8 encoder on this tablet")
                if (recovery.absent() < 0) { finish("no VP8 encoder", tell = MirrorNotice.NO_ENCODER); return }
                continue
            }
            val e = makeEncoder(recovery.level)
            if (e != null) { recovery.made(); running(p, e); return }
            if (recovery.unavailable() < 0) { AppLog.i("mirror: the ${l.label} encoder can't be had"); finish("no encoder", tell = BUSY); return }
            h.postDelayed({ firstEncoder(p) }, recovery.retryDelayMs())
            return
        }
    }

    /**
     * 0.5.4: after a loss, an encoder at [recovery]'s level, tried again after a pause while none can be made there
     * (another app may hold the video chip for a moment). Gives up only when [MirrorRecovery] says so.
     */
    private fun encoderAgain() {
        if (stopping) return
        val n = makeEncoder(recovery.level)
        if (n == null) {
            if (recovery.unavailable() < 0) { finish("no encoder left after a loss", tell = BUSY); return }
            h.postDelayed(::encoderAgain, recovery.retryDelayMs())
            return
        }
        recovery.made()
        use(n)
        AppLog.i("mirror: encoder back: ${n.name} (${LEVELS[recovery.level].label}, ${n.w}x${n.h} ${n.fps} fps)")
    }

    /**
     * Takes [e] into the pipeline: a new box size goes to the TV and the capture. Its first frame is a key frame (a new
     * encoder always starts with one, so it isn't asked for); a picture that waited for it goes in at once, else the
     * last picture the lost encoder took (it may never have encoded it: the change would not reach the TV).
     */
    private fun use(e: MirrorEncoder) {
        enc = e
        encoderSince = SystemClock.elapsedRealtime()
        pictures.gapNs = 1_000_000_000L / e.fps - 3_000_000L
        bitrate = LEVELS[recovery.level].bitrate
        frames.reset()
        requests.keyFrameSent()
        h.removeCallbacks(tvAskLater)
        h.removeCallbacks(heldReplay)
        if (e.w != boxW || e.h != boxH) {
            boxW = e.w; boxH = e.h
            TvLink.mirrorStart(boxW, boxH, RATE, 2) // the TV starts its picture again at the new size
            recapture(screenSize(), askKey = false)
        }
        pictures.resend()
        h.post(retry)
    }

    /**
     * 0.5.2: the encoder ended under us (Android took it back for another app, or it failed). Mirroring goes
     * on with a new encoder ([MirrorRecovery]: 0.5.4, the same level after a growing pause; a lower level only if it
     * has worked in this session); the projection, the VirtualDisplay and the sound carry on. None left: stop with
     * plain words on the tablet and the TV.
     */
    private fun encoderLost(e: MirrorEncoder, why: String) {
        if (stopping || enc !== e) return
        enc = null
        framesBefore += e.frames
        nextPtsUs = e.nextPtsUs
        val level = recovery.lost(SystemClock.elapsedRealtime(), e.frames)
        AppLog.i("mirror: encoder lost: ${e.name} after ${(SystemClock.elapsedRealtime() - encoderSince) / 1000} s and ${e.frames} frames " +
            "(${(SystemClock.elapsedRealtime() - startedAt) / 1000} s into mirroring, loss ${recovery.lostTotal}): $why")
        if (level < 0) { finish("the encoder kept stopping ($why)", tell = keptStopping(why)); return }
        // A short pause: the app that wanted the chip gets it, and a dying component is gone.
        h.postDelayed(::encoderAgain, recovery.retryDelayMs())
    }

    private fun keptStopping(why: String) =
        if ("reclaimed" in why || "no room" in why) BUSY else "The tablet's video encoder keeps stopping"

    private fun begin(p: MediaProjection) {
        val prefs = TabCastApp.prefs
        tier = prefs.mirrorTier
        requests = EncoderRequests(setParameters = !prefs.mirrorNoSettingChanges)
        pictures = LatestPicture(pictures.gapNs, keepLast = prefs.mirrorRefeed) { it.img.close() }
        if (tier != MirrorEncoder.TIERS[0] || !requests.setParameters || prefs.mirrorRefeed)
            AppLog.i("mirror: test options: settings from \"$tier\", setting changes ${if (requests.setParameters) "on" else "off"}, " +
                "re-feed of a still picture ${if (prefs.mirrorRefeed) "on" else "off"}")
        tvErrorOld = MirrorNotice.TvErrorBaseline(TvLink.state.value.status[Wire.Status.ERROR])
        firstEncoder(p)
    }

    /** The first encoder is there: the capture, the sound and the TV's mirror view start. */
    private fun running(p: MediaProjection, e: MirrorEncoder) {
        val (sw, sh) = screenSize()
        val prefs = TabCastApp.prefs
        boxW = e.w; boxH = e.h
        use(e)
        val f = fit(sw, sh)
        val (aw, ah) = f
        val r = newReader(f)
        reader = r
        fitted = f
        shownSize = sw to sh
        TvLink.onKeyframeWanted = { h.post { keyframeWanted() } }
        TvLink.use("mirror") // the link stays open while mirroring, also without a page session
        TvLink.mirrorStart(boxW, boxH, RATE, 2)
        vd = p.createVirtualDisplay("tabcast-mirror", aw, ah, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h)
        getSystemService(DisplayManager::class.java).registerDisplayListener(displays, h)
        val sound = startAudio(p)
        keepAwake()
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        startedAt = SystemClock.elapsedRealtime()
        encoderSince = startedAt
        _state.value = State(running = true, tv = TvLink.state.value.tvName, sound = sound)
        AppLog.i("mirror: started, screen ${sw}x$sh → ${aw}x$ah in ${boxW}x$boxH, sound ${if (sound) "on" else "off (no permission)"}")
        h.postDelayed(tick, 1000)
        if (prefs.mirrorRefeed) h.postDelayed(refeed, REFEED_MS)
    }

    /** An encoded frame: on to the TV ([MirrorFrames]); after a drop on the Wi-Fi the next ones wait for a key frame. */
    private fun send(data: ByteArray, key: Boolean, ptsUs: Long) {
        val lost = frames.encoded(data, key, ptsUs)
        if (key && !frames.needKey) { requests.keyFrameSent(); h.removeCallbacks(tvAskLater) }
        if (lost) {
            askKeyFrame()
            // The screen may go still now: then no key frame comes, and the held frames (the last change) would stay here.
            h.removeCallbacks(heldReplay); h.postDelayed(heldReplay, STILL_MS)
        }
    }

    /**
     * Frames are held after a drop on the Wi-Fi and the screen has gone still: the encoder makes no key frame without a
     * new picture, and the TV doesn't know it missed anything (it won't ask). The frames since the last key frame go
     * again, the held ones at the end, through the queue that drops nothing. Checked until a key frame ends the wait.
     */
    private val heldReplay = object : Runnable {
        override fun run() {
            if (stopping || enc == null) return
            when (requests.heldFrames(SystemClock.elapsedRealtime(), lastImageAt, frames.needKey, frames.canReplay)) {
                EncoderRequests.Answer.REPLAY -> if (frames.replay()) {
                    AppLog.i("mirror: frames held after a drop on the Wi-Fi, and the screen is still: sending the ${frames.kept} since the last key frame")
                    h.removeCallbacks(tvAskLater) // a TV ask waiting for its turn is answered by this replay too
                    h.removeCallbacks(replayStep); replayStep.run()
                }
                EncoderRequests.Answer.LATER -> h.postDelayed(this, requests.laterMs)
                else -> {}
            }
        }
    }

    /**
     * The encoder is asked for a key frame (at most about once a second, see [EncoderRequests]; one wanted sooner is
     * asked for then). With setting changes off it never is: the encoder's own key-frame interval brings one.
     */
    private fun askKeyFrame() {
        h.removeCallbacks(askKeyLater)
        val inMs = requests.keyFrameIn(SystemClock.elapsedRealtime())
        if (inMs == 0L) enc?.requestKeyFrame() else if (inMs > 0) h.postDelayed(askKeyLater, inMs)
    }

    private val askKeyLater = Runnable { if (!stopping && (frames.needKey || requests.tvWaiting)) askKeyFrame() }

    /** A TV ask that came too soon to answer, answered now (unless a key frame or a replay answered it meanwhile). */
    private val tvAskLater = Runnable { if (!stopping && requests.tvWaiting) keyframeWanted() }

    /**
     * The TV needs a key frame (0.6.1 TVs ask again about once a second while they wait): every ask is answered, at
     * most about once a second. On a still screen the frames since the last key frame go again, through the link's
     * queue that drops nothing ([MirrorFrames.replay]); on a moving screen the encoder makes a key frame.
     */
    private fun keyframeWanted() {
        if (stopping || enc == null) return // a new encoder starts with a key frame anyway
        h.removeCallbacks(tvAskLater)
        when (requests.tvAsks(SystemClock.elapsedRealtime(), lastImageAt, frames.canReplay, frames.replayBusy)) {
            EncoderRequests.Answer.REPLAY -> if (frames.replay()) {
                AppLog.i("mirror: the TV asked for a key frame: sending the ${frames.kept} frames since the last one again")
                h.removeCallbacks(replayStep); replayStep.run()
            }
            EncoderRequests.Answer.KEY_FRAME -> askKeyFrame()
            EncoderRequests.Answer.LATER -> h.postDelayed(tvAskLater, requests.laterMs)
            EncoderRequests.Answer.WAIT -> {}
        }
    }

    /** A replay goes a few frames every [REPLAY_STEP_MS], so the TV's short picture queue keeps up. */
    private val replayStep = object : Runnable {
        override fun run() { if (!stopping && frames.step()) h.postDelayed(this, REPLAY_STEP_MS) }
    }

    private var lastSent = 0L
    private var lastBytes = 0L

    /** Once a second: watch the TV and the link, adapt the bitrate, log. (0.5.2: the encoder delivers by itself.) */
    private val tick = object : Runnable {
        override fun run() {
            if (stopping) return
            try { check() } catch (ex: Exception) { AppLog.e("mirror: tick", ex) }
            if (!stopping) h.postDelayed(this, 1000)
        }

        private fun check() {
            val t = TvLink.state.value
            if (!TvLink.connected) { finish("the TV link dropped", tell = MirrorNotice.LINK_LOST); return }
            tvErrorOld.seen(t.mode, t.status[Wire.Status.ERROR])
            // The TV left the mirror view (Back / Stop on the TV or the web remote).
            notTvMirror = if (SystemClock.elapsedRealtime() - startedAt > 4000 && t.mode != "mirror") notTvMirror + 1 else 0
            // Someone at the TV did it, or the TV stopped it and says why (Tab Cast TV behind another app, its decoder
            // failed): the tablet is told, the TV isn't (it shows what they chose, or its own message).
            if (notTvMirror >= 3) {
                val tell = tvErrorOld.stopText(t.status[Wire.Status.ERROR])
                finish("the TV stopped showing it ($tell)", tell = tell, tellTv = false); return
            }
            val fps = (frames.sent - lastSent).toDouble()
            val kbps = ((frames.sentBytes - lastBytes) * 8 / 1000).toInt()
            lastSent = frames.sent; lastBytes = frames.sentBytes
            _state.value = _state.value.copy(fps = fps, kbps = kbps)
            val secs = (SystemClock.elapsedRealtime() - startedAt) / 1000
            if (secs % 30 == 0L) AppLog.i("mirror: ${secs}s, $fps fps, $kbps kbit/s, ${framesBefore + (enc?.frames ?: 0)} frames" +
                " (${enc?.name ?: "no encoder"}), ${frames.drops} dropped on the Wi-Fi, backlog ${TvLink.mirrorBacklog}")
            // A Wi-Fi that can't keep up: lower the bitrate once.
            val e = enc ?: return
            requests.lowerBitrate(frames.drops, bitrate)?.let { e.setBitrate(it); AppLog.i("mirror: Wi-Fi behind (${frames.drops} frames dropped); bitrate halved") }
        }
    }

    // ------------------------------------------------------------------------------------------------------ sound

    private fun startAudio(p: MediaProjection): Boolean {
        // Capturing what other apps play needs Android 10 (the tablet runs 14).
        if (Build.VERSION.SDK_INT < 29 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val rec = try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p).addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min * 2, CHUNK * 8)).setAudioPlaybackCaptureConfig(cfg).build()
        } catch (e: Exception) { AppLog.e("mirror: no sound capture", e); return false }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return false }
        audio = Thread({
            try {
                rec.startRecording()
                val buf = ByteArray(CHUNK)
                while (!stopping) {
                    var got = 0
                    while (got < CHUNK && !stopping) { val n = rec.read(buf, got, CHUNK - got); if (n < 0) throw IllegalStateException("read $n"); got += n }
                    // pts = when the chunk's first sample was captured.
                    TvLink.mirrorAudio(buf.copyOf(got), System.nanoTime() / 1000 - CHUNK_US)
                }
            } catch (e: Exception) { if (!stopping) AppLog.e("mirror: sound capture", e) }
            finally { runCatching { rec.stop() }; rec.release() }
        }, "mirror-audio").apply { priority = Thread.MAX_PRIORITY; start() }
        return true
    }

    // ------------------------------------------------------------------------------------------- screen on, dim

    /**
     * Keeps the screen on and the backlight at its minimum: a 1-pixel overlay window (keep-screen-on + brightness
     * override), needs "Display over other apps" (Settings, or `adb shell appops set dk.pennico.tabcast
     * SYSTEM_ALERT_WINDOW allow`). Without it, a dim wake lock only keeps the screen on.
     */
    @SuppressLint("WakelockTimeout")
    private fun keepAwake() {
        val dim = getSharedPreferences("tabcast", MODE_PRIVATE).getBoolean("mirrorDim", true)
        if (Settings.canDrawOverlays(this)) {
            val ui = Handler(mainLooper)
            ui.post {
                if (stopping) return@post
                try {
                    val v = View(this)
                    val lp = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON, PixelFormat.TRANSLUCENT).apply {
                        gravity = Gravity.TOP or Gravity.START
                        if (dim) screenBrightness = 0.01f
                    }
                    getSystemService(WindowManager::class.java).addView(v, lp)
                    overlay = v
                    AppLog.i("mirror: screen kept on${if (dim) ", backlight at its minimum" else ""} (overlay)")
                } catch (e: Exception) { AppLog.e("mirror: overlay", e); wakeLock() }
            }
        } else wakeLock()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout")
    private fun wakeLock() {
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "TabCast:mirror").apply { acquire() }
        AppLog.i("mirror: screen kept on by a dim wake lock (no overlay permission: the backlight stays as it is)")
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { h.post { finish("the screen was turned off") } }
    }

    // --------------------------------------------------------------------------------------------------- the end

    /**
     * Ends mirroring. [tell]: plain words for the user, shown on the tablet (toast + notification) and, with [tellTv],
     * the TV. Every stop the user didn't ask for (Stop, the power button) has one (0.5.4: before, a failed start, a
     * dropped link or a pipeline error ended it with only a log line).
     */
    private fun finish(why: String, tell: String? = null, tellTv: Boolean = true) {
        if (stopping) return
        stopping = true
        val secs = if (startedAt == 0L) 0 else (SystemClock.elapsedRealtime() - startedAt) / 1000
        AppLog.i("mirror: stopped ($why) after $secs s, ${framesBefore + (enc?.frames ?: 0)} frames, ${recovery.lostTotal} encoder(s) lost")
        TvLink.onKeyframeWanted = null
        TvLink.mirrorStop(tell?.takeIf { tellTv })
        TvLink.release("mirror")
        runCatching { unregisterReceiver(screenOff) }
        runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displays) }
        h.removeCallbacksAndMessages(null)
        pictures.clear()
        runCatching { vd?.release() }
        runCatching { reader?.close() }
        enc?.release(); enc = null
        audio?.join(500)
        runCatching { mp?.stop() }
        // On the main thread, after keepAwake's own post (which checks [stopping]).
        Handler(mainLooper).post { overlay?.let { v -> runCatching { getSystemService(WindowManager::class.java).removeView(v) } }; overlay = null }
        wake?.takeIf { it.isHeld }?.release()
        _state.value = State()
        stopForeground(STOP_FOREGROUND_REMOVE)
        tell?.let { tellUser(it, started = startedAt != 0L) }
        stopSelf()
    }

    override fun onDestroy() {
        if (!stopping) finish("service ended", tell = MirrorNotice.SERVICE_ENDED)
        thread.quitSafely()
        super.onDestroy()
    }

    /**
     * 0.5.2: why mirroring ended, where the user looks: a toast now and a notification that stays. [started] = false:
     * it never got going (0.5.4), so the words say it couldn't start.
     */
    private fun tellUser(text: String, started: Boolean) {
        Handler(mainLooper).post { runCatching { Toast.makeText(applicationContext, MirrorNotice.toast(text, started), Toast.LENGTH_LONG).show() } }
        runCatching {
            getSystemService(NotificationManager::class.java).notify(ID + 1, NotificationCompat.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_cast)
                .setContentTitle(MirrorNotice.title(started))
                .setContentText("$text.")
                .setStyle(NotificationCompat.BigTextStyle().bigText("$text. " + MirrorNotice.nextStep(text, started)))
                .setAutoCancel(true)
                .build())
        }
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(this, 9, Intent(this, MirrorService::class.java).setAction(A_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("Mirroring to ${TvLink.state.value.tvName ?: "the TV"}")
            .setContentText("The power button or Stop ends it")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(R.drawable.ic_stop, "Stop", stop)
            .build()
    }
}

private const val RATE = 48_000
/** 20 ms of 48 kHz stereo 16-bit sound. */
private const val CHUNK = RATE / 50 * 4
private const val CHUNK_US = 20_000L
/** A replay of the frames since the last key frame: 3 frames this often (~100 a second; the TV queues at most 10). */
private const val REPLAY_STEP_MS = 30L
/** After a drop on the Wi-Fi: the first look whether the screen has gone still with frames held. */
private const val STILL_MS = 300L
/** The re-feed test option: the last picture again after this long without a new one (5 a second). */
private const val REFEED_MS = 200L
