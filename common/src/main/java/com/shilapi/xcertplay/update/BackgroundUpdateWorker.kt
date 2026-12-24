package com.shilapi.xcertplay.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.shilapi.xcertplay.CarPlayBackgroundSession
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit

internal object BackgroundUpdatePolicy {
    /** A stored but inactive session is connecting or recovering. Active sessions are safe. */
    fun connectionBusy(hasSession: Boolean, active: Boolean): Boolean = hasSession && !active

    /** Whether [release] still has to be downloaded. [ready] is its verified download, if there is one. */
    fun downloadDue(enabled: Boolean, release: UpdateRelease?, ready: File?, rejected: Boolean): Boolean =
        enabled && release != null && ready == null && !rejected
}

internal class BackgroundUpdateWorker(
    context: Context,
    parameters: WorkerParameters,
    private val updatesAvailable: Boolean = UpdateClient.UPDATES_AVAILABLE,
    /** The three steps that need the internet; tests replace them. */
    private val internet: (ConnectivityManager) -> Network? = InternetNetworkSelector::select,
    private val lookup: (String, Network) -> UpdateRelease? = { installedVersion, network ->
        UpdateReleaseLookup.latest(
            installedVersion = installedVersion,
            userAgent = "DiPlay/$installedVersion",
            openConnection = network::openConnection,
            updatesAvailable = updatesAvailable,
        )
    },
    private val fetch: (UpdateRelease, Network) -> File = { release, network ->
        ReadyUpdate.fetch(
            context.applicationContext,
            release,
            openConnection = { network.openConnection(it) as HttpURLConnection },
            updatesAvailable = updatesAvailable,
        )
    },
) : Worker(context, parameters) {
    // WorkManager's default WorkerFactory instantiates via the 2-argument constructor.
    constructor(context: Context, parameters: WorkerParameters) :
        this(context, parameters, UpdateClient.UPDATES_AVAILABLE)

    override fun doWork(): Result {
        if (!updatesAvailable) return Result.success()
        if (!UpdateAvailability.backgroundChecksEnabled(applicationContext)) return Result.success()
        if (BackgroundUpdatePolicy.connectionBusy(
                CarPlayBackgroundSession.hasSession(),
                CarPlayBackgroundSession.active,
            )) {
            return retryOrGiveUp("session busy")
        }
        val now = System.currentTimeMillis()
        val installedVersion = applicationContext.packageManager
            .getPackageInfo(applicationContext.packageName, 0).versionName
        // A dev build with no parsable version would otherwise show a permanent banner.
        if (installedVersion == null || UpdateVersion.parse(installedVersion) == null) return Result.success()
        var release = UpdateAvailability.available(applicationContext, installedVersion)
        val checkDue = UpdateAvailability.shouldCheck(applicationContext, now)
        // A download that failed earlier is tried again even when the next check is hours away.
        if (!checkDue && !downloadDue(release)) return Result.success()
        val connectivity = applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return Result.success()
        val network = runCatching { internet(connectivity) }
            .onFailure { Log.i(TAG, "network lookup failed", it) }
            .getOrNull() ?: return retryOrGiveUp("no validated network")
        if (checkDue) {
            try {
                release = lookup(installedVersion, network)
                if (release == null) UpdateAvailability.clear(applicationContext)
                else UpdateAvailability.save(applicationContext, release)
                UpdateAvailability.recordAttempt(applicationContext, now)
                UpdateAvailability.recordResult(applicationContext, now, if (release == null) "up to date" else "found ${release.tagName}")
            } catch (failure: Exception) {
                Log.i(TAG, "background update check failed", failure)
                return retryOrGiveUp("fetch failed: ${failure.javaClass.simpleName}")
            }
        }
        val wanted = release
        if (wanted == null) {
            // Nothing newer than the installed app is left, so an older download is of no use.
            ReadyUpdate.discard(applicationContext)
            return Result.success()
        }
        return if (downloadDue(wanted)) download(wanted, network) else Result.success()
    }

    private fun downloadDue(release: UpdateRelease?): Boolean = BackgroundUpdatePolicy.downloadDue(
        enabled = UpdateAvailability.autoDownloadEnabled(applicationContext) &&
            (release == null || ReadyUpdate.handledByDriver != release.tagName),
        release = release,
        ready = release?.let { ReadyUpdate.findIntact(applicationContext, it) },
        rejected = release != null && UpdateAvailability.rejected(applicationContext, release),
    )

    private fun download(release: UpdateRelease, network: Network): Result = try {
        fetch(release, network)
        UpdateAvailability.recordResult(applicationContext, System.currentTimeMillis(), "ready ${release.tagName}")
        Result.success()
    } catch (refused: UpdateRejectedException) {
        Log.w(TAG, "background update refused", refused)
        UpdateAvailability.recordRejected(applicationContext, release)
        UpdateAvailability.recordResult(applicationContext, System.currentTimeMillis(), "refused ${release.tagName}")
        Result.success()
    } catch (failure: Exception) {
        Log.i(TAG, "background update download failed", failure)
        // A file that is wrong twice is wrong on the server; more tries only use up mobile data.
        if (failure is UpdateDamagedException && runAttemptCount > 0) giveUp("download damaged")
        else retryOrGiveUp("download failed: ${failure.javaClass.simpleName}")
    }

    private fun retryOrGiveUp(reason: String): Result =
        if (runAttemptCount < MAX_ATTEMPTS) giveUp(reason).let { Result.retry() } else giveUp(reason)

    private fun giveUp(reason: String): Result {
        UpdateAvailability.recordResult(applicationContext, System.currentTimeMillis(), "$reason (attempt ${runAttemptCount + 1})")
        return Result.success()
    }

    private companion object {
        const val TAG = "DiPlay-Update"
        const val MAX_ATTEMPTS = 5
    }
}

internal object BackgroundUpdateScheduler {
    internal const val PERIODIC_WORK = "diplay-periodic-update-check"
    internal const val OPEN_WORK = "diplay-open-update-check"

    fun schedule(
        context: Context,
        updatesAvailable: Boolean = UpdateClient.UPDATES_AVAILABLE,
        workManager: (Context) -> WorkManager = { WorkManager.getInstance(it.applicationContext) },
    ) {
        val manager = workManager(context)
        if (!updatesAvailable) {
            // Cancel any work previously enqueued by an upstream or earlier build.
            manager.cancelUniqueWork(PERIODIC_WORK)
            manager.cancelUniqueWork(OPEN_WORK)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val periodic = PeriodicWorkRequestBuilder<BackgroundUpdateWorker>(6, TimeUnit.HOURS, 1, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setInitialDelay(10, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
            .build()
        // UPDATE, so an app that was scheduled with a longer interval takes this one.
        manager.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, periodic)

        val afterOpen = OneTimeWorkRequestBuilder<BackgroundUpdateWorker>()
            .setConstraints(constraints)
            .setInitialDelay(2, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
            .build()
        manager.enqueueUniqueWork(OPEN_WORK, ExistingWorkPolicy.KEEP, afterOpen)
    }
}
