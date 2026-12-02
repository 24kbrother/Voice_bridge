package com.auragrid.x08a

import android.util.Log

class SpeexAec(
    val frameSize: Int = 320,
    val filterLength: Int = 6400,
    val sampleRate: Int = 16000
) {
    companion object {
        private const val TAG = "AuraX08A"

        @Volatile
        private var libLoaded = false

        @Volatile
        private var libLoadTried = false

        private fun ensureLibLoaded(): Boolean {
            if (libLoadTried) return libLoaded
            synchronized(this) {
                if (libLoadTried) return libLoaded
                libLoadTried = true
                libLoaded = try {
                    System.loadLibrary("speexdsp_aec")
                    Log.i(TAG, "Native libspeexdsp_aec loaded")
                    true
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to load libspeexdsp_aec: ${t.message}", t)
                    false
                }
                return libLoaded
            }
        }
    }

    private val lock = Any()
    private var handle: Long = 0L

    @Volatile
    var isAvailable: Boolean = false
        private set

    init {
        if (ensureLibLoaded()) {
            val h = try {
                nativeCreate(frameSize, filterLength, sampleRate)
            } catch (t: Throwable) {
                Log.e(TAG, "SpeexAec nativeCreate error: ${t.message}", t)
                0L
            }
            if (h != 0L) {
                handle = h
                isAvailable = true
                Log.i(TAG, "SpeexAec ready frame=$frameSize filter=$filterLength sr=$sampleRate")
            }
        }
    }

    fun process(mic: ShortArray, ref: ShortArray, out: ShortArray, len: Int): Boolean {
        val count = len.coerceAtMost(mic.size).coerceAtMost(ref.size).coerceAtMost(out.size)
        if (count <= 0) return false
        synchronized(lock) {
            val h = handle
            if (h == 0L) {
                System.arraycopy(mic, 0, out, 0, count)
                return false
            }
            nativeProcess(h, mic, ref, out, count)
            return true
        }
    }

    fun reset() {
        synchronized(lock) {
            val h = handle
            if (h != 0L) {
                nativeReset(h)
            }
        }
    }

    fun release() {
        synchronized(lock) {
            val h = handle
            handle = 0L
            isAvailable = false
            if (h != 0L) {
                nativeDestroy(h)
            }
        }
    }

    private external fun nativeCreate(frameSize: Int, filterLength: Int, sampleRate: Int): Long
    private external fun nativeProcess(handle: Long, mic: ShortArray, ref: ShortArray, out: ShortArray, len: Int)
    private external fun nativeReset(handle: Long)
    private external fun nativeDestroy(handle: Long)
}
