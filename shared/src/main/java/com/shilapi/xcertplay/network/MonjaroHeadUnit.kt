package com.shilapi.xcertplay.network

import android.os.Build

/**
 * Identifies the Geely Monjaro KX11 head unit (ECARX, Android 9 / SDK 28).
 *
 * Matches when `Build.PRODUCT`, `Build.DEVICE`, or `Build.MODEL` equals `kx11` or contains it
 * as a standalone alphanumeric token (for example `kx11_high` or `geely_kx11`), case-insensitively.
 * Other head units such as `geely_fx11` and Robolectric test builds never match.
 */
object MonjaroHeadUnit {
    private val KX11_TOKEN = Regex("(^|[^a-z0-9])kx11([^a-z0-9]|$)", RegexOption.IGNORE_CASE)

    val detected: Boolean
        get() = runCatching {
            matches(Build.PRODUCT, Build.DEVICE, Build.MODEL)
        }.getOrDefault(false)

    fun matches(product: String?, device: String?, model: String?): Boolean =
        hasToken(product) || hasToken(device) || hasToken(model)

    private fun hasToken(value: String?): Boolean =
        value != null && KX11_TOKEN.containsMatchIn(value)
}
