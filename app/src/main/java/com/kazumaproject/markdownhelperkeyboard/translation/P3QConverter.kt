package com.kazumaproject.markdownhelperkeyboard.translation

import android.os.Build
import java.io.File

/** JNI bridge and device gate for the official safetensors-to-.p3q converter. */
internal object P3QConverter {
    private val supportedAbis = setOf("arm64-v8a", "x86_64")

    fun isDeviceSupported(): Boolean {
        val abi = Build.SUPPORTED_ABIS?.firstOrNull() ?: return false
        if (abi !in supportedAbis) return false
        return try {
            System.loadLibrary(LIBRARY_NAME)
            nativeIsCpuSupported()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Converts the official Hugging Face files synchronously. Call from a background
     * thread; [onProgress] may be invoked on that same thread.
     */
    fun convert(
        safetensors: File,
        tokenizer: File,
        config: File,
        output: File,
        onProgress: (percent: Int) -> Unit,
    ): Int {
        System.loadLibrary(LIBRARY_NAME)
        val listener = object : ConversionProgressListener {
            override fun onProgress(percent: Int, message: String) {
                onProgress(percent.coerceIn(0, 100))
            }
        }
        return nativeConvertSafetensors(
            safetensors.absolutePath,
            tokenizer.absolutePath,
            config.absolutePath,
            output.absolutePath,
            listener,
        )
    }

    interface ConversionProgressListener {
        fun onProgress(percent: Int, message: String)
    }

    private external fun nativeConvertSafetensors(
        safetensors: String,
        tokenizer: String,
        config: String,
        output: String,
        listener: ConversionProgressListener?,
    ): Int

    private external fun nativeIsCpuSupported(): Boolean

    private const val LIBRARY_NAME = "plamo3_nano"
}
