package com.shilapi.xcertplay.update

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The download arrived whole, but Android would refuse to install it. Downloading it again changes nothing. */
internal class UpdateRejectedException(reason: String) : IOException("Update refused: $reason")

/** The download arrived whole, but is not the file the release describes. */
internal class UpdateDamagedException(name: String) : IOException("Checksum mismatch for $name")

/**
 * The update that was downloaded in the background and waits for the driver to install it.
 *
 * It is kept in the cache, so Android may delete it when storage runs low; it is then downloaded again.
 * A file reaches its final place only after every check passed, so a file that is there can be installed.
 */
internal object ReadyUpdate {
    private const val PARTIAL = "partial-"
    private const val BROKEN = "broken-"
    /** With less than this left, a broken download is deleted: it may be what filled the storage. */
    private const val MINIMUM_FREE_BYTES = 32L * 1024 * 1024
    private val UNSAFE = Regex("[^A-Za-z0-9._-]")

    /**
     * The release the driver is downloading or has downloaded in About, which keeps its own file. The
     * background check then leaves it alone instead of downloading the same file twice.
     */
    @Volatile internal var handledByDriver: String? = null

    private fun root(context: Context) = File(context.cacheDir, "update/ready")
    private fun directory(context: Context, release: UpdateRelease, prefix: String = "release-") =
        File(root(context), prefix + UNSAFE.replace(release.tagName, "_"))

    fun find(context: Context, release: UpdateRelease): File? =
        File(directory(context, release), release.apkName).takeIf { it.isFile }

    /**
     * Whether [apk] still matches the checksums saved beside it, or null when there are none. Reads the
     * whole file. A car can cut the power at any moment, so a finished download may still be damaged.
     */
    fun matchesChecksum(apk: File): Boolean? {
        val checksums = File(apk.parentFile, UpdateCatalog.CHECKSUMS_FILE)
        if (!checksums.isFile) return null
        return UpdateChecksums.matches(
            UpdateChecksums.parse(checksums.readText()), apk.name, UpdateChecksums.sha256Hex(apk))
    }

    /** Like [find], but deletes a file that is damaged, so that it is downloaded again. */
    @Synchronized
    fun findIntact(context: Context, release: UpdateRelease): File? {
        val apk = find(context, release) ?: return null
        if (matchesChecksum(apk) == true) return apk
        directory(context, release).deleteRecursively()
        return null
    }

    /**
     * Two checks can run at once, so only one downloads at a time and the second finds the first one's file.
     *
     * A download that broke off stays, unfinished, and the next call for the same release continues it.
     */
    @Synchronized
    fun fetch(
        context: Context,
        release: UpdateRelease,
        openConnection: (URL) -> HttpURLConnection,
        updatesAvailable: Boolean = UpdateClient.UPDATES_AVAILABLE,
        pauseMillis: Long = UpdateClient.RESUME_PAUSE_MILLIS,
        freeBytes: () -> Long = { context.cacheDir.usableSpace },
        check: (File) -> String? = { UpdateApkCheck.problem(context, it) },
    ): File {
        findIntact(context, release)?.let { return it }
        val partial = directory(context, release, PARTIAL)
        root(context).listFiles()?.filter { it.name.startsWith(PARTIAL) && it != partial }?.forEach { it.deleteRecursively() }
        try {
            val checksums = File(partial, UpdateCatalog.CHECKSUMS_FILE)
            UpdateClient.download(release.checksumsUrl, checksums, openConnection, updatesAvailable) { _, _ -> }
            val apk = File(partial, release.apkName)
            val load = { UpdateClient.downloadResuming(release.apkUrl, apk, openConnection, updatesAvailable, pauseMillis) { _, _ -> } }
            val continued = apk.length() > 0
            // The power may have been cut between the last byte and the rename.
            if (!continued || matchesChecksum(apk) != true) load()
            if (continued && matchesChecksum(apk) != true) {
                // The part from the earlier call was damaged, for example by a power cut.
                apk.delete()
                load()
            }
            if (matchesChecksum(apk) != true) throw UpdateDamagedException(release.apkName)
            check(apk)?.let { throw UpdateRejectedException(it) }
            // Written to storage before the rename, so a power cut does not leave a finished name on lost data.
            listOf(checksums, apk).forEach { file -> FileOutputStream(file, true).use { it.fd.sync() } }
            val destination = directory(context, release)
            root(context).listFiles()?.filter { it != partial }?.forEach { it.deleteRecursively() }
            if (!partial.renameTo(destination)) throw IOException("Update storage is unavailable")
            return File(destination, release.apkName)
        } catch (failure: Throwable) {
            if (!worthKeeping(failure) || freeBytes() < MINIMUM_FREE_BYTES) partial.deleteRecursively()
            throw failure
        }
    }

    private fun worthKeeping(failure: Throwable) =
        failure !is UpdateDamagedException && failure !is UpdateRejectedException && failure !is DownloadRefusedException

    private fun broken(context: Context, release: UpdateRelease) =
        File(context.cacheDir, "update/" + BROKEN + UNSAFE.replace(release.tagName, "_"))

    /**
     * Gives [directory], which must not exist yet, the unfinished file of an earlier download from About.
     * The move makes sure that two downloads never write to the same file.
     */
    fun takeOverBroken(context: Context, release: UpdateRelease, directory: File) {
        val broken = broken(context, release)
        broken.parentFile?.listFiles()?.filter { it.name.startsWith(BROKEN) && it != broken }?.forEach { it.deleteRecursively() }
        broken.renameTo(directory)
    }

    /** Keeps the unfinished file in [directory] for [takeOverBroken], or deletes it when it is of no use. */
    fun keepBroken(context: Context, release: UpdateRelease, directory: File, failure: Throwable? = null) {
        val useful = (failure == null || worthKeeping(failure)) && File(directory, release.apkName).length() > 0 &&
            context.cacheDir.usableSpace >= MINIMUM_FREE_BYTES
        if (!useful || !directory.renameTo(broken(context, release))) directory.deleteRecursively()
    }

    fun discard(context: Context) {
        root(context).deleteRecursively()
    }
}
