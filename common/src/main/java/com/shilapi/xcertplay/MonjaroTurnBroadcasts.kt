package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.shilapi.xcertplay.glance.CarPlayGlance
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.hud.BydAppleManeuver
import com.shilapi.xcertplay.hud.BydHudRouteChange
import com.shilapi.xcertplay.hud.BydHudRouteState
import com.shilapi.xcertplay.network.MonjaroHeadUnit
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Broadcasts CarPlay turn-by-turn guidance to MConfig+ on the Geely Monjaro KX11 (ECARX).
 *
 * Ports G3.2's `cphud` (`CpHud`, `Text`, `Arrows`) with the exact broadcast actions, extra keys,
 * text formatting, and timing rules (3 s resend, 3 s end debounce, 5 s empty-list timeout, 30 s
 * silence timeout), while reusing upstream's [BydHudRouteState] TLV parser and public
 * `ic_maneuver_*` vector drawables.
 *
 * Arrow bitmap rendering with roundabout exit badge adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 */
internal object MonjaroTurnBroadcasts {
    private const val TAG = "DiPlay-MonjaroHud"

    const val ACTION_MANEUVER = "com.yandex.MANEUVER"
    const val ACTION_NEXT_DISTANCE = "com.yandex.NIXT"
    const val ACTION_NEXT_STREET = "com.yandex.NEXTSTREET"
    const val ACTION_ARRIVAL = "com.yandex.ARRIVAL"
    const val ACTION_DISTANCE = "com.yandex.DISTANCE"
    const val ACTION_TIME = "com.yandex.TIME"
    const val ACTION_ALIVE = "hud.NAVI_ALIVE"
    const val ACTION_END = "hud.NAVI_END"

    const val EXTRA_MANEUVER_BITMAP = "maneuver_bitmap"
    const val EXTRA_NEXT_TEXT = "next_text"
    const val EXTRA_NEXT_STREET = "next_street"
    const val EXTRA_ARRIVAL_TEXT = "Arrival_text"
    const val EXTRA_DISTANCE_TEXT = "Distance_text"
    const val EXTRA_TIME_TEXT = "Time_text"

    const val RESEND_MS = 3_000L
    const val END_DEBOUNCE_MS = 3_000L
    const val EMPTY_LIST_MS = 5_000L
    const val SILENCE_MS = 30_000L
    private const val TICK_MS = 1_000L
    private const val ARROW_BITMAP_SIZE = 128
    private const val EXIT_END_TIMEOUT_MILLIS = 500L

    /** Mapped Android Auto maneuver code and roundabout exit number (0 when not a numbered exit). */
    internal data class AaManeuver(val code: Int, val roundaboutExit: Int = 0)

    /** Public drawable resource and optional roundabout exit badge for a maneuver. */
    internal data class ArrowSpec(@DrawableRes val drawableRes: Int, val roundaboutExit: Int = 0)

    /** Rendered broadcast payload ready to send over Android broadcasts. */
    internal data class Payload(
        val arrow: ArrowSpec?,
        val nextText: String,
        val nextStreet: String,
        val arrivalText: String?,
        val distanceText: String,
        val timeText: String?,
    )

    internal sealed class Action {
        data object None : Action()
        data class Send(val maneuver: BydAppleManeuver) : Action()
        data object End : Action()
    }

    /**
     * Pure timing and route-guidance state machine backed by [BydHudRouteState], with an injected
     * millisecond clock so resend, end debounce, empty-list, and silence rules are unit-testable.
     */
    internal class Engine(
        private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    ) {
        private val route = BydHudRouteState(
            nanoTime = { nowMillis() * 1_000_000L },
            staleRouteNs = SILENCE_MS * 1_000_000L,
            emptyListHideNs = EMPTY_LIST_MS * 1_000_000L,
            descriptionAsRoad = true,
            endDelayNs = END_DEBOUNCE_MS * 1_000_000L,
            fallbackToLowestManeuver = true,
        )
        var active: Boolean = false
            private set
        private var lastSentMs: Long = 0L

        fun onFrame(messageId: Int, payload: ByteArray): Action {
            if (messageId != BydHudRouteState.ROUTE_GUIDANCE_UPDATE &&
                messageId != BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE
            ) {
                return Action.None
            }
            val change = route.accept(messageId, payload)
            return when (change) {
                BydHudRouteChange.GUIDANCE -> {
                    val snapshot = route.currentHudSnapshot() ?: return Action.None
                    active = true
                    lastSentMs = nowMillis()
                    Action.Send(snapshot)
                }
                BydHudRouteChange.CLEAR -> endIfActive()
                BydHudRouteChange.NONE -> Action.None
            }
        }

        fun onDisconnect(): Action = endIfActive()

        fun tick(): Action {
            if (!active) return Action.None
            if (route.expireIfDue()) {
                active = false
                lastSentMs = 0L
                return Action.End
            }
            val now = nowMillis()
            if (now - lastSentMs >= RESEND_MS) {
                val snapshot = route.currentHudSnapshot() ?: return endIfActive()
                lastSentMs = now
                return Action.Send(snapshot)
            }
            return Action.None
        }

        private fun endIfActive(): Action {
            val wasActive = active
            active = false
            lastSentMs = 0L
            route.clear()
            return if (wasActive) Action.End else Action.None
        }
    }

    private val workerLock = Any()
    private var workerThread: HandlerThread? = null
    private var retiringThread: HandlerThread? = null
    private var worker: Handler? = null
    private val engine = Engine()
    private val arrowCache = HashMap<ArrowSpec, Bitmap>()

    @Volatile private var app: Context? = null
    @Volatile private var attached = false
    @Volatile private var connected = false

    private val connectionListener: (Boolean) -> Unit = { on -> onConnected(on) }
    private val frameListener: (Int, ByteArray) -> Unit = { id, payload -> onIap2(id, payload) }

    private val tickRunnable = object : Runnable {
        override fun run() {
            runCatching { dispatch(engine.tick()) }
                .onFailure { Log.w(TAG, "tick failed", it) }
            synchronized(workerLock) {
                if (connected) worker?.postDelayed(this, TICK_MS)
            }
        }
    }

    fun attach(context: Context) {
        if (!MonjaroHeadUnit.detected) return
        app = context.applicationContext ?: context
        if (attached) return
        attached = true
        CarPlayGlance.addConnectionListener(connectionListener)
        CarPlayGlance.routeFrameListener = frameListener
        if (CarPlayGlance.snapshot().connected) {
            onConnected(true)
        }
    }

    fun release() {
        if (!attached && app == null) return
        attached = false
        CarPlayGlance.removeConnectionListener(connectionListener)
        if (CarPlayGlance.routeFrameListener === frameListener) {
            CarPlayGlance.routeFrameListener = null
        }
        onConnected(false)
        app = null
    }

    private fun onConnected(on: Boolean) {
        if (on) {
            connected = true
            val handler = ensureWorker()
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed(tickRunnable, TICK_MS)
            return
        }
        connected = false
        val ctx = app
        val handler: Handler?
        val thread: HandlerThread?
        synchronized(workerLock) {
            handler = worker
            thread = workerThread
            worker = null
            workerThread = null
            if (thread != null) retiringThread = thread
        }
        if (handler != null && thread != null) {
            handler.removeCallbacks(tickRunnable)
            handler.post {
                runCatching { dispatch(engine.onDisconnect(), ctx) }
                arrowCache.clear()
                thread.quitSafely()
            }
        } else {
            arrowCache.clear()
        }
    }

    /**
     * [release], then waits up to [timeoutMillis] for the end of guidance to be broadcast: for callers whose
     * process is about to be killed. The worker needs no main thread, so waiting there cannot deadlock.
     */
    fun releaseBeforeExit(timeoutMillis: Long = EXIT_END_TIMEOUT_MILLIS) {
        release()
        // Also when the session's end released it already: its worker may still be on the way out.
        val retiring = synchronized(workerLock) { retiringThread } ?: return
        if (retiring === Thread.currentThread()) return
        retiring.join(timeoutMillis)
        if (retiring.isAlive) Log.w(TAG, "end of guidance not sent within ${timeoutMillis}ms")
    }

    /** Waits for queued worker frames and any in-flight disconnect cleanup to finish. */
    internal fun awaitIdleForTest(timeoutMs: Long = 5_000L): Boolean {
        val handler: Handler?
        val retiring: HandlerThread?
        synchronized(workerLock) {
            handler = worker
            retiring = retiringThread
        }
        if (handler != null) {
            val latch = java.util.concurrent.CountDownLatch(1)
            if (handler.post { latch.countDown() }) {
                if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) return false
            }
        }
        if (retiring != null) {
            retiring.join(timeoutMs)
            if (retiring.isAlive) return false
            synchronized(workerLock) {
                if (retiringThread === retiring) retiringThread = null
            }
        }
        return true
    }

    private fun onIap2(messageId: Int, payload: ByteArray) {
        if (!connected) return
        if (messageId != BydHudRouteState.ROUTE_GUIDANCE_UPDATE &&
            messageId != BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE
        ) {
            return
        }
        val copy = payload.clone()
        val handler = ensureWorker()
        handler.post {
            runCatching { dispatch(engine.onFrame(messageId, copy)) }
                .onFailure { Log.w(TAG, "frame handling failed", it) }
        }
    }

    private fun ensureWorker(): Handler = synchronized(workerLock) {
        worker ?: run {
            val thread = HandlerThread("monjaro-turn-broadcasts").apply { start() }
            workerThread = thread
            Handler(thread.looper).also { worker = it }
        }
    }

    private fun dispatch(action: Action, context: Context? = app) {
        val ctx = context ?: return
        when (action) {
            Action.None -> Unit
            Action.End -> {
                runCatching { ctx.sendBroadcast(Intent(ACTION_END)) }
                    .onFailure { Log.w(TAG, "NAVI_END broadcast failed", it) }
            }
            is Action.Send -> sendPayload(ctx, buildPayload(action.maneuver))
        }
    }

    private fun sendPayload(context: Context, payload: Payload) {
        payload.arrow?.let { spec ->
            renderArrow(context, spec)?.let { bitmap ->
                context.sendBroadcast(Intent(ACTION_MANEUVER).putExtra(EXTRA_MANEUVER_BITMAP, bitmap))
            }
        }
        if (payload.nextText.isNotEmpty()) {
            context.sendBroadcast(Intent(ACTION_NEXT_DISTANCE).putExtra(EXTRA_NEXT_TEXT, payload.nextText))
        }
        if (payload.nextStreet.isNotEmpty()) {
            context.sendBroadcast(Intent(ACTION_NEXT_STREET).putExtra(EXTRA_NEXT_STREET, payload.nextStreet))
        }
        payload.arrivalText?.let { arrival ->
            context.sendBroadcast(Intent(ACTION_ARRIVAL).putExtra(EXTRA_ARRIVAL_TEXT, arrival))
        }
        if (payload.distanceText.isNotEmpty()) {
            context.sendBroadcast(Intent(ACTION_DISTANCE).putExtra(EXTRA_DISTANCE_TEXT, payload.distanceText))
        }
        payload.timeText?.let { time ->
            context.sendBroadcast(Intent(ACTION_TIME).putExtra(EXTRA_TIME_TEXT, time))
        }
        context.sendBroadcast(Intent(ACTION_ALIVE))
    }

    /** Renders a public vector arrow drawable (plus optional roundabout exit badge) to a cached bitmap. */
    private fun renderArrow(context: Context, spec: ArrowSpec): Bitmap? {
        arrowCache[spec]?.let { return it }
        val drawable = ContextCompat.getDrawable(context, spec.drawableRes)?.mutate() ?: return null
        val bitmap = Bitmap.createBitmap(ARROW_BITMAP_SIZE, ARROW_BITMAP_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, ARROW_BITMAP_SIZE, ARROW_BITMAP_SIZE)
        drawable.draw(canvas)
        if (spec.roundaboutExit > 0) {
            val badge = ARROW_BITMAP_SIZE * 0.42f
            val cx = ARROW_BITMAP_SIZE - badge / 2f
            val cy = ARROW_BITMAP_SIZE - badge / 2f
            canvas.drawCircle(cx, cy, badge / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = badge * 0.62f
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
            canvas.drawText(
                spec.roundaboutExit.toString(),
                cx,
                cy - (textPaint.descent() + textPaint.ascent()) / 2f,
                textPaint,
            )
        }
        arrowCache[spec] = bitmap
        return bitmap
    }

    /** Builds the formatted text and arrow fields for one broadcast cycle. */
    internal fun buildPayload(
        maneuver: BydAppleManeuver,
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Payload {
        val leftHand = maneuver.drivingSide == 1
        val aa = if (maneuver.type >= 0) toAaManeuver(maneuver.type, leftHand) else AaManeuver(-1, 0)
        val arrow = maneuverArrow(maneuver.type, leftHand)
        val stepMeters = if (maneuver.hasStepDistance) maneuver.distanceMeters.toLong() else -1L
        val nextText = formatDisplayDistance(stepMeters, maneuver.stepDisplay, maneuver.stepUnit, locale)
        val nextStreet = formatNextStreet(
            road = maneuver.road,
            aa = aa,
            nextType = maneuver.nextType,
            nextLeftHand = maneuver.nextDrivingSide == 1,
            locale = locale,
        )
        val arrivalText = maneuver.arrivalEpochSeconds?.takeIf { it > 0 }?.let { formatClock(it, timeZone) }
        val destMeters = maneuver.remainingMeters ?: -1L
        val distanceText = formatDisplayDistance(destMeters, maneuver.destDisplay, maneuver.destUnit, locale)
        val timeText = maneuver.remainingSeconds?.takeIf { it >= 0 }?.let { formatDuration(it, locale) }
        return Payload(
            arrow = arrow,
            nextText = nextText,
            nextStreet = nextStreet,
            arrivalText = arrivalText,
            distanceText = distanceText,
            timeText = timeText,
        )
    }

    /** Maps Apple's `RouteGuidanceManeuverType` to Android Auto's maneuver code + roundabout exit. */
    internal fun toAaManeuver(type: Int, leftHandTraffic: Boolean): AaManeuver {
        if (type in 28..46) {
            return AaManeuver(if (leftHandTraffic) 32 else 34, type - 27)
        }
        return when (type) {
            1, 20 -> AaManeuver(7)
            2, 21 -> AaManeuver(8)
            3, 5, 51 -> AaManeuver(36)
            4, 18, 19, 26 -> AaManeuver(if (leftHandTraffic) 12 else 11)
            6 -> AaManeuver(30)
            7 -> AaManeuver(31)
            8 -> AaManeuver(if (leftHandTraffic) 21 else 22)
            9 -> AaManeuver(if (leftHandTraffic) 13 else 14)
            10, 12, 27 -> AaManeuver(39)
            11 -> AaManeuver(1)
            13, 52 -> AaManeuver(3)
            14, 53 -> AaManeuver(4)
            15, 16, 17 -> AaManeuver(37)
            22 -> AaManeuver(21)
            23 -> AaManeuver(22)
            24 -> AaManeuver(41)
            25 -> AaManeuver(42)
            47 -> AaManeuver(9)
            48 -> AaManeuver(10)
            49 -> AaManeuver(5)
            50 -> AaManeuver(6)
            else -> AaManeuver(-1)
        }
    }

    /** Maps Apple's `RouteGuidanceManeuverType` to one of upstream's public `ic_maneuver_*` drawables. */
    internal fun maneuverArrow(type: Int, leftHandTraffic: Boolean): ArrowSpec? {
        if (type < 0) return null
        val aa = toAaManeuver(type, leftHandTraffic)
        if (aa.code < 0) return null
        val drawableRes = when (aa.code) {
            1, 2, 36, 37, 38 -> R.drawable.ic_maneuver_straight
            3, 5, 13, 15, 17, 21, 23, 25, 27 -> R.drawable.ic_maneuver_slight_left
            4, 6, 14, 16, 18, 22, 24, 26, 28 -> R.drawable.ic_maneuver_slight_right
            7 -> R.drawable.ic_maneuver_left
            8 -> R.drawable.ic_maneuver_right
            9 -> R.drawable.ic_maneuver_sharp_left
            10 -> R.drawable.ic_maneuver_sharp_right
            11, 19 -> R.drawable.ic_maneuver_u_turn_left
            12, 20 -> R.drawable.ic_maneuver_u_turn_right
            29 -> R.drawable.ic_maneuver_straight
            30, 31, 32, 33, 34, 35 -> R.drawable.ic_maneuver_roundabout
            39, 40, 41, 42 -> R.drawable.ic_maneuver_destination
            else -> return null
        }
        return ArrowSpec(drawableRes, aa.roundaboutExit)
    }

    internal fun formatNextStreet(
        road: String,
        aa: AaManeuver,
        nextType: Int?,
        nextLeftHand: Boolean,
        locale: Locale = Locale.getDefault(),
    ): String {
        var street = road.ifEmpty { maneuverWord(aa.code, aa.roundaboutExit, locale) }
        if (nextType != null && nextType >= 0) {
            val nextAa = toAaManeuver(nextType, nextLeftHand)
            val nextWord = maneuverWord(nextAa.code, nextAa.roundaboutExit, locale)
            if (nextWord.isNotEmpty()) {
                val thenText = thenPrefix(locale) + nextWord
                street = if (street.isEmpty()) thenText else "$street · $thenText"
            }
        }
        return street
    }

    internal fun formatDisplayDistance(
        meters: Long,
        displayString: String,
        unit: Int,
        locale: Locale = Locale.getDefault(),
    ): String {
        if (displayString.isNotEmpty() && unit in 0..4) {
            val shown = displayString.replace(',', '.').toDoubleOrNull()
            if (shown != null && matchesMeters(shown, unit, meters)) {
                val unitText = when (unit) {
                    0 -> kmLabel(locale)
                    1 -> localized(locale, "mi", "ميل", "ми")
                    2 -> mLabel(locale)
                    3 -> localized(locale, "yd", "ياردة", "ярд")
                    else -> localized(locale, "ft", "قدم", "фт")
                }
                return "$displayString $unitText"
            }
        }
        return if (meters >= 0) formatDistance(meters, locale) else ""
    }

    /**
     * The iPhone's display text can lag behind the metres it sends. As G3.2 does, trust the text only within
     * 60 m or a quarter of the metres, whichever is more; without metres there is nothing to compare.
     */
    private fun matchesMeters(shown: Double, unit: Int, meters: Long): Boolean {
        if (meters < 0) return true
        val metersPerUnit = when (unit) {
            0 -> 1000.0
            1 -> 1609.344
            2 -> 1.0
            3 -> 0.9144
            else -> 0.3048
        }
        return abs(shown * metersPerUnit - meters) <= maxOf(60.0, meters * 0.25)
    }

    internal fun formatDistance(meters: Long, locale: Locale = Locale.getDefault()): String {
        if (meters < 95) {
            val rounded = (meters / 10.0f).roundToInt() * 10
            return "$rounded ${mLabel(locale)}"
        }
        val rounded50 = (meters / 50.0f).roundToInt() * 50
        if (rounded50 < 1000) {
            return "$rounded50 ${mLabel(locale)}"
        }
        return if (meters < 9950) {
            "${String.format(Locale.US, "%.1f", meters / 1000.0f)} ${kmLabel(locale)}"
        } else {
            "${(meters / 1000.0f).roundToInt()} ${kmLabel(locale)}"
        }
    }

    internal fun formatDuration(seconds: Long, locale: Locale = Locale.getDefault()): String {
        val totalMinutes = maxOf(1L, (seconds + 30L) / 60L)
        val min = localized(locale, "min", "د", "мин")
        val hour = localized(locale, "h", "س", "ч")
        if (totalMinutes < 60) return "$totalMinutes $min"
        val hours = totalMinutes / 60
        val rem = totalMinutes % 60
        return if (rem == 0L) "$hours $hour" else "$hours $hour $rem $min"
    }

    internal fun formatClock(epochSeconds: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val calendar = Calendar.getInstance(timeZone).apply {
            timeInMillis = epochSeconds * 1000L
        }
        return String.format(
            Locale.US,
            "%02d:%02d",
            calendar.get(Calendar.HOUR_OF_DAY),
            calendar.get(Calendar.MINUTE),
        )
    }

    internal fun maneuverWord(aaCode: Int, exit: Int, locale: Locale = Locale.getDefault()): String = when (aaCode) {
        1 -> localized(locale, "Depart", "انطلق", "Старт")
        2 -> localized(locale, "Continue", "تابع", "Продолжайте")
        3 -> localized(locale, "Keep left", "الزم اليسار", "Держитесь левее")
        4 -> localized(locale, "Keep right", "الزم اليمين", "Держитесь правее")
        5 -> localized(locale, "Slight left", "انعطف قليلاً لليسار", "Плавно налево")
        6 -> localized(locale, "Slight right", "انعطف قليلاً لليمين", "Плавно направо")
        7 -> localized(locale, "Turn left", "انعطف يساراً", "Налево")
        8 -> localized(locale, "Turn right", "انعطف يميناً", "Направо")
        9 -> localized(locale, "Sharp left", "انعطف بحدة يساراً", "Резко налево")
        10 -> localized(locale, "Sharp right", "انعطف بحدة يميناً", "Резко направо")
        11, 12, 19, 20 -> localized(locale, "U-turn", "استدر للخلف", "Разворот")
        13, 15, 17 -> localized(locale, "Ramp on the left", "اسلك المدخل يساراً", "Въезд налево")
        14, 16, 18 -> localized(locale, "Ramp on the right", "اسلك المدخل يميناً", "Въезд направо")
        21, 23 -> localized(locale, "Exit left", "اخرج يساراً", "Съезд налево")
        22, 24 -> localized(locale, "Exit right", "اخرج يميناً", "Съезд направо")
        25 -> localized(locale, "Fork left", "الزم اليسار عند التفرع", "Левее на развилке")
        26 -> localized(locale, "Fork right", "الزم اليمين عند التفرع", "Правее на развилке")
        27, 28, 29 -> localized(locale, "Merge", "اندمج", "Перестройтесь")
        30, 31, 32, 33, 34, 35 -> when {
            exit > 0 -> localized(locale, "Roundabout, exit $exit", "الدوار، المخرج $exit", "По кольцу, $exit-й съезд")
            aaCode == 31 -> localized(locale, "Exit roundabout", "اخرج من الدوار", "Съезд с кольца")
            aaCode == 30 -> localized(locale, "Enter roundabout", "ادخل الدوار", "На кольцо")
            else -> localized(locale, "Roundabout", "الدوار", "Круговое движение")
        }
        36 -> localized(locale, "Straight", "استمر مستقيماً", "Прямо")
        37 -> localized(locale, "Ferry", "عبّارة", "Паром")
        38 -> localized(locale, "Ferry train", "قطار العبّارة", "Паром-поезд")
        39, 40 -> localized(locale, "Arrive", "الوصول", "Прибытие")
        41 -> localized(locale, "Destination on the left", "الوجهة على اليسار", "Прибытие слева")
        42 -> localized(locale, "Destination on the right", "الوجهة على اليمين", "Прибытие справа")
        else -> ""
    }

    private fun thenPrefix(locale: Locale): String = localized(locale, "then ", "ثم ", "затем ")
    private fun mLabel(locale: Locale): String = localized(locale, "m", "م", "м")
    private fun kmLabel(locale: Locale): String = localized(locale, "km", "كم", "км")

    private fun localized(locale: Locale, en: String, ar: String, ru: String): String = when (locale.language) {
        AppLocale.ARABIC -> ar
        AppLocale.RUSSIAN, AppLocale.UKRAINIAN, "kk", "be" -> ru
        else -> en
    }
}
