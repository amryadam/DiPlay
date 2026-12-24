package com.shilapi.xcertplay.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import java.io.File

/** Finds out before the driver taps Install whether Android would accept a downloaded APK as our update. */
internal object UpdateApkCheck {
    // GET_SIGNATURES, not GET_SIGNING_CERTIFICATES: Android 9 leaves the newer field empty for an APK file.
    @Suppress("DEPRECATION")
    private const val SIGNATURES = PackageManager.GET_SIGNATURES

    /** Null when [apk] can replace the installed app, otherwise the reason it cannot, for the log. */
    fun problem(context: Context, apk: File): String? {
        val packages = context.packageManager
        val update = packages.getPackageArchiveInfo(apk.path, SIGNATURES) ?: return "not an Android app"
        val installed = packages.getPackageInfo(context.packageName, SIGNATURES)
        val installedKeys = keys(installed)
        return when {
            update.packageName != installed.packageName -> "a different app"
            installedKeys.isEmpty() || keys(update) != installedKeys -> "signed with a different key"
            PackageInfoCompat.getLongVersionCode(update) <= PackageInfoCompat.getLongVersionCode(installed) ->
                "not newer than the installed version"
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    private fun keys(info: PackageInfo): Set<String> = info.signatures.orEmpty().map { it.toCharsString() }.toSet()
}
