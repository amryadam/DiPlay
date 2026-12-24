package com.shilapi.xcertplay.media

import android.media.AudioDeviceInfo
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.util.Log
import java.util.Locale

/**
 * The car's CarPlay call microphone on ECARX head units (Geely Monjaro KX11), as a [MicrophoneRecorder].
 *
 * Ported from pull request #1443 by ghanta1996.
 *
 * Factory CarPlay records calls through AAudio with ECARX's own input presets ([PRESET_CARPLAY_WIRELESS],
 * [PRESET_CARPLAY_USB]), which run the head unit's call processing on the cabin microphones. Java's
 * [AudioRecord] rejects these presets, so the stream is opened natively. The car's processing already
 * cancels speaker echo, so DiPlay adds no echo canceller or platform effect on top (see [MicrophoneUplink]).
 */
internal class EcarxCallMicrophone internal constructor(
    handle: Long,
    private val gain: Double,
    private val onStart: (Long) -> Int = { h -> nativeStart(h) },
    private val onStop: (Long) -> Int = { h -> nativeStop(h) },
    private val onRead: (Long, ByteArray, Int, Int, Int) -> Int = { h, buf, off, size, timeout ->
        nativeRead(h, buf, off, size, timeout)
    },
    private val onTimestamp: (Long, LongArray) -> Int = { h, out -> nativeTimestamp(h, out) },
    private val onClose: (Long) -> Unit = { h -> nativeClose(h) },
    private val onLevelLog: (String) -> Unit = { message -> Log.i(TAG, message) },
) : MicrophoneRecorder {
    @Volatile private var started = false
    private var squares = 0.0
    private var samples = 0L
    private var peak = 0
    private var clipped = 0L

    // Keeps native memory alive while a blocked read (up to 1 s) outlives close()'s 500 ms join,
    // and writes the level summary only once the last read has finished measuring and freed it.
    private val nativeHandle = RefCountedNativeHandle(handle) { h ->
        onClose(h)
        logLevels()
    }

    override val state: Int
        get() = if (nativeHandle.isOpen) AudioRecord.STATE_INITIALIZED else AudioRecord.STATE_UNINITIALIZED

    override val recordingState: Int
        get() = if (started && nativeHandle.isOpen) AudioRecord.RECORDSTATE_RECORDING else AudioRecord.RECORDSTATE_STOPPED

    override val audioSessionId: Int get() = 0

    override fun routedDeviceType(): Int = AudioDeviceInfo.TYPE_BUILTIN_MIC

    override fun startRecording() {
        started = nativeHandle.withHandle(false) { h ->
            onStart(h) == 0 && nativeHandle.isOpen
        }
    }

    override fun stop() {
        try {
            nativeHandle.withHandle(Unit) { h -> onStop(h) }
        } finally {
            started = false
        }
    }

    override fun read(buffer: ByteArray, offset: Int, size: Int): Int =
        nativeHandle.withHandle(AudioRecord.ERROR_INVALID_OPERATION) { h ->
            val read = onRead(h, buffer, offset, size, READ_TIMEOUT_MILLIS)
            if (read > 0) measure(buffer, offset, read)
            when {
                read >= 0 -> read
                read == AAUDIO_ERROR_DISCONNECTED -> AudioRecord.ERROR_DEAD_OBJECT
                else -> AudioRecord.ERROR
            }
        }

    override fun timestamp(into: AudioTimestamp): Boolean =
        nativeHandle.withHandle(false) { h ->
            val values = LongArray(2)
            if (onTimestamp(h, values) != 0) return@withHandle false
            into.framePosition = values[0]
            into.nanoTime = values[1]
            true
        }

    override fun release() {
        started = false
        nativeHandle.close()
    }

    private fun logLevels() {
        if (samples <= 0) return
        val rms = kotlin.math.sqrt(squares / samples)
        onLevelLog(
            "Microphone: car call microphone sent ${samples / 1000}k samples at gain=${gain}x: " +
                "rms ${dbfs(rms)} dBFS, peak ${dbfs(peak.toDouble())} dBFS, clipped $clipped",
        )
    }

    private fun measure(buffer: ByteArray, offset: Int, bytes: Int) {
        var i = offset
        val end = offset + bytes - 1
        while (i < end) {
            val v = (buffer[i].toInt() and 0xff) or (buffer[i + 1].toInt() shl 8)
            val a = kotlin.math.abs(v)
            squares += v.toDouble() * v
            if (a > peak) peak = a
            if (a >= CLIP) clipped++
            i += 2
        }
        samples += bytes / 2
    }

    companion object {
        private const val TAG = "xcertplay-usb"
        /** ECARX's input preset for a CarPlay call over wireless at 48 kHz. */
        const val PRESET_CARPLAY_WIRELESS = 19
        /** ECARX's input preset for a CarPlay call over USB at 48 kHz. */
        const val PRESET_CARPLAY_USB = 20
        /** ECARX's input preset for Siri over wireless CarPlay. */
        const val PRESET_SIRI_WIRELESS = 21
        /** ECARX's input preset for Siri over USB CarPlay. */
        const val PRESET_SIRI_USB = 22
        /** +12 dB for calls on the KX11 cabin microphone input. */
        internal const val GAIN = 4.0
        private const val CLIP = 32_767
        /** AAudio input device opened by factory CarPlay on the KX11 (cabin microphone). */
        const val FACTORY_DEVICE_ID = 1
        private const val READ_TIMEOUT_MILLIS = 1_000
        private const val AAUDIO_ERROR_DISCONNECTED = -899

        /** ECARX's CarPlay presets: phone 13..20 by rate, Siri 21/22, 24 kHz phone 25/26. */
        fun isEcarxPreset(source: Int): Boolean = source in 13..26

        /**
         * Factory CarPlay's wireless call preset for a call rate (setPhoneInputPreset):
         * 8 kHz 13, 16 kHz 15, 24 kHz 25, 32 kHz 17, 48 kHz 19. Null for other rates.
         */
        fun factoryCallPreset(sampleRate: Int): Int? = when (sampleRate) {
            8_000 -> 13
            16_000 -> 15
            24_000 -> 25
            32_000 -> 17
            48_000 -> 19
            else -> null
        }

        private fun gainFor(preset: Int): Double =
            if (preset == PRESET_SIRI_WIRELESS || preset == PRESET_SIRI_USB) 1.0 else GAIN

        private fun dbfs(level: Double): String =
            if (level <= 0.0) "-inf" else "%.1f".format(Locale.ROOT, 20 * kotlin.math.log10(level / 32_768.0))

        private val loaded by lazy {
            runCatching {
                System.loadLibrary("ecarx_call_mic")
                true
            }.getOrDefault(false)
        }

        /** Opens the stream, or throws when the library is missing or the head unit refuses it. */
        fun open(
            preset: Int,
            sampleRate: Int,
            channels: Int,
            deviceId: Int = FACTORY_DEVICE_ID,
        ): EcarxCallMicrophone {
            check(loaded) { "ECARX call microphone library unavailable" }
            val result = IntArray(1)
            val gain = gainFor(preset)
            val handle = nativeOpen(deviceId, preset, sampleRate, channels, (gain * 256).toInt(), result)
            if (handle == 0L) {
                throw UnsupportedOperationException("ECARX call microphone preset=$preset refused (result=${result[0]})")
            }
            Log.i(TAG, "Microphone: car call microphone preset=$preset rate=$sampleRate channels=$channels gain=${gain}x")
            return EcarxCallMicrophone(handle, gain)
        }

        @JvmStatic private external fun nativeOpen(
            deviceId: Int,
            preset: Int,
            rate: Int,
            channels: Int,
            gainQ8: Int,
            result: IntArray,
        ): Long
        @JvmStatic private external fun nativeStart(handle: Long): Int
        @JvmStatic private external fun nativeStop(handle: Long): Int
        @JvmStatic private external fun nativeRead(
            handle: Long,
            buffer: ByteArray,
            offset: Int,
            size: Int,
            timeoutMillis: Int,
        ): Int
        @JvmStatic private external fun nativeTimestamp(handle: Long, out: LongArray): Int
        @JvmStatic private external fun nativeClose(handle: Long)
    }
}
