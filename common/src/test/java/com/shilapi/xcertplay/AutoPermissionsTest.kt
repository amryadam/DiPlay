package com.shilapi.xcertplay

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Process
import com.shilapi.xcertplay.adb.LocalAdb
import java.io.DataInputStream
import java.io.InputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, shadows = [CarHotspotAdbGrantTest.WritePermission::class])
class AutoPermissionsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    @Before
    fun setUp() {
        context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("diplay", Context.MODE_PRIVATE).edit().clear().commit()
        setAllGranted(false)
        resetBuild()
    }

    @After
    fun tearDown() {
        ShadowVpnService.setPrepareResult(null)
        resetBuild()
    }

    private fun resetBuild() {
        ShadowBuild.setProduct("robolectric")
        ShadowBuild.setDevice("robolectric")
        ShadowBuild.setModel("robolectric")
    }

    private fun setAllGranted(granted: Boolean) {
        ShadowSettings.setCanDrawOverlays(granted)
        CarHotspotAdbGrantTest.WritePermission.allowed = granted
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            if (granted) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED,
        )
        ShadowVpnService.setPrepareResult(if (granted) null else Intent("test.VPN_CONSENT"))
    }

    @Test
    fun missingOpsListsOnlyUnmetPermissionsAndFormatsAppOpsCommand() {
        assertEquals(
            listOf("SYSTEM_ALERT_WINDOW", "WRITE_SETTINGS", "GET_USAGE_STATS", "ACTIVATE_VPN"),
            AutoPermissions.missingOps(
                overlayGranted = false,
                writeSettingsGranted = false,
                usageGranted = false,
                vpnGranted = false,
            ),
        )
        assertEquals(
            listOf("WRITE_SETTINGS", "ACTIVATE_VPN"),
            AutoPermissions.missingOps(
                overlayGranted = true,
                writeSettingsGranted = false,
                usageGranted = true,
                vpnGranted = false,
            ),
        )
        assertTrue(
            AutoPermissions.missingOps(
                overlayGranted = true,
                writeSettingsGranted = true,
                usageGranted = true,
                vpnGranted = true,
            ).isEmpty(),
        )
        assertEquals(
            "appops set com.example.app ACTIVATE_VPN allow",
            AutoPermissions.grantCommand("com.example.app", "ACTIVATE_VPN"),
        )
    }

    @Test
    fun skippedOffMonjaroOrDuringSessionOrWhenNothingMissing() {
        var adbCreated = false
        assertFalse(AutoPermissions.run(context, hasSession = false, monjaro = false) {
            adbCreated = true
            error("should not connect off Monjaro")
        })
        assertFalse(AutoPermissions.run(context, hasSession = true, monjaro = true) {
            adbCreated = true
            error("should not connect during session")
        })
        setAllGranted(true)
        assertFalse(AutoPermissions.run(context, hasSession = false, monjaro = true) {
            adbCreated = true
            error("should not connect when nothing is missing")
        })
        assertFalse(adbCreated)
    }

    @Test
    fun unapprovedAdbIsNeverPrompted() {
        FakeAdbd(knownKey = false).use { server ->
            assertFalse(AutoPermissions.run(context, hasSession = false, monjaro = true) { server.client() })
            server.await()
            assertFalse(server.offeredKey)
            assertTrue(server.commands.isEmpty())
        }
    }

    @Test
    fun approvedAdbGrantsOnlyMissingOpsAndNeverEnablesClusterMap() {
        ShadowSettings.setCanDrawOverlays(true)
        val pkg = context.packageName
        FakeAdbd(knownKey = true, onCommand = { command ->
            if ("WRITE_SETTINGS" in command) CarHotspotAdbGrantTest.WritePermission.allowed = true
            if ("GET_USAGE_STATS" in command) {
                shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), pkg, AppOpsManager.MODE_ALLOWED,
                )
            }
            if ("ACTIVATE_VPN" in command) ShadowVpnService.setPrepareResult(null)
        }).use { server ->
            assertTrue(AutoPermissions.run(context, hasSession = false, monjaro = true) { server.client() })
            server.await()
            assertFalse(server.offeredKey)
            assertEquals(
                listOf(
                    "appops set $pkg WRITE_SETTINGS allow",
                    "appops set $pkg GET_USAGE_STATS allow",
                    "appops set $pkg ACTIVATE_VPN allow",
                ),
                server.commands,
            )
            assertTrue(AutoPermissions.missing(context).isEmpty())
            assertFalse(AirPlayPersistence.loadClusterMapEnabled(context))
        }
    }

    private inner class FakeAdbd(
        knownKey: Boolean = true,
        onCommand: (String) -> Unit = {},
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        val commands = CopyOnWriteArrayList<String>()
        @Volatile var offeredKey = false
        private val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                socket.soTimeout = 2_000
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                fun send(packet: AdbPacket) = output.write(packet.encode())
                AdbPacket.read(input)
                if (!knownKey) {
                    send(AdbPacket(AdbPacket.AUTH, AdbPacket.AUTH_TOKEN, 0, ByteArray(20)))
                    AdbPacket.read(input)
                    send(AdbPacket(AdbPacket.AUTH, AdbPacket.AUTH_TOKEN, 0, ByteArray(20)))
                    val offer = runCatching { AdbPacket.read(input) }.getOrNull() ?: return@use
                    offeredKey = offer.arg0 == AdbPacket.AUTH_PUBLIC_KEY
                    return@use
                }
                send(AdbPacket(AdbPacket.CNXN, AdbPacket.VERSION, AdbPacket.MAX_PAYLOAD, "device::\u0000".toByteArray()))
                while (true) {
                    val open = runCatching { AdbPacket.read(input) }.getOrNull() ?: return@use
                    val command = String(open.payload).removePrefix("shell:").trimEnd('\u0000')
                    commands += command
                    onCommand(command)
                    send(AdbPacket(AdbPacket.OKAY, 77, open.arg0, ByteArray(0)))
                    send(AdbPacket(AdbPacket.CLSE, 77, open.arg0, ByteArray(0)))
                    AdbPacket.read(input)
                }
            }
        }

        fun client() = LocalAdb(key, port = server.localPort)
        fun await() { worker.join(3_000); assertFalse("Fake adbd did not finish", worker.isAlive) }
        override fun close() { await(); server.close() }
    }

    private class AdbPacket(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray) {
        fun encode(): ByteArray = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size)
            .putInt(payload.sumOf { it.toInt() and 0xff }).putInt(command.inv()).put(payload).array()

        companion object {
            const val AUTH = 0x48545541
            const val CNXN = 0x4e584e43
            const val OKAY = 0x59414b4f
            const val CLSE = 0x45534c43
            const val AUTH_TOKEN = 1
            const val AUTH_PUBLIC_KEY = 3
            const val VERSION = 0x01000000
            const val MAX_PAYLOAD = 4096

            fun read(input: InputStream): AdbPacket {
                val data = DataInputStream(input)
                val header = ByteBuffer.wrap(ByteArray(24).also(data::readFully)).order(ByteOrder.LITTLE_ENDIAN)
                val command = header.int
                val arg0 = header.int
                val arg1 = header.int
                val payload = ByteArray(header.int).also(data::readFully)
                return AdbPacket(command, arg0, arg1, payload)
            }
        }
    }
}
