package com.kazumaproject.markdownhelperkeyboard.translation

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Raised for every recoverable MicroPlamo failure (unsupported device, missing
 * or corrupt model, load/inference errors). Deliberately a regular [Exception]
 * rather than a [LinkageError] so callers can fall back without crashing.
 */
class MicroPlamoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Offline Japanese -> English translation backed by the in-app PLaMo 3
 * Translate 0.8B engine in `libplamo3_nano.so`.
 *
 * The model is read from `File(context.filesDir, "translation.p3q")`. The file
 * is re-checked before every translation, so an atomically replaced model is
 * picked up without recreating this object.
 *
 * All inference across all [MicroPlamo] instances is serialized on one shared
 * background thread, so callers can invoke [translate] from the main thread
 * without blocking the UI and without competing model sessions. Cancelling the
 * calling coroutine aborts the active generation at the next token boundary;
 * [close] likewise requests token-boundary cancellation and then performs
 * teardown on the inference thread without waiting on the caller.
 *
 * Supported ABIs are `arm64-v8a` (ARMv8.2 dotprod + fp16 devices) and
 * `x86_64` (emulator/verification fallback). Unsupported devices fail with
 * [MicroPlamoException] rather than a JNI [LinkageError].
 */
class MicroPlamo(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val modelFile = File(appContext.filesDir, MODEL_FILE_NAME)
    private val closed = AtomicBoolean(false)

    /** Token of the generation currently running on the inference thread, if any. */
    private val activeCancelToken = AtomicLong(0L)

    // All fields below are only touched by the shared inference executor thread.
    private var handle: Long = 0L
    private var loadedSignature: ModelSignature? = null
    private var nativeChecked = false
    private var nativeFailure: MicroPlamoException? = null

    /**
     * Translates Japanese [text] to English.
     *
     * Blank input is returned unchanged. Unsupported ABI / missing native
     * library / missing or invalid model / inference failures are reported as
     * [MicroPlamoException] (never as a JNI [LinkageError]). Cancelling the
     * caller's coroutine cancels the in-flight generation at the next token
     * boundary and throws [CancellationException].
     */
    suspend fun translate(text: String): String {
        if (text.isBlank()) return text
        if (closed.get()) throw MicroPlamoException("MicroPlamo is closed")

        return runOnInferenceThread { job ->
            if (closed.get()) throw MicroPlamoException("MicroPlamo is closed")
            if (job.cancelled.get()) throw CancellationException("MicroPlamo translation cancelled")

            ensureNativeReady()
            if (job.cancelled.get()) throw CancellationException("MicroPlamo translation cancelled")

            val modelHandle = ensureModelLoaded()
            if (closed.get()) throw MicroPlamoException("MicroPlamo is closed")
            if (job.cancelled.get()) throw CancellationException("MicroPlamo translation cancelled")

            val token = try {
                nativeCreateCancelToken()
            } catch (error: LinkageError) {
                throw MicroPlamoException("MicroPlamo native library failed to load", error)
            }
            job.cancelToken.set(token)
            if (job.cancelled.get()) throw CancellationException("MicroPlamo translation cancelled")
            if (closed.get()) throw MicroPlamoException("MicroPlamo is closed")

            activeCancelToken.set(token)
            try {
                if (job.cancelled.get()) throw CancellationException("MicroPlamo translation cancelled")
                if (closed.get()) throw MicroPlamoException("MicroPlamo is closed")

                val translated = try {
                    nativeTranslate(modelHandle, token, text, MAX_NEW_TOKENS)
                } catch (error: LinkageError) {
                    throw MicroPlamoException("MicroPlamo native library failed to load", error)
                }

                if (translated == null) {
                    if (job.cancelled.get()) throw CancellationException("MicroPlamo translation cancelled")
                    if (closed.get()) throw MicroPlamoException("MicroPlamo is closed")
                    // Drop a handle that failed mid-inference so a later call can
                    // retry from a clean model mapping.
                    closeModel()
                    throw MicroPlamoException("Translation failed: ${modelFile.absolutePath}")
                }
                if (job.cancelled.get()) throw CancellationException("MicroPlamo translation cancelled")
                if (closed.get()) throw MicroPlamoException("MicroPlamo is closed")
                translated
            } finally {
                activeCancelToken.compareAndSet(token, 0L)
            }
        }
    }

    /**
     * Releases this instance's native model without blocking the caller. If an
     * inference is running, it is cancelled at the next token boundary and
     * teardown is deferred to the inference thread. Safe to call repeatedly and
     * safe to call from the main thread.
     */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        val token = activeCancelToken.get()
        if (token != 0L) cancelNativeToken(token)
        try {
            inferenceExecutor.execute { closeModel() }
        } catch (_: RejectedExecutionException) {
            // The shared executor is process-lifetime, but keep close() safe.
        }
    }

    private fun ensureNativeReady() {
        if (nativeChecked) {
            nativeFailure?.let {
                throw MicroPlamoException(
                    it.message ?: "MicroPlamo native library is unavailable",
                    it.cause,
                )
            }
            return
        }
        nativeChecked = true

        val abi = Build.SUPPORTED_ABIS?.firstOrNull()
        if (abi !in SUPPORTED_ABIS) {
            failNative("MicroPlamo requires arm64-v8a or x86_64 (device ABI: ${abi ?: "unknown"})")
        }

        try {
            System.loadLibrary(NATIVE_LIBRARY_NAME)
            if (!nativeIsCpuSupported()) {
                failNative(
                    "MicroPlamo requires an ARMv8.2 CPU with dotprod and fp16 " +
                        "(HWCAP ASIMDDP/FPHP/ASIMDHP)",
                )
            }
        } catch (error: MicroPlamoException) {
            throw error
        } catch (error: LinkageError) {
            failNative("MicroPlamo native library is unavailable for $abi", error)
        } catch (error: Exception) {
            failNative("Could not initialise MicroPlamo native library", error)
        }
    }

    private fun ensureModelLoaded(): Long {
        val signature = readModelSignature()
            ?: run {
                closeModel()
                throw MicroPlamoException("Translation model not found: ${modelFile.absolutePath}")
            }
        if (handle != 0L && signature == loadedSignature) return handle

        closeModel()
        val newHandle = try {
            nativeOpen(modelFile.absolutePath, MAX_CONTEXT, INFERENCE_THREADS)
        } catch (error: LinkageError) {
            throw MicroPlamoException("MicroPlamo native library failed to load", error)
        }
        if (newHandle == 0L) {
            throw MicroPlamoException(
                "Could not load translation model (missing, corrupt, or incompatible .p3q): " +
                    modelFile.absolutePath,
            )
        }
        handle = newHandle
        loadedSignature = signature
        return newHandle
    }

    private fun closeModel() {
        val current = handle
        handle = 0L
        loadedSignature = null
        if (current != 0L) {
            try {
                nativeClose(current)
            } catch (_: Throwable) {
                // Teardown must never throw out of close() or mask the primary error.
            }
        }
    }

    private fun readModelSignature(): ModelSignature? {
        if (!modelFile.isFile) return null
        val length = modelFile.length()
        if (length <= 0L) return null
        val inode = runCatching { Os.stat(modelFile.path).st_ino }.getOrDefault(0L)
        return ModelSignature(
            length = length,
            lastModified = modelFile.lastModified(),
            inode = inode,
        )
    }

    private fun cancelNativeToken(token: Long) {
        if (token == 0L) return
        try {
            nativeCancelToken(token)
        } catch (_: Throwable) {
            // Cancellation must never throw from a coroutine cancellation handler.
        }
    }

    private fun failNative(message: String, cause: Throwable? = null): Nothing {
        val failure = MicroPlamoException(message, cause)
        nativeFailure = failure
        throw failure
    }

    private suspend fun <T> runOnInferenceThread(block: (InferenceJob) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val job = InferenceJob()
            continuation.invokeOnCancellation {
                job.cancelled.set(true)
                cancelNativeToken(job.cancelToken.get())
            }
            val task = Runnable {
                try {
                    if (job.cancelled.get()) {
                        throw CancellationException("MicroPlamo translation cancelled")
                    }
                    if (closed.get()) throw MicroPlamoException("MicroPlamo is closed")
                    val value = block(job)
                    continuation.resumeWith(Result.success(value))
                } catch (error: Throwable) {
                    val failure = if (error is LinkageError) {
                        MicroPlamoException("MicroPlamo native library failed to load", error)
                    } else {
                        error
                    }
                    continuation.resumeWith(Result.failure(failure))
                } finally {
                    val token = job.cancelToken.getAndSet(0L)
                    if (token != 0L) {
                        try {
                            nativeReleaseCancelToken(token)
                        } catch (_: Throwable) {
                            // Best-effort cleanup of a short-lived token.
                        }
                    }
                }
            }
            try {
                inferenceExecutor.execute(task)
            } catch (error: RejectedExecutionException) {
                continuation.resumeWith(Result.failure(MicroPlamoException("MicroPlamo is closed", error)))
            }
        }

    private external fun nativeCreateCancelToken(): Long
    private external fun nativeCancelToken(token: Long)
    private external fun nativeReleaseCancelToken(token: Long)
    private external fun nativeOpen(path: String, maxContext: Int, threads: Int): Long
    private external fun nativeClose(handle: Long)
    private external fun nativeTranslate(
        handle: Long,
        token: Long,
        text: String,
        maxNewTokens: Int,
    ): String?
    private external fun nativeIsCpuSupported(): Boolean

    private class InferenceJob {
        val cancelled = AtomicBoolean(false)
        val cancelToken = AtomicLong(0L)
    }

    private data class ModelSignature(
        val length: Long,
        val lastModified: Long,
        val inode: Long,
    )

    companion object {
        private const val MODEL_FILE_NAME = "translation.p3q"
        private const val NATIVE_LIBRARY_NAME = "plamo3_nano"
        private val SUPPORTED_ABIS = setOf("arm64-v8a", "x86_64")
        private const val MAX_CONTEXT = 1024
        private const val INFERENCE_THREADS = 4
        private const val MAX_NEW_TOKENS = 192

        /**
         * One process-wide worker keeps every model instance serialized. The
         * thread is daemon and created lazily on the first translation.
         */
        private val inferenceExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "microplamo-inference").apply { isDaemon = true }
        }
    }
}
