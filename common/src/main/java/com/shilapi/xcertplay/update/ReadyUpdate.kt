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
    private const val PARTIAL = "partial"
    private val UNSAFE = Regex("[^A-Za-z0-9._-]")

    /**
     * The release the driver is downloading or has downloaded in About, which keeps its own file. The
     * background check then leaves it alone instead of downloading the same file twice.
     */
    @Volatile internal var handledByDriver: String? = null

    private fun root(context: Context) = File(context.cacheDir, "update/ready")
    private fun directory(context: Context, release: UpdateRelease) =
        File(root(context), "release-" + UNSAFE.replace(release.tagName, "_"))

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

    /** Two checks can run at once, so only one downloads at a time and the second finds the first one's file. */
    @Synchronized
    fun fetch(
        context: Context,
        release: UpdateRelease,
        openConnection: (URL) -> HttpURLConnection,
        updatesAvailable: Boolean = UpdateClient.UPDATES_AVAILABLE,
        check: (File) -> String? = { UpdateApkCheck.problem(context, it) },
    ): File {
        findIntact(context, release)?.let { return it }
        val partial = File(root(context), PARTIAL)
        partial.deleteRecursively()
        try {
            val checksums = File(partial, UpdateCatalog.CHECKSUMS_FILE)
            UpdateClient.download(release.checksumsUrl, checksums, openConnection, updatesAvailable) { _, _ -> }
            val apk = File(partial, release.apkName)
            UpdateClient.download(release.apkUrl, apk, openConnection, updatesAvailable) { _, _ -> }
            if (matchesChecksum(apk) != true) throw UpdateDamagedException(release.apkName)
            check(apk)?.let { throw UpdateRejectedException(it) }
            // Written to storage before the rename, so a power cut does not leave a finished name on lost data.
            listOf(checksums, apk).forEach { file -> FileOutputStream(file, true).use { it.fd.sync() } }
            val destination = directory(context, release)
            root(context).listFiles()?.filter { it != partial }?.forEach { it.deleteRecursively() }
            if (!partial.renameTo(destination)) throw IOException("Update storage is unavailable")
            return File(destination, release.apkName)
        } finally {
            partial.deleteRecursively()
        }
    }

    fun discard(context: Context) {
        root(context).deleteRecursively()
    }
}
