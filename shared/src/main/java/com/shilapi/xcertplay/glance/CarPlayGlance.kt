package com.shilapi.xcertplay.glance

import com.shilapi.xcertplay.hud.BydHudRouteState
import com.shilapi.xcertplay.hud.ClusterSongState
import com.shilapi.xcertplay.iap2.message.Iap2LaneGuidance
import com.shilapi.xcertplay.iap2.message.LaneGuidanceLane
import com.shilapi.xcertplay.iap2.wire.Iap2Frame

import java.util.concurrent.CopyOnWriteArrayList

/**
 * What CarPlay is doing, at a glance, for widgets and other screens outside CarPlay: the next
 * maneuver from iAP2 route guidance (0x5201/0x5202) and the song from NowPlayingUpdate (0x5001).
 * Fed by every CarPlay session, whatever the BYD output settings.
 */
object CarPlayGlance {
    /** One state of the glance; [maneuverType] is Apple's RouteGuidanceManeuverType, null without a route. */
    data class Snapshot(
        val connected: Boolean = false,
        val maneuverType: Int? = null,
        val drivingSide: Int = 0,
        val distanceMeters: Int = 0,
        val road: String = "",
        val arrivalEpochSeconds: Long? = null,
        val remainingSeconds: Long? = null,
        val remainingMeters: Long? = null,
        val song: String? = null,
        val playing: Boolean = false,
    )

    private const val LANE_GUIDANCE_UPDATE = 0x5204
    private const val TAG = "DiPlay-Lane"

    private val route = BydHudRouteState()
    private val song = ClusterSongState()
    private var connected = false
    private var last = Snapshot()

    /** Called with each new snapshot, on the thread that changed it. */
    @Volatile var listener: ((Snapshot) -> Unit)? = null

    /** Lane guidance from 0x5204, on the iAP2 thread; empty when the lane strip goes away. */
    @Volatile var laneListener: ((List<LaneGuidanceLane>) -> Unit)? = null

    /** Raw iAP2 route guidance frames (0x5201 / 0x5202), on the iAP2 thread. */
    @Volatile var routeFrameListener: ((Int, ByteArray) -> Unit)? = null

    private val connectionListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    fun addConnectionListener(listener: (Boolean) -> Unit) {
        if (!connectionListeners.contains(listener)) connectionListeners.add(listener)
    }

    fun removeConnectionListener(listener: (Boolean) -> Unit) {
        connectionListeners.remove(listener)
    }

    /** The last strip written to the log: Apple Maps repeats it while the overlap lasts. */
    private var loggedLanes: List<LaneGuidanceLane>? = null

    /** Refresh time-dependent guidance even when no new metadata frame has arrived. */
    fun snapshot(): Snapshot {
        val (changed, current) = synchronized(this) { publishLocked() to last }
        changed?.let { listener?.invoke(it) }
        return current
    }

    fun onFrame(frame: Iap2Frame) {
        if (frame.messageId == LANE_GUIDANCE_UPDATE) {
            // Lane guidance is a side channel: log it, hand it to whoever draws lanes, and leave
            // the route/now-playing state alone.
            val lanes = runCatching { Iap2LaneGuidance.parse(frame.payload) }.getOrDefault(emptyList())
            if (lanes != loggedLanes) {
                loggedLanes = lanes
                android.util.Log.i(TAG, "0x5204 " + describeLanes(lanes, frame.payload))
            }
            laneListener?.invoke(lanes)
            return
        }
        val routeFrame = frame.messageId == BydHudRouteState.ROUTE_GUIDANCE_UPDATE ||
            frame.messageId == BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE
        if (routeFrame) {
            routeFrameListener?.let { listener ->
                runCatching { listener(frame.messageId, frame.payload) }
            }
        }
        val changed = synchronized(this) {
            when (frame.messageId) {
                BydHudRouteState.ROUTE_GUIDANCE_UPDATE, BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE ->
                    runCatching { route.accept(frame.messageId, frame.payload) }
                ClusterSongState.NOW_PLAYING_UPDATE -> runCatching { song.accept(frame) }
                else -> return
            }
            publishLocked()
        }
        changed?.let { listener?.invoke(it) }
    }

    fun setConnected(next: Boolean) {
        val changed = synchronized(this) {
            if (connected == next) return
            connected = next
            if (!next) {
                route.clear()
                song.clear()
            }
            publishLocked()
        }
        changed?.let { listener?.invoke(it) }
        connectionListeners.forEach { listener ->
            runCatching { listener(next) }.onFailure { android.util.Log.w(TAG, "connection listener failed", it) }
        }
    }

    /**
     * One line per lane strip for the diagnostic report: the parsed fields, and the raw payload once,
     * so a report from a car we cannot test still shows what the phone actually sent.
     */
    private fun describeLanes(lanes: List<LaneGuidanceLane>, payload: ByteArray): String {
        if (lanes.isEmpty()) return "lane strip cleared"
        val strip = lanes.joinToString("; ") {
            "i=${it.index} st=${it.status} a=${it.angle} h=${it.highlightAngle}"
        }
        return "lanes=${lanes.size} [$strip] raw=" + payload.joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }
    }

    private fun publishLocked(): Snapshot? {
        val maneuver = route.currentApple()
        val current = song.current()
        val next = Snapshot(
            connected = connected,
            maneuverType = maneuver?.type,
            drivingSide = maneuver?.drivingSide ?: 0,
            distanceMeters = maneuver?.distanceMeters ?: 0,
            road = maneuver?.road.orEmpty(),
            arrivalEpochSeconds = maneuver?.arrivalEpochSeconds,
            remainingSeconds = maneuver?.remainingSeconds,
            remainingMeters = maneuver?.remainingMeters,
            song = current?.text,
            playing = current?.playing ?: false,
        )
        if (next == last) return null
        last = next
        return next
    }
}
