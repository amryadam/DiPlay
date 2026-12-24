package com.shilapi.xcertplay

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.network.MonjaroHeadUnit
import java.util.concurrent.CountDownLatch

/**
 * What the Geely Monjaro KX11 needs from the car over ADB before CarPlay starts: DiPlay's own permissions
 * (the driver-screen map needs the overlay one) and the car hotspot's current name and key.
 *
 * Home and the CarPlay screen open together, so they share one run. The CarPlay screen waits for it at most
 * [START_WAIT_MILLIS]: an absent ADB answers at once, a slow one must not hold up the connection.
 */
internal object MonjaroStartup {
    const val START_WAIT_MILLIS = 3_000L
    // Home and CarPlay open within a moment of each other; a later opening asks the car again.
    private const val FRESH_MILLIS = 5_000L
    private const val TAG = "DiPlay-MonjaroStart"

    /** [connectionChanged]: a controller already started used old hotspot details, or asked for no map. */
    data class Result(
        val permissionsChanged: Boolean = false,
        val hotspotChanged: Boolean = false,
        val mapEnabled: Boolean = false,
    ) {
        val connectionChanged: Boolean get() = hotspotChanged || mapEnabled
    }

    class Preparation internal constructor() {
        private val done = CountDownLatch(1)
        private val listeners = mutableListOf<(Result) -> Unit>()
        private var result: Result? = null
        private var finishedAt = 0L

        val finished: Boolean @Synchronized get() = result != null

        /** Calls [listener] once, on this thread when already finished, otherwise on the preparing thread. */
        fun onFinished(listener: (Result) -> Unit) {
            val ready = synchronized(this) { result.also { if (it == null) listeners += listener } }
            if (ready != null) listener(ready)
        }

        /** Blocking; off the main thread only. */
        fun await(): Result {
            done.await()
            return synchronized(this) { result!! }
        }

        internal fun finish(value: Result) {
            val waiting = synchronized(this) {
                if (result != null) return
                result = value
                finishedAt = SystemClock.elapsedRealtime()
                listeners.toList().also { listeners.clear() }
            }
            done.countDown()
            waiting.forEach { it(value) }
        }

        @Synchronized
        internal fun reusable(): Boolean =
            result == null || SystemClock.elapsedRealtime() - finishedAt < FRESH_MILLIS
    }

    private var current: Preparation? = null

    /** Joins the run in progress or starts one; null off the KX11 and while a session runs. */
    @Synchronized
    fun prepare(
        context: Context,
        hasSession: Boolean,
        monjaro: Boolean = MonjaroHeadUnit.detected,
        work: (Context) -> Result = ::readFromCar,
    ): Preparation? {
        if (!monjaro || hasSession) return null
        current?.takeIf { it.reusable() }?.let { return it }
        val app = context.applicationContext ?: context
        val preparation = Preparation()
        current = preparation
        Thread({
            val result = runCatching { work(app) }
                .onFailure { Log.w(TAG, "preparation failed", it) }
                .getOrDefault(Result())
            preparation.finish(result)
        }, "diplay-monjaro-start").start()
        return preparation
    }

    @Synchronized
    internal fun resetForTest() { current = null }

    private fun readFromCar(app: Context): Result {
        val mapBefore = AirPlayPersistence.loadClusterMapEnabled(app)
        val permissions = runCatching { AutoPermissions.run(app, hasSession = false) }.getOrDefault(false)
        if (permissions) MonjaroClusterMapSettings.enableClusterMapOnce(app)
        val hotspot = runCatching { CarHotspotSync.sync(app, hasSession = false) }.getOrDefault(false)
        return Result(
            permissionsChanged = permissions,
            hotspotChanged = hotspot,
            mapEnabled = !mapBefore && AirPlayPersistence.loadClusterMapEnabled(app),
        )
    }
}
