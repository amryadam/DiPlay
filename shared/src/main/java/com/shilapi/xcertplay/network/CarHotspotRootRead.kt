package com.shilapi.xcertplay.network

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.adb.AdbKeys
import com.shilapi.xcertplay.adb.LocalAdb
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Reads the car hotspot's saved name, passphrase and security on Android 8–10 from
 * `/data/misc/wifi/softap.conf` through the head unit's already-approved local adbd and root
 * (`su 0`). Android 8–10 exposes no shell command for these credentials, and the file belongs to
 * the system user. Never writes the file, never prompts for ADB approval, and never logs the name,
 * passphrase, or raw hex.
 *
 * Adapted from harms-danil/DiPlay-Monjaro, GPL-3.0.
 */
object CarHotspotRootRead {
    const val FILE = "/data/misc/wifi/softap.conf"
    internal const val MAX_FILE_BYTES = 4096
    private const val BEGIN = "DIPLAY_SOFTAP_BEGIN"
    private const val END = "DIPLAY_SOFTAP_END"
    private const val TIMEOUT_NANOS = 15_000_000_000L
    private val HEX_LINE = Regex("[0-9a-fA-F]+( +[0-9a-fA-F]+)*")

    /** WifiConfiguration.KeyMgmt values a hotspot uses. */
    private const val KEY_NONE = 0
    private const val KEY_WPA_PSK = 1
    private const val KEY_WPA2_PSK = 4
    private const val KEY_SAE = 8

    fun supported(sdk: Int = Build.VERSION.SDK_INT): Boolean =
        sdk in Build.VERSION_CODES.O..Build.VERSION_CODES.Q

    data class Outcome(
        val credentials: CarHotspotSavedCredentials? = null,
        /** Safe diagnostic text without SSID, passphrase, or raw hex. */
        val problem: String? = null,
        val access: LocalAdb.Access? = null,
        /** How the file was read: `root` (adbd runs as root) or `su`. */
        val via: String? = null,
    )

    /** Blocking read through already-approved local ADB; never prompts for ADB approval. */
    fun read(context: Context, sdk: Int = Build.VERSION.SDK_INT): Outcome {
        if (!supported(sdk)) return Outcome(problem = "refused: Android API $sdk (needs 26–29)")
        return readWithAdb(LocalAdb(AdbKeys.load(context)))
    }

    /** Uses and closes [adb]; always connects with `mayAsk = false`. */
    internal fun readWithAdb(adb: LocalAdb): Outcome {
        val outcome = AtomicReference<Outcome?>()
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        CarHotspotAdbFallback.bounded(deadline, { false }, abort = { adb.cancelPendingOperations() }) {
            adb.use {
                val access = if (System.nanoTime() >= deadline) null else adb.connect(mayAsk = false)
                if (access != LocalAdb.Access.READY) {
                    outcome.set(Outcome(problem = "refused: ADB ${access ?: "timed out"}", access = access))
                    false
                } else {
                    val timeout = ((deadline - System.nanoTime()) / 1_000_000L).coerceIn(1_000, 30_000).toInt()
                    outcome.set(readWithShell(adb::shell, timeout))
                    outcome.get()?.credentials != null
                }
            }
        }
        return outcome.get() ?: Outcome(problem = "error: the ADB read did not finish")
    }

    internal fun readWithShell(shell: (String, Int) -> String?, timeoutMillis: Int): Outcome =
        parseReply(shell(command(), timeoutMillis))

    /**
     * One shell call: directly as root when adbd already runs as uid 0, otherwise through `su 0`
     * (AOSP userdebug) and then `su -c`. `xxd -p` prints hex; toybox `od` is the fallback.
     */
    internal fun command(): String {
        val dump = "if [ -f $FILE ]; then xxd -p $FILE 2>/dev/null || od -An -v -tx1 $FILE 2>/dev/null || echo nodump; " +
            "else echo nofile; fi"
        return "echo $BEGIN; " +
            "if [ \"\$(id -u)\" = 0 ]; then echo via=root; sh -c '$dump'; " +
            "elif command -v su >/dev/null 2>&1; then echo via=su; " +
            "su 0 sh -c '$dump' 2>/dev/null || su -c '$dump' 2>/dev/null; " +
            "else echo via=none; fi; echo $END"
    }

    internal fun parseReply(reply: String?): Outcome {
        val lines = reply.orEmpty().lineSequence().map(String::trim)
            .dropWhile { it != BEGIN }.drop(1).takeWhile { it != END }.filter(String::isNotEmpty).toList()
        val via = lines.firstOrNull { it.startsWith("via=") }?.removePrefix("via=")
            ?: return Outcome(problem = "error: no reply from the shell")
        val body = lines.filterNot { it.startsWith("via=") }
        if (via == "none") return Outcome(problem = "refused: no root (su not found)", via = via)
        if ("nofile" in body) return Outcome(problem = "error: softap.conf not found", via = via)
        if ("nodump" in body) return Outcome(problem = "error: no xxd or od to read softap.conf", via = via)
        val hex = extractHex(body)
        if (hex.isEmpty()) {
            return Outcome(
                problem = if (via == "su") "refused: no root (su refused)" else "error: softap.conf is empty",
                via = via,
            )
        }
        return when (val parsed = parseHexString(hex)) {
            is Parsed.Read -> Outcome(credentials = parsed.credentials, via = via)
            is Parsed.Failed -> Outcome(problem = "error: ${parsed.problem}", via = via)
        }
    }

    /** Parses raw `xxd -p` or `od` hex output without shell markers. */
    fun parseHex(rawHex: String): Parsed {
        val lines = rawHex.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val hex = extractHex(lines)
        if (hex.isEmpty()) return Parsed.Failed("softap.conf is empty")
        return parseHexString(hex)
    }

    private fun extractHex(lines: List<String>): String =
        lines.filter { HEX_LINE.matches(it) }.joinToString("") { it.replace(" ", "") }

    private fun parseHexString(hex: String): Parsed {
        if (hex.length % 2 != 0) return Parsed.Failed("softap.conf damaged (odd hex)")
        if (hex.length > MAX_FILE_BYTES * 2) return Parsed.Failed("softap.conf too large")
        val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return parse(bytes)
    }

    sealed class Parsed {
        data class Read(val credentials: CarHotspotSavedCredentials) : Parsed()
        data class Failed(val problem: String) : Parsed()
    }

    /**
     * Parses the binary `WifiApConfigStore` format of Android 8–10:
     * - v1: int version, UTF ssid, int keyMgmt, [UTF key if keyMgmt != NONE]
     * - v2: int version, UTF ssid, int band, int channel, int keyMgmt, [UTF key]
     * - v3 (Android 9–10): int version, UTF ssid, int band, int channel, boolean hidden, int keyMgmt, [UTF key]
     */
    fun parse(bytes: ByteArray): Parsed {
        if (bytes.isEmpty()) return Parsed.Failed("softap.conf is empty")
        if (bytes.size > MAX_FILE_BYTES) return Parsed.Failed("softap.conf too large")
        val input = DataInputStream(ByteArrayInputStream(bytes))
        return try {
            val version = input.readInt()
            if (version !in 1..3) return Parsed.Failed("softap.conf version $version not understood")
            val ssid = readBoundedUtf(input)
            if (version >= 2) {
                input.readInt()
                input.readInt()
            }
            if (version >= 3) input.readBoolean()
            val keyManagement = input.readInt()
            val key = if (keyManagement != KEY_NONE) readBoundedUtf(input) else ""
            val security = when (keyManagement) {
                KEY_NONE -> ManualHotspotSecurity.OPEN
                // DiPlay offers WPA2 to the iPhone; a WPA hotspot accepts the same key.
                KEY_WPA2_PSK, KEY_WPA_PSK -> ManualHotspotSecurity.WPA2
                KEY_SAE -> ManualHotspotSecurity.WPA3
                else -> return Parsed.Failed("security type $keyManagement not supported")
            }
            when {
                ssid.isBlank() -> Parsed.Failed("the car saved no hotspot name")
                security == ManualHotspotSecurity.OPEN && key.isNotEmpty() -> Parsed.Failed("an open hotspot with a key")
                security != ManualHotspotSecurity.OPEN && key.isBlank() -> Parsed.Failed("a secured hotspot without a key")
                else -> Parsed.Read(CarHotspotSavedCredentials(ssid, key, security))
            }
        } catch (_: EOFException) {
            Parsed.Failed("softap.conf ends early")
        } catch (error: IOException) {
            Parsed.Failed("softap.conf damaged (${error.javaClass.simpleName})")
        }
    }

    /** Checks the 2-byte UTF length against remaining bytes before [DataInputStream.readUTF] allocates. */
    private fun readBoundedUtf(input: DataInputStream): String {
        input.mark(2)
        val utfLength = input.readUnsignedShort()
        if (utfLength > input.available()) throw EOFException("UTF field exceeds remaining bytes")
        input.reset()
        return input.readUTF()
    }
}
