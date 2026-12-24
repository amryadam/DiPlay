package com.shilapi.xcertplay.update

import com.shilapi.xcertplay.host.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection

/** The server answered, but not with the file. Asking again at once changes nothing. */
internal class DownloadRefusedException(message: String) : IOException(message)

internal object UpdateClient {
    /**
     * Whether in-app update checks, background scheduling, downloads, and update UI are active.
     *
     * Only a build that names its own repository has them: upstream releases are signed with a different
     * key and do not include the Monjaro changes. See DIPLAY_UPDATE_REPOSITORY in common/build.gradle.kts.
     */
    internal val UPDATES_AVAILABLE: Boolean = BuildConfig.UPDATE_REPOSITORY.isNotEmpty()
    internal val RELEASES_URL: String =
        "https://api.github.com/repos/${BuildConfig.UPDATE_REPOSITORY}/releases?per_page=3"
    private const val CONNECT_TIMEOUT_MILLIS = 10_000
    private const val READ_TIMEOUT_MILLIS = 30_000
    // Far above the release APKs (under 20 MB at v0.2.21). It stops a body that never ends.
    internal const val MAXIMUM_DOWNLOAD_BYTES = 64L * 1024 * 1024
    private const val MAXIMUM_TEXT_BYTES = 4 * 1024 * 1024
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416
    private const val BUFFER_BYTES = 64 * 1024
    /** Tries in a row that brought no new bytes before a download gives up. */
    private const val MAXIMUM_STALLS = 3
    internal const val RESUME_PAUSE_MILLIS = 3_000L

    internal fun fetchText(
        url: String,
        accept: String?,
        userAgent: String,
        openConnection: (URL) -> URLConnection = { it.openConnection() },
        updatesAvailable: Boolean = UPDATES_AVAILABLE,
    ): String {
        if (!updatesAvailable) throw IOException("In-app updates are disabled in this build")
        val connection = openConnection(URL(url)) as? HttpURLConnection
            ?: throw IOException("Request to $url did not open an HTTP connection")
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.useCaches = false
            accept?.let { connection.setRequestProperty("Accept", it) }
            connection.setRequestProperty("User-Agent", userAgent)
            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { readUtf8Limited(url, it) }.orEmpty()
            if (statusCode !in 200..299) throw IOException("Request to $url failed: $statusCode")
            return body
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Like [download], but continues after a dropped connection as long as each try brings more of the file.
     *
     * It also continues a [destination] left by an earlier call, and leaves one behind when it gives up.
     * The caller must check the finished file: nothing here proves that both parts belong together.
     */
    internal fun downloadResuming(
        url: String,
        destination: File,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        updatesAvailable: Boolean = UPDATES_AVAILABLE,
        pauseMillis: Long = RESUME_PAUSE_MILLIS,
        onProgress: (Long, Long?) -> Unit,
    ) {
        var most = destination.length()
        var stalls = 0
        while (true) {
            try {
                return download(url, destination, openConnection, updatesAvailable, resume = true, onProgress)
            } catch (refused: DownloadRefusedException) {
                throw refused
            } catch (dropped: IOException) {
                if (!updatesAvailable) throw dropped
                if (destination.length() > most) stalls = 0 else stalls++
                if (stalls >= MAXIMUM_STALLS) throw dropped
                most = maxOf(most, destination.length())
                Thread.sleep(pauseMillis)
            }
        }
    }

    internal fun download(
        url: String,
        destination: File,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        updatesAvailable: Boolean = UPDATES_AVAILABLE,
        resume: Boolean = false,
        onProgress: (Long, Long?) -> Unit,
    ) {
        if (!updatesAvailable) throw IOException("In-app updates are disabled in this build")
        destination.parentFile?.mkdirs()
        val connection = openConnection(URL(url))
        try {
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.useCaches = false
            val present = if (resume) destination.length() else 0L
            if (present > 0) connection.setRequestProperty("Range", "bytes=$present-")
            val statusCode = connection.responseCode
            if (present > 0 && statusCode == HTTP_RANGE_NOT_SATISFIABLE) {
                destination.delete()
                throw IOException("Nothing is left to continue at $url")
            }
            if (statusCode !in 200..299) throw DownloadRefusedException("Download from $url failed: $statusCode")
            // A server that cannot continue sends the whole file again.
            val continued = statusCode == HttpURLConnection.HTTP_PARTIAL
            if (continued && connection.getHeaderField("Content-Range")?.startsWith("bytes $present-") != true) {
                destination.delete()
                throw IOException("Download from $url continued at the wrong place")
            }
            var written = if (continued) present else 0L
            val total = connection.contentLengthLong.takeIf { it > 0 }?.plus(written)
            if (total != null && total > MAXIMUM_DOWNLOAD_BYTES) tooLarge(url, destination)
            connection.inputStream.use { input ->
                FileOutputStream(destination, continued).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (written > MAXIMUM_DOWNLOAD_BYTES) tooLarge(url, destination)
                        onProgress(written, total)
                    }
                }
            }
            if (total != null && written != total) throw IOException("Incomplete download from $url")
        } catch (failure: Throwable) {
            if (!resume) destination.delete()
            throw failure
        } finally {
            connection.disconnect()
        }
    }

    private fun tooLarge(url: String, destination: File): Nothing {
        destination.delete()
        throw DownloadRefusedException("Download from $url is too large")
    }

    private fun readUtf8Limited(url: String, stream: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAXIMUM_TEXT_BYTES) throw IOException("Response from $url is too large")
            output.write(buffer, 0, read)
        }
        return output.toString("UTF-8")
    }
}
