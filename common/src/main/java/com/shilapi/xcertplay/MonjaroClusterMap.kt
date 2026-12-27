package com.shilapi.xcertplay

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.CarPlayClusterDisplay
import com.shilapi.xcertplay.glance.CarPlayGlance
import com.shilapi.xcertplay.hud.BydNavigationOutputs
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import com.shilapi.xcertplay.network.MonjaroHeadUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * CarPlay's dashboard/HUD map (stream 111) as a `TYPE_APPLICATION_OVERLAY` window on display 2
 * for the Geely Monjaro KX11 (ECARX, Android 9).
 *
 * Behaviour matches G3.2's `CpMap`:
 * - Active only when [MonjaroHeadUnit.detected] is true, display 2 exists, and no display name
 *   contains `fission_bg`.
 * - Receives `hud.AAMAP_SHOW` / `hud.AAMAP_HIDE` from MConfig+ (exported, unprivileged) and
 *   replies with `hud.AAMAP_SHOWN` / `hud.AAMAP_END` on the driver screen or
 *   `hud.AAMAP_HUD_SHOWN` / `hud.AAMAP_HUD_END` on the HUD.
 * - Registers `cp.siri` while a session runs to trigger Siri via [CarPlayMediaKeys].
 * - Unregisters all receivers and releases the overlay window, surface, mask bitmap, and worker
 *   thread when the session ends or [release] is called.
 *
 * Lifecycle wiring and mirror-listener handling adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 */
internal object MonjaroClusterMap {
    private const val TAG = "DiPlay-MonjaroClusterMap"

    const val ACTION_SHOW = "hud.AAMAP_SHOW"
    const val ACTION_HIDE = "hud.AAMAP_HIDE"
    const val ACTION_SHOWN = "hud.AAMAP_SHOWN"
    const val ACTION_END = "hud.AAMAP_END"
    const val ACTION_HUD_SHOWN = "hud.AAMAP_HUD_SHOWN"
    const val ACTION_HUD_END = "hud.AAMAP_HUD_END"
    const val ACTION_SIRI = "cp.siri"

    const val DISPLAY_ID = 2
    const val PANEL_WIDTH = 1920
    const val PANEL_HEIGHT = 720
    const val HUD_STRIP_Y = 720
    const val HUD_STRIP_WIDTH = 728
    const val HUD_STRIP_HEIGHT = 190
    private const val STREAM_ASPECT = PANEL_WIDTH.toFloat() / PANEL_HEIGHT.toFloat()

    private const val FISSION_BG = "fission_bg"
    private const val MIRROR_KEY = "mplus"
    private const val SURFACE_RELEASE_DELAY_MS = 1_000L
    private const val EXIT_END_TIMEOUT_MILLIS = 1_000L

    private const val FLAGS_VISIBLE =
        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    private const val FLAGS_HIDDEN = FLAGS_VISIBLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

    internal data class DisplayInfo(val displayId: Int, val name: String?)

    internal data class Geometry(val x: Int, val y: Int, val width: Int, val height: Int)

    internal data class HudCrop(
        val scaleX: Float,
        val scaleY: Float,
        val translateX: Float,
        val translateY: Float,
    )

    private val main = Handler(Looper.getMainLooper())
    private val workerLock = Any()
    private val displayListenerLock = Any()
    private var workerThread: HandlerThread? = null
    private var worker: Handler? = null
    private var displayListenerManager: DisplayManager? = null

    @Volatile private var app: Context? = null
    @Volatile private var ecarx: Boolean? = null
    @Volatile private var attached = false
    @Volatile private var wanted = false
    @Volatile private var hud = false
    @Volatile private var builtHud = false

    private var sessionConnected = false
    /** This connection already put the map on the driver screen, so a driver who hides it is not overruled. */
    private var autoShown = false
    private var connected = false
    private var wm: WindowManager? = null
    private var root: SoftEdgeFrame? = null
    private var params: WindowManager.LayoutParams? = null
    private var textureView: TextureView? = null
    private var turnCard: ClusterTurnCardView? = null
    private var mapReceiver: BroadcastReceiver? = null
    private var commandReceiver: BroadcastReceiver? = null

    private var cardGuidance: ClusterTurnGuidance? = null
    private var cardX = 76
    private var cardY = 30
    private var cardSize = 55
    private var cardOpacity = 85
    private var cardNight = false

    private val connectionListener: (Boolean) -> Unit = { on -> onConnected(on) }
    private val streamListener: (Boolean) -> Unit = { active -> onStreamActive(active) }
    private val uiFilter: (Boolean) -> Boolean = { requested -> clusterUi(requested) }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            if (displayId != DISPLAY_ID) return
            val ctx = app ?: return
            // Re-probe displays now that display 2 appeared (it can come up after boot).
            synchronized(this@MonjaroClusterMap) { ecarx = null }
            if (shouldSetupOnDisplayAdded(
                    displayId = displayId,
                    attached = attached,
                    sessionConnected = sessionConnected,
                    mapEnabled = AirPlayPersistence.loadClusterMapEnabled(ctx),
                    active = active(ctx),
                    hasWindow = root != null,
                )
            ) {
                setupConnectedSession(ctx)
            }
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId != DISPLAY_ID) return
            synchronized(this@MonjaroClusterMap) { ecarx = null }
            if (shouldCloseWindowOnDisplayRemoved(displayId = displayId, hasWindow = root != null)) {
                closeWindow()
            }
        }

        override fun onDisplayChanged(displayId: Int) = Unit
    }

    /** Pure check: display 2 exists and no display name contains `fission_bg`. */
    internal fun hasClusterDisplay(displays: List<DisplayInfo>): Boolean =
        displays.none { it.name?.contains(FISSION_BG) == true } &&
            displays.any { it.displayId == DISPLAY_ID }

    /** Pure decision: whether a newly-added display should run the connected cluster map setup. */
    internal fun shouldSetupOnDisplayAdded(
        displayId: Int,
        attached: Boolean,
        sessionConnected: Boolean,
        mapEnabled: Boolean,
        active: Boolean,
        hasWindow: Boolean,
    ): Boolean =
        displayId == DISPLAY_ID && attached && sessionConnected && mapEnabled && active && !hasWindow

    /** Pure decision: whether a removed display should close the overlay window so it can be recreated later. */
    internal fun shouldCloseWindowOnDisplayRemoved(displayId: Int, hasWindow: Boolean): Boolean =
        displayId == DISPLAY_ID && hasWindow

    /** Clamps a HUD map rectangle inside display 2's 728x190 strip at y=720. */
    internal fun clampHudGeometry(x: Int, y: Int, width: Int, height: Int): Geometry {
        val w = width.coerceIn(1, HUD_STRIP_WIDTH)
        val h = height.coerceIn(1, HUD_STRIP_HEIGHT)
        val clampedX = x.coerceIn(0, HUD_STRIP_WIDTH - w)
        val clampedY = y.coerceIn(0, HUD_STRIP_HEIGHT - h)
        return Geometry(clampedX, HUD_STRIP_Y + clampedY, w, h)
    }

    /** Window geometry on display 2 for either the driver screen (1920x720) or the HUD strip. */
    internal fun windowGeometry(
        hudTarget: Boolean,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        panelWidth: Int = PANEL_WIDTH,
        panelHeight: Int = PANEL_HEIGHT,
    ): Geometry = if (hudTarget) {
        clampHudGeometry(x, y, width, height)
    } else {
        Geometry(0, 0, panelWidth, panelHeight)
    }

    /** Outgoing MConfig+ broadcast action for the current target (driver screen vs HUD). */
    internal fun broadcastAction(shown: Boolean, hudTarget: Boolean): String = when {
        hudTarget && shown -> ACTION_HUD_SHOWN
        hudTarget -> ACTION_HUD_END
        shown -> ACTION_SHOWN
        else -> ACTION_END
    }

    /** Computes scale and translation for cropping the 1920x720 stream into the HUD window. */
    internal fun computeHudCrop(
        viewWidth: Int,
        viewHeight: Int,
        fitContain: Boolean,
        zoomPercent: Int,
        panXPercent: Int,
        panYPercent: Int,
    ): HudCrop {
        val w = viewWidth.toFloat()
        val h = viewHeight.toFloat()
        val viewAspect = w / h
        var baseScaleX = 1f
        var baseScaleY = 1f
        if (!fitContain) {
            if (viewAspect > STREAM_ASPECT) {
                baseScaleY = viewAspect / STREAM_ASPECT
            } else {
                baseScaleX = STREAM_ASPECT / viewAspect
            }
        } else {
            if (viewAspect > STREAM_ASPECT) {
                baseScaleX = STREAM_ASPECT / viewAspect
            } else {
                baseScaleY = viewAspect / STREAM_ASPECT
            }
        }
        val zoom = zoomPercent.coerceIn(MonjaroClusterMapSettings.MIN_ZOOM, MonjaroClusterMapSettings.MAX_ZOOM) / 100f
        return HudCrop(
            scaleX = baseScaleX * zoom,
            scaleY = baseScaleY * zoom,
            translateX = (panXPercent / 100f) * w,
            translateY = (panYPercent / 100f) * h,
        )
    }

    fun active(context: Context): Boolean {
        if (!MonjaroHeadUnit.detected) return false
        val appCtx = context.applicationContext ?: context
        if (app == null) app = appCtx
        return detectDisplay(appCtx)
    }

    fun hudTarget(context: Context): Boolean =
        active(context) && MonjaroClusterMapSettings.loadMapTarget(context) == MonjaroClusterMapSettings.TARGET_HUD

    fun clusterContent(
        context: Context,
        default: CarPlayClusterDisplay.Content,
    ): CarPlayClusterDisplay.Content =
        if (active(context)) CarPlayClusterDisplay.Content.INSTRUMENTS else default

    fun width(context: Context, default: Int): Int = if (active(context)) PANEL_WIDTH else default

    fun height(context: Context, default: Int): Int = if (active(context)) PANEL_HEIGHT else default

    fun streamConfig(
        context: Context,
        largerCanvasSupported: (AirPlayDisplayConfig) -> Boolean,
        log: (String) -> Unit,
    ): AirPlayDisplayConfig {
        val hideCards = MonjaroClusterMapSettings.loadHideCards(context)
        val content = if (hideCards) CarPlayClusterDisplay.Content.MAP else AirPlayPersistence.loadClusterContent(context)
        val isHud = hudTarget(context)
        val scale = AirPlayPersistence.loadClusterMapScalePercent(context)
        fun makeStream(s: Int): AirPlayDisplayConfig = CarPlayClusterDisplay.config(
            widthPixels = width(context, PANEL_WIDTH),
            heightPixels = height(context, PANEL_HEIGHT),
            scalePercent = s,
            horizontalStep = 0,
            verticalStep = 0,
            content = content,
            markerXPercent = if (isHud) 50 else AirPlayPersistence.loadClusterMarkerXPercent(context),
            markerYPercent = if (isHud) 50 else AirPlayPersistence.loadClusterMarkerYPercent(context),
            baseSafeArea = CarPlayClusterDisplay.VIRTUAL_SAFE_AREA_PERCENT,
            pointSafeArea = hideCards,
        )
        var config = makeStream(scale)
        if (scale > 100 && !largerCanvasSupported(config)) {
            config = makeStream(100)
        }
        MapMirrors.streamAspect = config.widthPixels.toDouble() / config.heightPixels
        log(
            "Cluster map (driver screen): requesting ${config.widthPixels}x${config.heightPixels} " +
                "safeArea=${config.safeArea} hideCards=$hideCards url=${config.initialUrl}",
        )
        return config
    }

    /** Whether a session's cluster stream has the driver screen's shape, at any map scale, not the 16:9 fallback's. */
    internal fun isPanelStream(width: Int, height: Int): Boolean =
        height > 0 && abs(width.toFloat() / height - STREAM_ASPECT) < 0.05f

    fun attach(context: Context) {
        if (!MonjaroHeadUnit.detected) return
        val appCtx = context.applicationContext ?: context
        app = appCtx
        if (attached) return
        attached = true
        registerDisplayListener(appCtx)
        CarPlayGlance.addConnectionListener(connectionListener)
        MapMirrors.addStreamListener(streamListener)
        if (CarPlayGlance.snapshot().connected) {
            onConnected(true)
        }
    }

    fun release() {
        if (!attached && app == null) return
        attached = false
        CarPlayGlance.removeConnectionListener(connectionListener)
        MapMirrors.removeStreamListener(streamListener)
        unregisterDisplayListener()
        synchronized(this) { ecarx = null }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            teardownSession()
            app = null
        } else {
            main.post {
                if (!attached) {
                    teardownSession()
                    app = null
                }
            }
        }
    }

    /**
     * [release], then waits up to [timeoutMillis] until the main thread has closed the window and told MConfig+
     * that the map ended: for callers whose process is about to be killed. On the main thread that is immediate.
     */
    fun releaseBeforeExit(timeoutMillis: Long = EXIT_END_TIMEOUT_MILLIS) {
        release()
        if (!MonjaroHeadUnit.detected || Looper.myLooper() == Looper.getMainLooper()) return
        val done = CountDownLatch(1)
        // Behind the teardown that release() or the session's end posted.
        main.post { done.countDown() }
        if (!done.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "map end not sent within ${timeoutMillis}ms")
        }
    }

    internal fun hasWindowForTest(): Boolean = root != null

    fun setTurnCard(
        next: ClusterTurnGuidance?,
        x: Int,
        y: Int,
        size: Int,
        opacity: Int,
        night: Boolean,
    ) {
        if (!MonjaroHeadUnit.detected) return
        main.post {
            cardGuidance = next
            cardX = x
            cardY = y
            cardSize = size
            cardOpacity = opacity
            cardNight = night
            applyTurnCard()
        }
    }

    fun relayout(context: Context) {
        if (!MonjaroHeadUnit.detected) return
        val appCtx = context.applicationContext ?: context
        main.post {
            val frame = root ?: return@post
            val manager = wm ?: return@post
            val layoutParams = params ?: return@post
            if (hudTarget(appCtx) != builtHud) return@post
            val geom = geometry(appCtx)
            layoutParams.x = geom.x
            layoutParams.y = geom.y
            layoutParams.width = geom.width
            layoutParams.height = geom.height
            runCatching { manager.updateViewLayout(frame, layoutParams) }
                .onFailure { Log.w(TAG, "relayout failed", it) }
            textureView?.let { crop(it, geom.width, geom.height) }
            frame.invalidate()
        }
    }

    fun toggleMap(): Boolean {
        val ctx = app ?: return false
        if (!active(ctx) || !connected) return false
        main.post {
            if (wanted) hideMap() else showMap()
        }
        return true
    }

    private fun registerDisplayListener(context: Context) {
        synchronized(displayListenerLock) {
            if (displayListenerManager != null) return
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
            runCatching {
                dm.registerDisplayListener(displayListener, main)
                displayListenerManager = dm
            }.onFailure { Log.w(TAG, "display listener registration failed", it) }
        }
    }

    private fun unregisterDisplayListener() {
        val dm = synchronized(displayListenerLock) {
            displayListenerManager.also { displayListenerManager = null }
        } ?: return
        runCatching { dm.unregisterDisplayListener(displayListener) }
    }

    private fun onConnected(on: Boolean) {
        main.post {
            val ctx = app ?: return@post
            if (on) {
                if (!attached) return@post
                sessionConnected = true
                setupConnectedSession(ctx)
            } else {
                teardownSession()
            }
        }
    }

    private fun setupConnectedSession(ctx: Context) {
        registerCommands(ctx)
        if (active(ctx) && AirPlayPersistence.loadClusterMapEnabled(ctx)) {
            registerMapReceiver(ctx)
            BydNavigationOutputs.clusterUiFilter = uiFilter
            connected = true
            if (!autoShown && !hudTarget(ctx)) {
                autoShown = true
                wanted = true
            }
            create(ctx)
        }
    }

    private fun teardownSession() {
        val ctx = app
        if (ctx != null) {
            unregisterCommands(ctx)
            unregisterMapReceiver(ctx)
        }
        if (BydNavigationOutputs.clusterUiFilter === uiFilter) {
            BydNavigationOutputs.clusterUiFilter = null
        }
        sessionConnected = false
        autoShown = false
        connected = false
        val wasWanted = wanted
        val wasHud = builtHud
        wanted = false
        closeWindow()
        stopWorker()
        if (wasWanted) {
            sendBroadcast(shown = false, hudTarget = wasHud)
        }
    }

    private fun clusterUi(requested: Boolean): Boolean {
        if (!requested) return false
        val ctx = app ?: return true
        return !active(ctx) || wanted
    }

    private fun onStreamActive(active: Boolean) {
        val ctx = app ?: return
        if (!active || !connected || !active(ctx)) return
        control(wanted)
    }

    private fun detectDisplay(context: Context): Boolean {
        ecarx?.let { return it }
        return synchronized(this) {
            ecarx?.let { return it }
            val result = runCatching {
                val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val displays = manager?.displays?.map { DisplayInfo(it.displayId, it.name) }.orEmpty()
                hasClusterDisplay(displays)
            }.getOrDefault(false)
            // Only a found display is remembered: at boot, display 2 can appear after DiPlay starts.
            if (result) ecarx = true
            result
        }
    }

    private fun geometry(context: Context): Geometry {
        val isHud = hudTarget(context)
        hud = isHud
        return if (isHud) {
            clampHudGeometry(
                x = MonjaroClusterMapSettings.loadHudValue(context, MonjaroClusterMapSettings.KEY_X, MonjaroClusterMapSettings.DEFAULT_X),
                y = MonjaroClusterMapSettings.loadHudValue(context, MonjaroClusterMapSettings.KEY_Y, MonjaroClusterMapSettings.DEFAULT_Y),
                width = MonjaroClusterMapSettings.loadHudValue(context, MonjaroClusterMapSettings.KEY_W, MonjaroClusterMapSettings.DEFAULT_W),
                height = MonjaroClusterMapSettings.loadHudValue(context, MonjaroClusterMapSettings.KEY_H, MonjaroClusterMapSettings.DEFAULT_H),
            )
        } else {
            Geometry(0, 0, PANEL_WIDTH, PANEL_HEIGHT)
        }
    }

    @SuppressLint("RtlHardcoded")
    private fun create(context: Context) {
        if (root != null) return
        runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
            val display = dm.displays.firstOrNull { it.displayId == DISPLAY_ID } ?: return
            var displayContext = context.createDisplayContext(display)
            val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                displayContext = displayContext.createWindowContext(windowType, null)
            }
            val windowManager = displayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            val geom = geometry(context)
            val frame = SoftEdgeFrame(displayContext) {
                if (hud) MonjaroClusterMapSettings.loadHudValue(context, MonjaroClusterMapSettings.KEY_SOFT, MonjaroClusterMapSettings.DEFAULT_SOFT)
                else 0
            }.apply {
                setBackgroundColor(Color.BLACK)
                alpha = if (wanted) 1f else 0f
            }
            val tv = TextureView(displayContext).apply {
                surfaceTextureListener = MirrorListener(this)
            }
            frame.addView(tv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            val card = ClusterTurnCardView(displayContext).apply { visibility = View.GONE }
            frame.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

            val layoutParams = WindowManager.LayoutParams(
                geom.width,
                geom.height,
                windowType,
                if (wanted) FLAGS_VISIBLE else FLAGS_HIDDEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = geom.x
                y = geom.y
                title = "DiPlay Monjaro cluster map"
            }
            windowManager.addView(frame, layoutParams)
            wm = windowManager
            root = frame
            textureView = tv
            turnCard = card
            builtHud = hud
            params = layoutParams
            applyTurnCard()
            if (wanted) sendBroadcast(shown = true, hudTarget = builtHud)
        }.onFailure {
            Log.w(TAG, "cluster overlay creation failed", it)
        }
    }

    private fun applyTurnCard() {
        val card = turnCard ?: return
        card.setLayout(cardX, cardY, cardSize)
        card.setOpacity(cardOpacity)
        card.setNightMode(cardNight)
        val ctx = app
        val hidden = ctx != null && MonjaroClusterMapSettings.loadHideCards(ctx)
        card.setGuidance(if (hidden) null else cardGuidance)
    }

    private fun setVisible(visible: Boolean) {
        val frame = root ?: return
        frame.alpha = if (visible) 1f else 0f
        val manager = wm ?: return
        val layoutParams = params ?: return
        layoutParams.flags = if (visible) FLAGS_VISIBLE else FLAGS_HIDDEN
        runCatching { manager.updateViewLayout(frame, layoutParams) }
            .onFailure { Log.w(TAG, "visibility update failed", it) }
    }

    private fun closeWindow() {
        val frame = root
        val manager = wm
        root = null
        wm = null
        params = null
        turnCard = null
        textureView = null
        runCatching { MapMirrors.set(MIRROR_KEY, null) }
        if (frame != null && manager != null) {
            runCatching { manager.removeViewImmediate(frame) }
                .onFailure { Log.w(TAG, "window removal failed", it) }
        }
        frame?.release()
    }

    private fun crop(tv: TextureView, width: Int, height: Int) {
        val ctx = app ?: return
        if (width <= 0 || height <= 0) return
        runCatching {
            val matrix = Matrix()
            if (hud) {
                val crop = computeHudCrop(
                    viewWidth = width,
                    viewHeight = height,
                    fitContain = MonjaroClusterMapSettings.loadHudValue(ctx, MonjaroClusterMapSettings.KEY_FIT, MonjaroClusterMapSettings.DEFAULT_FIT) != MonjaroClusterMapSettings.FIT_FILL,
                    zoomPercent = MonjaroClusterMapSettings.loadHudValue(ctx, MonjaroClusterMapSettings.KEY_ZOOM, MonjaroClusterMapSettings.DEFAULT_ZOOM),
                    panXPercent = MonjaroClusterMapSettings.loadHudValue(ctx, MonjaroClusterMapSettings.KEY_PAN_X, MonjaroClusterMapSettings.DEFAULT_PAN_X),
                    panYPercent = MonjaroClusterMapSettings.loadHudValue(ctx, MonjaroClusterMapSettings.KEY_PAN_Y, MonjaroClusterMapSettings.DEFAULT_PAN_Y),
                )
                matrix.postTranslate(crop.translateX, crop.translateY)
                matrix.postScale(crop.scaleX, crop.scaleY, width / 2f, height / 2f)
            }
            tv.setTransform(matrix)
        }
    }

    private fun showMap() {
        if (!connected) return
        val ctx = app ?: return
        val wasWanted = wanted
        wanted = true
        if (root == null) {
            create(ctx)
            return
        }
        setVisible(true)
        if (!wasWanted) control(true)
        sendBroadcast(shown = true, hudTarget = builtHud)
    }

    private fun hideMap() {
        if (!wanted) return
        wanted = false
        control(false)
        setVisible(false)
        sendBroadcast(shown = false, hudTarget = builtHud)
    }

    private fun control(shown: Boolean) {
        val handler = synchronized(workerLock) {
            worker ?: run {
                val thread = HandlerThread("monjaro-cluster-map").apply { start() }
                workerThread = thread
                Handler(thread.looper).also { worker = it }
            }
        }
        handler.post {
            runCatching { BydNavigationOutputs.clusterStreamControl(shown) }
        }
    }

    private fun stopWorker() {
        val thread = synchronized(workerLock) {
            worker?.removeCallbacksAndMessages(null)
            worker = null
            workerThread.also { workerThread = null }
        }
        thread?.quitSafely()
    }

    private fun registerMapReceiver(context: Context) {
        if (mapReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(ACTION_SHOW)
            addAction(ACTION_HIDE)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                when (intent?.action) {
                    ACTION_SHOW -> showMap()
                    ACTION_HIDE -> hideMap()
                }
            }
        }
        runCatching {
            // MConfig+ is an external app that sends hud.AAMAP_SHOW / hud.AAMAP_HIDE without a shared permission.
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            mapReceiver = receiver
        }.onFailure { Log.w(TAG, "map receiver registration failed", it) }
    }

    private fun unregisterMapReceiver(context: Context) {
        val receiver = mapReceiver ?: return
        mapReceiver = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    private fun registerCommands(context: Context) {
        if (commandReceiver != null) return
        val filter = IntentFilter(ACTION_SIRI)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action == ACTION_SIRI) {
                    CarPlayMediaKeys.onExternalSiriKey()
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            commandReceiver = receiver
        }.onFailure { Log.w(TAG, "command receiver registration failed", it) }
    }

    private fun unregisterCommands(context: Context) {
        val receiver = commandReceiver ?: return
        commandReceiver = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    private fun sendBroadcast(shown: Boolean, hudTarget: Boolean) {
        val ctx = app ?: return
        val action = broadcastAction(shown, hudTarget)
        runCatching { ctx.sendBroadcast(Intent(action)) }
            .onFailure { Log.w(TAG, "broadcast $action failed", it) }
    }

    private class MirrorListener(private val tv: TextureView) : TextureView.SurfaceTextureListener {
        private var surface: Surface? = null

        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            runCatching {
                crop(tv, width, height)
                val s = Surface(st)
                surface = s
                MapMirrors.set(MIRROR_KEY, s)
                if (wanted) control(true)
            }
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
            crop(tv, width, height)
        }

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            runCatching { MapMirrors.set(MIRROR_KEY, null) }
            val s = surface
            surface = null
            // Keep the surface alive briefly so MediaCodec finishes draining any in-flight frame.
            main.postDelayed({
                runCatching { s?.release() }
                runCatching { st.release() }
            }, SURFACE_RELEASE_DELAY_MS)
            return false
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
    }

    private class SoftEdgeFrame(
        context: Context,
        private val strength: () -> Int,
    ) : FrameLayout(context) {
        private var mask: Bitmap? = null
        private var maskWidth = 0
        private var maskHeight = 0
        private var maskStrength = 0
        private val maskPaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }

        override fun draw(canvas: Canvas) {
            val amount = strength().coerceIn(MonjaroClusterMapSettings.MIN_SOFT, MonjaroClusterMapSettings.MAX_SOFT)
            val w = width
            val h = height
            if (amount <= 0 || w <= 0 || h <= 0) {
                super.draw(canvas)
                return
            }
            var bmp = mask
            if (bmp == null || maskWidth != w || maskHeight != h || maskStrength != amount) {
                val created = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val radius = maxOf(1f, minOf(w, h) * 0.25f * amount / 100f)
                val paint = Paint().apply {
                    color = Color.WHITE
                    maskFilter = BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL)
                }
                Canvas(created).drawRect(radius, radius, w - radius, h - radius, paint)
                mask?.recycle()
                mask = created
                maskWidth = w
                maskHeight = h
                maskStrength = amount
                bmp = created
            }
            val saved = canvas.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
            super.draw(canvas)
            canvas.drawBitmap(bmp, 0f, 0f, maskPaint)
            canvas.restoreToCount(saved)
        }

        fun release() {
            mask?.recycle()
            mask = null
            maskWidth = 0
            maskHeight = 0
            maskStrength = 0
        }
    }
}
