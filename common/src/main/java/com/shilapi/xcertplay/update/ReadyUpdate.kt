package com.shilapi.xcertplay.update

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The download arrived whole, but Android would refuse to install it. Downloading it again changes nothing. */
internal class UpdateRejectedException(reason: String) : IOException("Update refused: $reason")

/**
 * The update that was downloaded in the background and waits for the driver to install it.
 *
 * It is kept in the cache, so Android may delete it when storage runs low; it is then downloaded again.
 * A file reaches its final place only after every check passed, so a file that is there can be installed.
 */
internal object ReadyUpdate {
    private const val PARTIAL = "partial"
    private val UNSAFE = Regex("[^A-Za-z0-9._-]")

    private fun root(context: Context) = File(context.cacheDir, "update/ready")
    private fun directory(context: Context, release: UpdateRelease) =
        File(root(context), "release-" + UNSAFE.replace(release.tagName, "_"))

    fun find(context: Context, release: UpdateRelease): File? =
        File(directory(context, release), release.apkName).takeIf { it.isFile }

    /** Two checks can run at once, so only one downloads at a time and the second finds the first one's file. */
    @Synchronized
    fun fetch(
        context: Context,
        release: UpdateRelease,
        openConnection: (URL) -> HttpURLConnection,
        updatesAvailable: Boolean = UpdateClient.UPDATES_AVAILABLE,
        check: (File) -> String? = { UpdateApkCheck.problem(context, it) },
    ): File {
        find(context, release)?.let { return it }
        val partial = File(root(context), PARTIAL)
        partial.deleteRecursively()
        try {
            val checksums = File(partial, UpdateCatalog.CHECKSUMS_FILE)
            UpdateClient.download(release.checksumsUrl, checksums, openConnection, updatesAvailable) { _, _ -> }
            val apk = File(partial, release.apkName)
            UpdateClient.download(release.apkUrl, apk, openConnection, updatesAvailable) { _, _ -> }
            if (!UpdateChecksums.matches(
                    UpdateChecksums.parse(checksums.readText()), release.apkName, UpdateChecksums.sha256Hex(apk))) {
                throw IOException("Checksum mismatch for ${release.apkName}")
            }
            check(apk)?.let { throw UpdateRejectedException(it) }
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
