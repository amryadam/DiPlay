package com.shilapi.xcertplay.hud

internal data class BydHudGuidance(
    val distanceMeters: Int,
    /** Native HUD arrow (field 28). */
    val maneuver: Int,
    /** Gaode maneuver code: selects the HUD icon (field 8). */
    val gaode: Int = 0,
    val road: String = "",
    val arrivalEpochSeconds: Long? = null,
    /** Route time left, for an arrival time when the iPhone sends no arrival epoch. */
    val remainingSeconds: Long? = null,
    /** Wall-clock time [remainingSeconds] was received, so an arrival time from it does not creep later. */
    val remainingAtMillis: Long? = null,
)

data class BydAppleManeuver(
    val distanceMeters: Int,
    val type: Int,
    val drivingSide: Int,
    val road: String = "",
    val remainingSeconds: Long? = null,
    val remainingMeters: Long? = null,
    val arrivalEpochSeconds: Long? = null,
    /** Second entry of the current maneuver list (0x5201 field 0x0d), for a "then" hint. */
    val nextType: Int? = null,
    val nextDrivingSide: Int = 0,
    /** Display-formatted step distance and unit from 0x5201 fields 0x0b and 0x0c. */
    val stepDisplay: String = "",
    val stepUnit: Int = -1,
    /** Display-formatted remaining distance and unit from 0x5201 fields 0x08 and 0x09. */
    val destDisplay: String = "",
    val destUnit: Int = -1,
    /** True once a step distance (0x5201 field 0x0a) was received on this route. */
    val hasStepDistance: Boolean = false,
)

enum class BydHudRouteChange {
    NONE,
    GUIDANCE,
    CLEAR,
}

/** Decodes the iAP2 route-guidance subset needed by the BYD windshield HUD, cluster and Monjaro HUD broadcasts. */
class BydHudRouteState(
    private val nanoTime: () -> Long = System::nanoTime,
    private val staleRouteNs: Long = STALE_ROUTE_NS,
    private val emptyListHideNs: Long = EMPTY_LIST_HIDE_NS,
    /**
     * The dashboard overlay keeps the last instruction across a wireless session drop: the iPhone
     * often sends NoRouteSet (0) while the tunnel is tearing down, which is not a real arrival.
     * Arrived (2) still ends the route. While the session stays up, NoRouteSet is the driver
     * ending guidance, and the card goes after [noRouteHideNs] unless guidance comes back; a
     * card left showing the last turn after a cancelled route was #511.
     */
    private val keepAcrossNoRoute: Boolean = false,
    private val noRouteHideNs: Long = NO_ROUTE_HIDE_NS,
    private val wallMillis: () -> Long = System::currentTimeMillis,
    /** Fall back to the maneuver description (0x5202 field 2) for the road name when afterRoad is empty. */
    private val descriptionAsRoad: Boolean = false,
    /** Debounce NoRouteSet (0) and Arrived (2) before clearing the route; 0 clears immediately. */
    private val endDelayNs: Long = 0L,
    /** Pick the lowest cached maneuver index when 0x5202 arrives before 0x5201 selects one, and emit distance-only updates. */
    private val fallbackToLowestManeuver: Boolean = false,
) {
    private data class Maneuver(
        val type: Int,
        val drivingSide: Int,
        val afterRoad: String,
        val description: String = "",
    )

    private val maneuvers = mutableMapOf<Int, Maneuver>()
    private var routeActive = false
    private var activeIndex = -1
    private var nextIndex = -1
    private var distanceMeters = 0
    private var hasStepDistance = false
    private var currentRoad = ""
    private var stepDisplay = ""
    private var stepUnit = -1
    private var destDisplay = ""
    private var destUnit = -1
    private var arrivalEpochSeconds: Long? = null
    private var remainingSeconds: Long? = null
    private var remainingAtMillis: Long? = null
    private var remainingMeters: Long? = null
    private var emptyListSinceNs: Long? = null
    private var lastRouteUpdateNs: Long? = null
    private var noRouteSinceNs: Long? = null
    private var endingSinceNs: Long? = null
    private var holdingAcrossDrop = false

    fun accept(messageId: Int, payload: ByteArray): BydHudRouteChange {
        if (!validTlvs(payload)) return BydHudRouteChange.NONE
        // An end that already came due belongs to the previous route: clear before storing new data.
        if (endDelayNs > 0L) {
            val ending = endingSinceNs
            if (ending != null && nanoTime() - ending >= endDelayNs) clear()
        }
        return when (messageId) {
            ROUTE_GUIDANCE_UPDATE -> parseRouteUpdate(payload)
            ROUTE_GUIDANCE_MANEUVER_UPDATE -> parseManeuverUpdate(payload)
            else -> BydHudRouteChange.NONE
        }
    }

    internal fun current(): BydHudGuidance? {
        val maneuver = activeManeuver() ?: return null
        val gaode = BydManeuverCodes.gaode(maneuver.type, maneuver.drivingSide)
        return BydHudGuidance(
            distanceMeters = distanceMeters,
            maneuver = BydManeuverCodes.hudArrow(gaode),
            gaode = gaode,
            road = roadFor(maneuver),
            arrivalEpochSeconds = arrivalEpochSeconds,
            remainingSeconds = remainingSeconds,
            remainingAtMillis = remainingAtMillis,
        )
    }

    /** Next maneuver as Apple sent it, for outputs with a richer icon set than the HUD. */
    fun currentApple(): BydAppleManeuver? {
        val maneuver = activeManeuver() ?: return null
        val next = maneuvers[nextIndex]
        return BydAppleManeuver(
            distanceMeters = distanceMeters,
            type = maneuver.type,
            drivingSide = maneuver.drivingSide,
            road = roadFor(maneuver),
            remainingSeconds = remainingSeconds,
            remainingMeters = remainingMeters,
            arrivalEpochSeconds = arrivalEpochSeconds,
            nextType = next?.type,
            nextDrivingSide = next?.drivingSide ?: 0,
            stepDisplay = stepDisplay,
            stepUnit = stepUnit,
            destDisplay = destDisplay,
            destUnit = destUnit,
            hasStepDistance = hasStepDistance,
        )
    }

    /**
     * Current guidance snapshot for outputs that also emit distance-only updates before the first
     * maneuver detail frame arrives (when [fallbackToLowestManeuver] is enabled).
     */
    fun currentHudSnapshot(): BydAppleManeuver? {
        currentApple()?.let { return it }
        if (!fallbackToLowestManeuver || !hasStepDistance || isExpired()) return null
        val next = maneuvers[nextIndex]
        return BydAppleManeuver(
            distanceMeters = distanceMeters,
            type = -1,
            drivingSide = 0,
            road = currentRoad,
            remainingSeconds = remainingSeconds,
            remainingMeters = remainingMeters,
            arrivalEpochSeconds = arrivalEpochSeconds,
            nextType = next?.type,
            nextDrivingSide = next?.drivingSide ?: 0,
            stepDisplay = stepDisplay,
            stepUnit = stepUnit,
            destDisplay = destDisplay,
            destUnit = destUnit,
            hasStepDistance = true,
        )
    }

    /**
     * Checks debounced end, empty-list timeout, and silence timeout against [nanoTime].
     * Clears state and returns true when an active route expired.
     */
    fun expireIfDue(): Boolean {
        if (!routeActive && !hasStepDistance) return false
        if (!isExpired()) return false
        clear()
        return true
    }

    fun clear(): Boolean {
        val wasActive = routeActive
        routeActive = false
        activeIndex = -1
        nextIndex = -1
        distanceMeters = 0
        hasStepDistance = false
        currentRoad = ""
        stepDisplay = ""
        stepUnit = -1
        destDisplay = ""
        destUnit = -1
        arrivalEpochSeconds = null
        remainingSeconds = null
        remainingAtMillis = null
        remainingMeters = null
        emptyListSinceNs = null
        lastRouteUpdateNs = null
        noRouteSinceNs = null
        endingSinceNs = null
        holdingAcrossDrop = false
        maneuvers.clear()
        return wasActive
    }

    /**
     * The wireless session dropped with guidance on screen. NoRouteSet before the drop, and from the
     * session that replaces it, is the handoff's, so the card stays until new guidance or its stale
     * window.
     */
    fun holdAcrossDrop() {
        noRouteSinceNs = null
        holdingAcrossDrop = true
    }

    private fun isExpired(): Boolean {
        val now = nanoTime()
        val updated = lastRouteUpdateNs ?: return true
        if (now - updated >= staleRouteNs) return true
        val emptySince = emptyListSinceNs
        if (emptySince != null && now - emptySince >= emptyListHideNs) return true
        val noRouteSince = noRouteSinceNs
        if (noRouteSince != null && now - noRouteSince >= noRouteHideNs) return true
        val ending = endingSinceNs
        if (ending != null && now - ending >= endDelayNs) return true
        return false
    }

    private fun activeManeuver(): Maneuver? {
        if (!routeActive || activeIndex < 0) return null
        if (isExpired()) return null
        return maneuvers[activeIndex]
    }

    // The road the driver turns onto is what the next instruction is about; fall back to description and current road.
    private fun roadFor(maneuver: Maneuver): String = maneuver.afterRoad
        .ifEmpty { if (descriptionAsRoad) maneuver.description else "" }
        .ifEmpty { currentRoad }

    private fun parseRouteUpdate(data: ByteArray): BydHudRouteChange {
        // A teardown NoRouteSet is not fresh guidance. Do not let repeated teardown frames
        // extend the retained instruction's lifetime or replace its road/arrival metadata.
        if (keepAcrossNoRoute) {
            var noRoute = false
            forEachTlv(data) { type, value, valueLength ->
                if (type == 0x01 && valueLength >= 1) noRoute = data[value] == 0.toByte()
            }
            if (noRoute) {
                // Repeats keep the first time, so they cannot postpone the hide.
                if (!holdingAcrossDrop && noRouteSinceNs == null) noRouteSinceNs = nanoTime()
                return BydHudRouteChange.NONE
            }
            noRouteSinceNs = null
            holdingAcrossDrop = false
        }
        if (endDelayNs > 0L) {
            var endState = false
            forEachTlv(data) { type, value, valueLength ->
                if (type == 0x01 && valueLength >= 1) {
                    val s = data[value].toInt() and 0xff
                    endState = s == 0 || s == 2
                }
            }
            if (endState) {
                val now = nanoTime()
                lastRouteUpdateNs = now
                if ((routeActive || hasStepDistance) && endingSinceNs == null) endingSinceNs = now
                return BydHudRouteChange.NONE
            }
        }
        lastRouteUpdateNs = nanoTime()
        var state: Int? = null
        var distance: Int? = null
        var firstManeuver: Int? = null
        var secondManeuver: Int? = null
        var listPresent = false
        forEachTlv(data) { type, value, valueLength ->
            when {
                type == 0x01 && valueLength >= 1 -> state = data[value].toInt() and 0xff
                type == 0x03 -> currentRoad = utf8(data, value, valueLength)
                type == 0x05 && valueLength >= 8 -> arrivalEpochSeconds = u64(data, value).takeIf { it > 0 }
                type == 0x06 && valueLength >= 8 -> {
                    remainingSeconds = u64(data, value).takeIf { it >= 0 }
                    remainingAtMillis = wallMillis()
                }
                type == 0x07 && valueLength >= 4 -> remainingMeters = u32(data, value)
                type == 0x08 -> destDisplay = utf8(data, value, valueLength)
                type == 0x09 && valueLength >= 1 -> destUnit = data[value].toInt() and 0xff
                type == 0x0a && valueLength >= 4 -> {
                    distance = u32(data, value).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                type == 0x0b -> stepDisplay = utf8(data, value, valueLength)
                type == 0x0c && valueLength >= 1 -> stepUnit = data[value].toInt() and 0xff
                type == 0x0d -> {
                    listPresent = true
                    if (valueLength >= 2) firstManeuver = u16(data, value)
                    if (valueLength >= 4) secondManeuver = u16(data, value + 2)
                }
            }
        }

        // Only NoRouteSet (0) and Arrived (2) end the route. A wireless handoff often sends
        // NoRouteSet while the session is still coming back — keep the overlay instruction then.
        if (state == 0 || state == 2) {
            return if (clear()) BydHudRouteChange.CLEAR else BydHudRouteChange.NONE
        }
        if (state != null && state!! > 0) endingSinceNs = null
        // The iPhone briefly sends an empty current list every few seconds and while rerouting. Keep the last
        // maneuver (and the cached 0x5202 details, which are never resent) and hide it only if the list stays
        // empty; the bridges' 1 s tick clears the outputs once current() turns null.
        if (listPresent && firstManeuver == null) {
            if (emptyListSinceNs == null) emptyListSinceNs = nanoTime()
            return BydHudRouteChange.NONE
        }
        if (firstManeuver != null) emptyListSinceNs = null
        if (state != null) routeActive = true
        if (firstManeuver != null) {
            activeIndex = firstManeuver!!
            nextIndex = secondManeuver ?: -1
            routeActive = true
        }
        if (distance != null) {
            distanceMeters = distance!!.coerceAtLeast(0)
            hasStepDistance = true
        }
        if (fallbackToLowestManeuver) {
            if (activeIndex < 0 && maneuvers.isNotEmpty()) {
                activeIndex = maneuvers.keys.min()
                routeActive = true
            }
            if (hasStepDistance) routeActive = true
            return if (currentHudSnapshot() != null) BydHudRouteChange.GUIDANCE else BydHudRouteChange.NONE
        }
        return if (current() != null) BydHudRouteChange.GUIDANCE else BydHudRouteChange.NONE
    }

    private fun parseManeuverUpdate(data: ByteArray): BydHudRouteChange {
        if (fallbackToLowestManeuver) lastRouteUpdateNs = nanoTime()
        var index: Int? = null
        var type: Int? = null
        var drivingSide = 0
        var afterRoad = ""
        var description = ""
        forEachTlv(data) { id, value, valueLength ->
            when {
                id == 0x01 && valueLength >= 2 -> index = u16(data, value)
                id == 0x02 -> description = utf8(data, value, valueLength)
                id == 0x03 && valueLength >= 1 -> type = data[value].toInt() and 0xff
                id == 0x04 -> afterRoad = utf8(data, value, valueLength)
                id == 0x08 && valueLength >= 1 -> drivingSide = data[value].toInt() and 0xff
            }
        }
        if (index != null && type != null) {
            maneuvers[index!!] = Maneuver(type!!, drivingSide, afterRoad, description)
            if (fallbackToLowestManeuver) emptyListSinceNs = null
        }
        if (fallbackToLowestManeuver) {
            if (activeIndex < 0 && maneuvers.isNotEmpty()) {
                activeIndex = maneuvers.keys.min()
                routeActive = true
            }
            return if (currentHudSnapshot() != null) BydHudRouteChange.GUIDANCE else BydHudRouteChange.NONE
        }
        return if (current() != null) BydHudRouteChange.GUIDANCE else BydHudRouteChange.NONE
    }

    private inline fun forEachTlv(data: ByteArray, block: (Int, Int, Int) -> Unit) {
        var offset = 0
        while (offset < data.size) {
            val length = u16(data, offset)
            block(u16(data, offset + 2), offset + TLV_HEADER_BYTES, length - TLV_HEADER_BYTES)
            offset += length
        }
    }

    private fun validTlvs(data: ByteArray): Boolean {
        var offset = 0
        while (offset < data.size) {
            if (offset + TLV_HEADER_BYTES > data.size) return false
            val length = u16(data, offset)
            if (length < TLV_HEADER_BYTES || length > data.size - offset) return false
            offset += length
        }
        return offset == data.size
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)

    private fun u32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xff) shl 24) or
            ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or
            (data[offset + 3].toLong() and 0xff)

    private fun u64(data: ByteArray, offset: Int): Long = (u32(data, offset) shl 32) or u32(data, offset + 4)

    // iAP2 utf8 parameters are NUL-terminated.
    private fun utf8(data: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && data[end] != 0.toByte()) end++
        return String(data, offset, end - offset, Charsets.UTF_8).trim()
    }

    companion object {
        const val ROUTE_GUIDANCE_UPDATE = 0x5201
        const val ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202
        private const val TLV_HEADER_BYTES = 4
        private const val STALE_ROUTE_NS = 30_000_000_000L
        private const val EMPTY_LIST_HIDE_NS = 3_000_000_000L
        private const val NO_ROUTE_HIDE_NS = 5_000_000_000L
    }
}
