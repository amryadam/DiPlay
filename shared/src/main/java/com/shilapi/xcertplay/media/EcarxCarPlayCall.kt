package com.shilapi.xcertplay.media

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.shilapi.xcertplay.compat.HiddenApiExemptions
import com.shilapi.xcertplay.network.MonjaroHeadUnit
import java.lang.reflect.Field

/**
 * Experimental opt-in: runs a CarPlay call on the Geely Monjaro KX11 using ECARX's CarPlay phone
 * focus and rate-matched call playback usages.
 *
 * Ported from pull request #1443 by ghanta1996.
 *
 * Off by default (`monjaro_call_mode`). When the setting is off or the device is not a Monjaro KX11,
 * none of this code runs. When on, any refusal or exception (hidden API access, focus request) returns
 * false/null so the caller falls back to the standard playback and microphone path within the same
 * call, and [end] always releases any held phone focus when the call or session ends.
 */
object EcarxCarPlayCall {
    private const val TAG = "xcertplay-usb"
    internal const val USAGE_PHONE_FB_WIRELESS = 51
    internal const val USAGE_PHONE_FACETIME_WIRELESS = 53
    internal const val CONTENT_PHONE_WIRELESS = 36

    /** Exact hidden fields on [AudioAttributes] exempted on Android 9 and 10. */
    internal val HIDDEN_API_EXEMPTIONS = arrayOf(
        "Landroid/media/AudioAttributes;->mUsage:I",
        "Landroid/media/AudioAttributes;->mContentType:I",
    )

    internal var monjaroDetected: () -> Boolean = { MonjaroHeadUnit.detected }
    internal var sdkInt: () -> Int = { Build.VERSION.SDK_INT }
    internal var attributesOverride: ((Int, Int) -> AudioAttributes?)? = null

    /** Pure check: whether KX11 call mode may run for the next call. */
    fun isEnabled(settingEnabled: () -> Boolean): Boolean =
        monjaroDetected() && sdkInt() >= Build.VERSION_CODES.O && runCatching(settingEnabled).getOrDefault(false)

    private val fields: Pair<Field, Field>? by lazy {
        runCatching {
            HiddenApiExemptions.add(HIDDEN_API_EXEMPTIONS)
            val usage = AudioAttributes::class.java.getDeclaredField("mUsage").apply { isAccessible = true }
            val content = AudioAttributes::class.java.getDeclaredField("mContentType").apply { isAccessible = true }
            usage to content
        }.onFailure { Log.w(TAG, "ECARX CarPlay call usages unavailable", it) }.getOrNull()
    }

    private fun buildAttributes(usage: Int, content: Int): AudioAttributes? {
        attributesOverride?.let { provider ->
            return runCatching { provider(usage, content) }.getOrNull()
        }
        val (usageField, contentField) = fields ?: return null
        return runCatching {
            val built = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            usageField.setInt(built, usage)
            contentField.setInt(built, content)
            built.takeIf { it.usage == usage && it.contentType == content }
        }.onFailure { Log.w(TAG, "ECARX CarPlay call attributes failed", it) }.getOrNull()
    }

    /**
     * Factory CarPlay's wireless call playback usage and content type for a call rate:
     * 8 kHz 45/30, 16 kHz 47/32, 32 kHz 49/34, 48 kHz 51/36.
     */
    internal fun factoryPlayback(callRate: Int): Pair<Int, Int> = when (callRate) {
        8_000 -> 45 to 30
        16_000 -> 47 to 32
        32_000 -> 49 to 34
        else -> USAGE_PHONE_FB_WIRELESS to CONTENT_PHONE_WIRELESS
    }

    /** Call playback attributes for [callRate], or null when hidden attributes are unavailable. */
    internal fun playbackAttributes(callRate: Int): AudioAttributes? =
        factoryPlayback(callRate).let { (usage, content) -> buildAttributes(usage, content) }

    private var focus: AudioFocusRequest? = null

    /**
     * Requests ECARX's transient CarPlay phone focus for a call.
     * Returns true when focus is held, or false if unavailable, refused, or an exception occurred.
     */
    @Synchronized
    fun begin(manager: AudioManager?): Boolean {
        if (manager == null) return false
        if (focus != null) return true
        if (sdkInt() < Build.VERSION_CODES.O) return false
        val attrs = buildAttributes(USAGE_PHONE_FACETIME_WIRELESS, CONTENT_PHONE_WIRELESS) ?: return false
        val request = runCatching {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { change ->
                    Log.i(TAG, "Audio: car CarPlay phone focus change=$change")
                }
                .build()
        }.onFailure { Log.w(TAG, "Audio: car CarPlay phone focus request build failed", it) }.getOrNull()
            ?: return false
        val result = runCatching { manager.requestAudioFocus(request) }
            .onFailure { Log.w(TAG, "Audio: car CarPlay phone focus request threw", it) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) focus = request
        Log.i(TAG, "Audio: car CarPlay phone focus requested result=$result")
        return granted
    }

    /** Releases the car's CarPlay phone focus when the call or session ends. Safe to call repeatedly. */
    @Synchronized
    fun end(manager: AudioManager?) {
        val request = focus ?: return
        focus = null
        runCatching { manager?.abandonAudioFocusRequest(request) }
            .onFailure { Log.w(TAG, "Audio: car CarPlay phone focus release threw", it) }
        Log.i(TAG, "Audio: car CarPlay phone focus released")
    }

    @Synchronized
    internal fun isFocusHeld(): Boolean = focus != null

    @Synchronized
    internal fun resetForTest() {
        focus = null
        monjaroDetected = { MonjaroHeadUnit.detected }
        sdkInt = { Build.VERSION.SDK_INT }
        attributesOverride = null
    }
}
