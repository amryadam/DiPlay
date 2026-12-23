package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.adb.FakeAdbd
import com.shilapi.xcertplay.adb.LocalAdb
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyPairGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarHotspotRootReadTest {
    private val key by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }

    private fun softap(
        version: Int,
        ssid: String,
        keyManagement: Int,
        passphrase: String?,
        hidden: Boolean = false,
        truncateBytes: Int = 0,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(version)
            out.writeUTF(ssid)
            if (version >= 2) {
                out.writeInt(1)
                out.writeInt(149)
            }
            if (version >= 3) out.writeBoolean(hidden)
            out.writeInt(keyManagement)
            if (passphrase != null) out.writeUTF(passphrase)
        }
        val all = bytes.toByteArray()
        return if (truncateBytes == 0) all else all.copyOf((all.size - truncateBytes).coerceAtLeast(0))
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun readParsed(bytes: ByteArray): CarHotspotSavedCredentials =
        (CarHotspotRootRead.parse(bytes) as CarHotspotRootRead.Parsed.Read).credentials

    @Test
    fun parsesVersionsOneThroughThreeOpenAndWpa2() {
        assertEquals(
            CarHotspotSavedCredentials("CarV1Open", "", ManualHotspotSecurity.OPEN),
            readParsed(softap(1, "CarV1Open", 0, null)),
        )
        assertEquals(
            CarHotspotSavedCredentials("CarV1Wpa2", "12345678", ManualHotspotSecurity.WPA2),
            readParsed(softap(1, "CarV1Wpa2", 4, "12345678")),
        )
        assertEquals(
            CarHotspotSavedCredentials("CarV2Open", "", ManualHotspotSecurity.OPEN),
            readParsed(softap(2, "CarV2Open", 0, null)),
        )
        assertEquals(
            CarHotspotSavedCredentials("CarV2Wpa2", "87654321", ManualHotspotSecurity.WPA2),
            readParsed(softap(2, "CarV2Wpa2", 4, "87654321")),
        )
        assertEquals(
            CarHotspotSavedCredentials("MonjaroOpen", "", ManualHotspotSecurity.OPEN),
            readParsed(softap(3, "MonjaroOpen", 0, null, hidden = true)),
        )
        assertEquals(
            CarHotspotSavedCredentials("Monjaro", "12345678", ManualHotspotSecurity.WPA2),
            readParsed(softap(3, "Monjaro", 4, "12345678", hidden = false)),
        )
        assertEquals(
            ManualHotspotSecurity.WPA3,
            readParsed(softap(3, "Monjaro3", 8, "abcdefgh")).security,
        )
        assertEquals("Машина ✓", readParsed(softap(3, "Машина ✓", 4, "12345678")).ssid)
    }

    @Test
    fun rejectsTruncatedDamagedAndOversizedFiles() {
        val full = softap(3, "Monjaro", 4, "12345678")
        for (size in 1 until full.size) {
            val parsed = CarHotspotRootRead.parse(full.copyOf(size))
            assertTrue("expected failure for truncated size $size", parsed is CarHotspotRootRead.Parsed.Failed)
        }
        assertEquals(CarHotspotRootRead.Parsed.Failed("softap.conf is empty"), CarHotspotRootRead.parse(ByteArray(0)))
        assertEquals(
            CarHotspotRootRead.Parsed.Failed("softap.conf too large"),
            CarHotspotRootRead.parse(ByteArray(CarHotspotRootRead.MAX_FILE_BYTES + 1)),
        )

        // Claimed UTF length exceeds remaining payload bytes.
        val bogusLength = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeInt(3)
                out.writeShort(0xffff)
                out.writeByte(0x41)
            }
        }.toByteArray()
        assertEquals(
            CarHotspotRootRead.Parsed.Failed("softap.conf ends early"),
            CarHotspotRootRead.parse(bogusLength),
        )

        assertEquals(
            CarHotspotRootRead.Parsed.Failed("softap.conf version 7 not understood"),
            CarHotspotRootRead.parse(softap(7, "Secret", 4, "12345678")),
        )
        // An unknown security type still needs its key.
        assertEquals(
            CarHotspotRootRead.Parsed.Failed("a secured hotspot without a key"),
            CarHotspotRootRead.parse(softap(3, "Secret", 2, "")),
        )
        assertEquals(
            CarHotspotRootRead.Parsed.Failed("the car saved no hotspot name"),
            CarHotspotRootRead.parse(softap(3, " ", 4, "12345678")),
        )
        assertEquals(
            CarHotspotRootRead.Parsed.Failed("a secured hotspot without a key"),
            CarHotspotRootRead.parse(softap(3, "Secret", 4, "")),
        )
    }

    @Test
    fun rejectsOddLengthHexAndParsesXxdAndOdReplies() {
        assertEquals(
            CarHotspotRootRead.Parsed.Failed("softap.conf damaged (odd hex)"),
            CarHotspotRootRead.parseHex("000000010"),
        )
        assertEquals(
            "error: softap.conf damaged (odd hex)",
            CarHotspotRootRead.parseReply("DIPLAY_SOFTAP_BEGIN\nvia=su\nabc\nDIPLAY_SOFTAP_END").problem,
        )

        val file = softap(3, "Monjaro", 4, "12345678")
        val xxd = hex(file).chunked(60).joinToString("\n")
        val od = hex(file).chunked(2).chunked(16).joinToString("\n") { " " + it.joinToString(" ") }
        for (body in listOf(xxd, od)) {
            val outcome = CarHotspotRootRead.parseReply("DIPLAY_SOFTAP_BEGIN\nvia=su\n$body\nDIPLAY_SOFTAP_END\n")
            assertEquals(CarHotspotSavedCredentials("Monjaro", "12345678", ManualHotspotSecurity.WPA2), outcome.credentials)
            assertEquals("su", outcome.via)
            assertNull(outcome.problem)
        }
        val direct = CarHotspotRootRead.parseHex(xxd)
        assertEquals(
            CarHotspotRootRead.Parsed.Read(CarHotspotSavedCredentials("Monjaro", "12345678", ManualHotspotSecurity.WPA2)),
            direct,
        )
    }

    @Test
    fun shellErrorsAndCommandMatchExpectedContract() {
        fun problem(body: String) =
            CarHotspotRootRead.parseReply("DIPLAY_SOFTAP_BEGIN\n$body\nDIPLAY_SOFTAP_END").problem
        assertEquals("refused: no root (su not found)", problem("via=none"))
        assertEquals("refused: no root (su refused)", problem("via=su"))
        assertEquals("error: softap.conf not found", problem("via=su\nnofile"))
        assertEquals("error: no xxd or od to read softap.conf", problem("via=root\nnodump"))
        assertEquals("error: no reply from the shell", CarHotspotRootRead.parseReply(null).problem)

        val command = CarHotspotRootRead.command()
        assertTrue(command.contains("su 0 sh -c"))
        assertTrue(command.contains("xxd -p /data/misc/wifi/softap.conf"))
        assertFalse(command.contains(">/data") || command.contains("> /data") || command.contains("rm "))
    }

    @Test
    fun supportedOnlyOnAndroid8To10() {
        assertFalse(CarHotspotRootRead.supported(25))
        assertTrue(CarHotspotRootRead.supported(26))
        assertTrue(CarHotspotRootRead.supported(28))
        assertTrue(CarHotspotRootRead.supported(29))
        assertFalse(CarHotspotRootRead.supported(30))
    }

    @Test
    fun rootReadNeverPromptsForAdbApprovalAndReadsWhenAlreadyApproved() {
        val unapproved = FakeAdbd(key, knowsKey = false, approves = true)
        val refused = CarHotspotRootRead.readWithAdb(LocalAdb(key, port = unapproved.port))
        assertFalse(unapproved.offeredKey)
        assertNull(refused.credentials)
        assertEquals(LocalAdb.Access.NOT_APPROVED, refused.access)

        val payload = "DIPLAY_SOFTAP_BEGIN\nvia=su\n${hex(softap(3, "Monjaro", 4, "12345678"))}\nDIPLAY_SOFTAP_END\n"
        val approved = FakeAdbd(key, knowsKey = true, output = payload)
        val outcome = CarHotspotRootRead.readWithAdb(LocalAdb(key, port = approved.port))
        assertEquals(CarHotspotSavedCredentials("Monjaro", "12345678", ManualHotspotSecurity.WPA2), outcome.credentials)
        assertEquals("su", outcome.via)
    }

    @Test
    fun configReadFallsBackToRootOnlyOnMonjaroAndNeverLogsPassword() {
        val context = RuntimeEnvironment.getApplication()
        assertFalse(CarHotspotConfigRead.readSupported(sdk = 28, monjaro = false))
        assertTrue(CarHotspotConfigRead.readSupported(sdk = 28, monjaro = true))
        assertTrue(CarHotspotConfigRead.readSupported(sdk = 30, monjaro = false))

        var rootCalled = false
        val logs = mutableListOf<String>()
        val nonMonjaro = CarHotspotConfigRead.read(context, sdk = 28, mayAsk = true, monjaro = false, log = logs::add) {
            rootCalled = true
            CarHotspotRootRead.Outcome()
        }
        assertFalse(rootCalled)
        assertEquals(CarHotspotConfigRead.Reason.UNSUPPORTED_SDK, nonMonjaro.reason)

        val creds = CarHotspotSavedCredentials("Monjaro-AP", "super-secret-pass", ManualHotspotSecurity.WPA2)
        logs.clear()
        val monjaroSuccess = CarHotspotConfigRead.read(context, sdk = 28, mayAsk = true, monjaro = true, log = logs::add) {
            rootCalled = true
            CarHotspotRootRead.Outcome(credentials = creds, via = "su")
        }
        assertTrue(rootCalled)
        assertEquals(creds, monjaroSuccess.credentials)
        assertNull(monjaroSuccess.reason)
        assertTrue(logs.none { "super-secret-pass" in it })

        val monjaroNoAdb = CarHotspotConfigRead.read(context, sdk = 28, mayAsk = true, monjaro = true, log = logs::add) {
            CarHotspotRootRead.Outcome(problem = "refused: ADB NOT_APPROVED", access = LocalAdb.Access.NOT_APPROVED)
        }
        assertEquals(CarHotspotConfigRead.Reason.ADB_UNAVAILABLE, monjaroNoAdb.reason)
        assertEquals(LocalAdb.Access.NOT_APPROVED, monjaroNoAdb.access)

        val monjaroNoRoot = CarHotspotConfigRead.read(context, sdk = 28, mayAsk = true, monjaro = true, log = logs::add) {
            CarHotspotRootRead.Outcome(problem = "refused: no root (su refused)", via = "su")
        }
        assertEquals(CarHotspotConfigRead.Reason.UNAVAILABLE, monjaroNoRoot.reason)
    }

    @Test
    fun aVendorsOwnSecurityTypeWithAKeyReadsAsWpa2() {
        for (type in listOf(1, 2, 4, 6, 9, -1)) {
            assertEquals(
                CarHotspotRootRead.Parsed.Read(
                    CarHotspotSavedCredentials("Monjaro", "12345678", ManualHotspotSecurity.WPA2)),
                CarHotspotRootRead.parse(softap(3, "Monjaro", type, "12345678")),
            )
        }
        assertEquals(
            CarHotspotRootRead.Parsed.Read(
                CarHotspotSavedCredentials("Monjaro", "12345678", ManualHotspotSecurity.WPA3)),
            CarHotspotRootRead.parse(softap(3, "Monjaro", 8, "12345678")),
        )
    }
}
