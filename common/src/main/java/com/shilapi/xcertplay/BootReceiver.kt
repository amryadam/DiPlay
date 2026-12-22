package com.shilapi.xcertplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Starts the CarPlay host after boot when the user has enabled the startup option.
 *
 * Direct-boot handling (`LOCKED_BOOT_COMPLETED`, Monjaro KX11 only) ported from pull request #1443
 * by ghanta1996; see [MonjaroBootStart].
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> MonjaroBootStart.launchAfterBoot(context)
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> MonjaroBootStart.onLockedBootCompleted(this, context)
        }
    }
}
