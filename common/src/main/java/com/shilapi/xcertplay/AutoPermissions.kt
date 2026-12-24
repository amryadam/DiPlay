package com.shilapi.xcertplay

import android.app.AppOpsManager
import android.content.Context
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import com.shilapi.xcertplay.adb.AdbKeys
import com.shilapi.xcertplay.adb.LocalAdb
import com.shilapi.xcertplay.network.MonjaroHeadUnit

/**
 * Grants DiPlay's own missing overlay, write-settings, usage-access, and VPN app-ops at launch on
 * the Monjaro when no session is running and local ADB is already approved. Always connects with
 * `mayAsk = false` so it never triggers an ADB approval prompt. Blocking: run off the main thread.
 */
internal object AutoPermissions {
    private const val TAG = "DiPlay-ADB"
    internal const val OP_OVERLAY = "SYSTEM_ALERT_WINDOW"
    internal const val OP_WRITE_SETTINGS = "WRITE_SETTINGS"
    internal const val OP_USAGE_STATS = "GET_USAGE_STATS"
    internal const val OP_ACTIVATE_VPN = "ACTIVATE_VPN"

    private fun usageGranted(context: Context): Boolean = runCatching {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return true
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(true)

    private fun vpnGranted(context: Context): Boolean = runCatching {
        VpnService.prepare(context) == null
    }.getOrDefault(true)

    internal fun missingOps(
        overlayGranted: Boolean,
        writeSettingsGranted: Boolean,
        usageGranted: Boolean,
        vpnGranted: Boolean,
    ): List<String> = buildList {
        if (!overlayGranted) add(OP_OVERLAY)
        if (!writeSettingsGranted) add(OP_WRITE_SETTINGS)
        if (!usageGranted) add(OP_USAGE_STATS)
        if (!vpnGranted) add(OP_ACTIVATE_VPN)
    }

    fun missing(context: Context): List<String> = missingOps(
        overlayGranted = Settings.canDrawOverlays(context),
        writeSettingsGranted = Settings.System.canWrite(context),
        usageGranted = usageGranted(context),
        vpnGranted = vpnGranted(context),
    )

    internal fun grantCommand(packageName: String, appOp: String): String =
        "appops set $packageName $appOp allow"

    internal fun grantMissing(packageName: String, missing: List<String>, adb: LocalAdb): LocalAdb.Access =
        runCatching {
            adb.use { client ->
                val access = client.connect(mayAsk = false)
                if (access == LocalAdb.Access.READY) {
                    for (op in missing) {
                        client.shell(grantCommand(packageName, op))
                    }
                }
                access
            }
        }.getOrDefault(LocalAdb.Access.UNREACHABLE)

    fun run(context: Context, hasSession: Boolean): Boolean =
        run(context, hasSession, MonjaroHeadUnit.detected) { LocalAdb(AdbKeys.load(context)) }

    internal fun run(
        context: Context,
        hasSession: Boolean,
        monjaro: Boolean,
        adbFactory: () -> LocalAdb,
    ): Boolean {
        if (!monjaro || hasSession) return false
        val app = context.applicationContext
        val missingBefore = missing(app)
        if (missingBefore.isEmpty()) return false
        val access = grantMissing(app.packageName, missingBefore, adbFactory())
        val missingAfter = missing(app)
        Log.i(TAG, "auto permissions: $access, missing=$missingBefore, now=$missingAfter")
        return missingAfter.size < missingBefore.size
    }
}
