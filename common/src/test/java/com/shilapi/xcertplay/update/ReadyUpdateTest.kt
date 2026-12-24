package com.shilapi.xcertplay.update

import android.content.Context
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReadyUpdateTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val apk = ByteArray(100 * 1024) { (it % 251).toByte() }
    private val downloads = AtomicInteger()
    private var hash = UpdateChecksums.sha256Hex(apk.inputStream())
    private var announcedBytes = apk.size.toLong()
    private lateinit var server: HttpServer

    @Before fun serve() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/apk") { exchange ->
            downloads.incrementAndGet()
            exchange.sendResponseHeaders(200, announcedBytes)
            // Closing before every announced byte was sent is a dropped connection.
            runCatching { exchange.responseBody.use { it.write(apk) } }
            exchange.close()
        }
        server.createContext("/sums") { exchange ->
            val text = listOf("1", "2").joinToString("") { "$hash  DiPlay-$it.apk\n" }.toByteArray()
            exchange.sendResponseHeaders(200, text.size.toLong())
            exchange.responseBody.use { it.write(text) }
        }
        server.start()
    }

    @After fun stop() {
        server.stop(0)
        ReadyUpdate.discard(context)
    }

    private fun release(build: Int): UpdateRelease {
        val root = "http://${server.address.hostString}:${server.address.port}"
        return UpdateRelease("v0.2.23-monjaro.$build", "DiPlay-$build.apk", "$root/apk", "$root/sums")
    }

    private fun fetch(release: UpdateRelease, problem: String? = null): File = ReadyUpdate.fetch(
        context, release, { it.openConnection() as HttpURLConnection }, updatesAvailable = true, check = { problem })

    private fun assertNothingLeft(release: UpdateRelease) {
        assertNull(ReadyUpdate.find(context, release))
        assertTrue(File(context.cacheDir, "update/ready").walk().none { it.isFile })
    }

    @Test fun aVerifiedDownloadIsFound() {
        val file = fetch(release(1))

        assertArrayEquals(apk, file.readBytes())
        assertEquals(file, ReadyUpdate.find(context, release(1)))
        assertNull(ReadyUpdate.find(context, release(2)))
    }

    @Test fun aWrongChecksumLeavesNothingBehind() {
        hash = "0".repeat(64)
        assertThrows(IOException::class.java) { fetch(release(1)) }
        assertNothingLeft(release(1))
    }

    @Test fun aRefusedAppLeavesNothingBehind() {
        assertThrows(UpdateRejectedException::class.java) { fetch(release(1), problem = "signed with a different key") }
        assertNothingLeft(release(1))
    }

    @Test fun aBrokenConnectionLeavesNothingBehind() {
        announcedBytes = apk.size + 1000L
        assertThrows(IOException::class.java) { fetch(release(1)) }
        assertNothingLeft(release(1))

        announcedBytes = apk.size.toLong()
        assertTrue(fetch(release(1)).isFile)
    }

    @Test fun aFailedNewerDownloadKeepsTheOlderFile() {
        val older = fetch(release(1))
        assertThrows(IOException::class.java) { fetch(release(2), problem = "a different app") }
        assertTrue(older.isFile)
    }

    @Test fun aSecondFetchOfTheSameReleaseDownloadsNothing() {
        fetch(release(1))
        fetch(release(1))
        assertEquals(1, downloads.get())
    }

    @Test fun aNewerReleaseReplacesTheOlderFile() {
        val older = fetch(release(1))
        fetch(release(2))

        assertFalse(older.exists())
        assertNotNull(ReadyUpdate.find(context, release(2)))
    }

    @Test fun aFileDamagedByAPowerCutIsDownloadedAgain() {
        val file = fetch(release(1))
        file.writeBytes(ByteArray(0))

        assertEquals(false, ReadyUpdate.matchesChecksum(file))
        assertNull(ReadyUpdate.findIntact(context, release(1)))
        assertArrayEquals(apk, fetch(release(1)).readBytes())
        assertEquals(2, downloads.get())
    }

    @Test fun twoChecksAtTheSameTimeDownloadOnce() {
        val files = java.util.Collections.synchronizedList(mutableListOf<File>())
        val checks = List(2) { Thread { files += fetch(release(1)) }.apply { start() } }
        checks.forEach { it.join(10_000) }

        assertEquals(2, files.size)
        assertEquals(1, downloads.get())
    }

    @Test fun aClearedCacheIsNotFound() {
        fetch(release(1))
        context.cacheDir.deleteRecursively()
        assertNull(ReadyUpdate.find(context, release(1)))
    }
}
