package com.kazumaproject.markdownhelperkeyboard.translation

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Downloads the official PLaMo 3 Translate 0.8B files and converts them on-device
 * with the same streaming C++ converter used by microPLaMo.
 *
 * All temporary data lives in a private staging directory in [Context.getFilesDir]
 * so the final rename is atomic. The existing model remains usable until a fully
 * validated replacement is ready.
 */
internal class OfficialModelInstaller(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val workspace = File(appContext.filesDir, WORKSPACE_NAME)
    private val installedModel = File(appContext.filesDir, MODEL_FILE_NAME)

    enum class Phase { DOWNLOADING, CONVERTING, VERIFYING }

    data class Progress(
        val phase: Phase,
        val percent: Int?,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = OfficialModelSpec.downloadBytes,
    )

    enum class Error {
        UNSUPPORTED_DEVICE,
        NOT_ENOUGH_SPACE,
        DOWNLOAD_FAILED,
        CHECKSUM_MISMATCH,
        CONVERSION_FAILED,
        INVALID_MODEL,
        STORAGE,
    }

    class InstallException(
        val error: Error,
        message: String,
        cause: Throwable? = null,
    ) : Exception(message, cause)

    /**
     * Installs a fresh official model. No partial output is exposed as the installed
     * model; [install] throws [InstallException] on recoverable failures and
     * [CancellationException] when the caller is cancelled.
     */
    suspend fun install(
        onProgress: (Progress) -> Unit,
    ): Long = withContext(Dispatchers.IO) {
        try {
            if (!P3QConverter.isDeviceSupported()) {
                throw InstallException(
                    Error.UNSUPPORTED_DEVICE,
                    "This device does not support the PLaMo translation engine",
                )
            }
            val usableBytes = runCatching { appContext.filesDir.usableSpace }.getOrDefault(0L)
            if (usableBytes in 1 until OfficialModelSpec.requiredFreeBytes) {
                throw InstallException(
                    Error.NOT_ENOUGH_SPACE,
                    "usable=$usableBytes required=${OfficialModelSpec.requiredFreeBytes}",
                )
            }
            clearWorkspace()
            if (!workspace.mkdirs() && !workspace.isDirectory) {
                throw InstallException(Error.STORAGE, "Could not create the download directory")
            }

            var downloadedBytes = 0L
            for (remote in OfficialModelSpec.files) {
                val destination = File(workspace, remote.name)
                onProgress(
                    Progress(
                        phase = Phase.DOWNLOADING,
                        percent = ((downloadedBytes * 100) / OfficialModelSpec.downloadBytes).toInt(),
                        downloadedBytes = downloadedBytes,
                    ),
                )
                val beforeFile = downloadedBytes
                try {
                    downloadFile(remote, destination) { fileBytes ->
                        val total = beforeFile + fileBytes
                        onProgress(
                            Progress(
                                phase = Phase.DOWNLOADING,
                                percent = ((total * 100) / OfficialModelSpec.downloadBytes).toInt()
                                    .coerceIn(0, 100),
                                downloadedBytes = total,
                            ),
                        )
                    }
                } catch (error: InstallException) {
                    throw error
                } catch (error: IOException) {
                    throw InstallException(
                        Error.DOWNLOAD_FAILED,
                        "Download failed for ${remote.name}: ${error.message}",
                        error,
                    )
                } catch (error: SecurityException) {
                    throw InstallException(
                        Error.DOWNLOAD_FAILED,
                        "Download is not permitted for ${remote.name}",
                        error,
                    )
                }
                downloadedBytes += remote.size
                onProgress(
                    Progress(
                        phase = Phase.DOWNLOADING,
                        percent = ((downloadedBytes * 100) / OfficialModelSpec.downloadBytes).toInt(),
                        downloadedBytes = downloadedBytes,
                    ),
                )
            }

            val converted = File(workspace, MODEL_FILE_NAME)
            onProgress(Progress(Phase.CONVERTING, 0))
            val result = try {
                P3QConverter.convert(
                    safetensors = File(workspace, OfficialModelSpec.safetensors.name),
                    tokenizer = File(workspace, OfficialModelSpec.tokenizer.name),
                    config = File(workspace, OfficialModelSpec.config.name),
                    output = converted,
                ) { percent ->
                    onProgress(Progress(Phase.CONVERTING, percent))
                }
            } catch (error: UnsatisfiedLinkError) {
                throw InstallException(
                    Error.CONVERSION_FAILED,
                    "Native converter library is unavailable",
                    error,
                )
            } catch (error: RuntimeException) {
                throw InstallException(
                    Error.CONVERSION_FAILED,
                    "Native converter failed: ${error.message}",
                    error,
                )
            }
            currentCoroutineContext().ensureActive()
            if (result != 0 || !converted.isFile) {
                throw InstallException(
                    Error.CONVERSION_FAILED,
                    "Native converter returned $result",
                )
            }

            onProgress(Progress(Phase.VERIFYING, null))
            val validation = P3QModelValidator.validateFile(converted)
            if (validation is P3QModelValidator.Result.Invalid) {
                throw InstallException(
                    Error.INVALID_MODEL,
                    "${validation.reason}: ${validation.detail}",
                )
            }
            try {
                Os.rename(converted.absolutePath, installedModel.absolutePath)
            } catch (error: ErrnoException) {
                throw InstallException(
                    Error.STORAGE,
                    "Could not install converted model (errno=${error.errno})",
                    error,
                )
            } catch (error: SecurityException) {
                throw InstallException(Error.STORAGE, "Could not install converted model", error)
            }
            onProgress(Progress(Phase.VERIFYING, 100))
            (validation as P3QModelValidator.Result.Valid).info.expectedFileSize
        } finally {
            clearWorkspace()
        }
    }

    private fun clearWorkspace() {
        if (!workspace.exists()) return
        if (!workspace.deleteRecursively()) {
            Timber.w("Could not remove temporary official model directory %s", workspace.absolutePath)
        }
    }

    private suspend fun downloadFile(
        remote: OfficialModelSpec.RemoteFile,
        destination: File,
        onBytes: (Long) -> Unit,
    ) {
        val part = File(destination.parentFile, destination.name + ".part")
        var connection: HttpURLConnection? = null
        try {
            connection = openFollowingRedirects(remote.url)
            val contentLength = connection.contentLengthLong
            if (contentLength >= 0L && contentLength != remote.size) {
                throw InstallException(
                    Error.DOWNLOAD_FAILED,
                    "Unexpected Content-Length $contentLength for ${remote.name}",
                )
            }
            val digest = MessageDigest.getInstance("SHA-256")
            connection.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var total = 0L
                    var lastProgressAt = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        val nextTotal = total + read
                        if (nextTotal > remote.size) {
                            throw InstallException(
                                Error.DOWNLOAD_FAILED,
                                "Downloaded more bytes than expected for ${remote.name}",
                            )
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        total = nextTotal
                        val now = System.nanoTime()
                        if (now - lastProgressAt >= PROGRESS_INTERVAL_NANOS) {
                            lastProgressAt = now
                            onBytes(total)
                        }
                    }
                    output.flush()
                    output.fd.sync()
                    if (total != remote.size) {
                        throw InstallException(
                            Error.DOWNLOAD_FAILED,
                            "Downloaded $total bytes, expected ${remote.size} for ${remote.name}",
                        )
                    }
                }
            }
            val actualSha256 = digest.digest().joinToString("") { byte ->
                "%02x".format(byte.toInt() and 0xff)
            }
            if (!actualSha256.equals(remote.sha256, ignoreCase = true)) {
                throw InstallException(
                    Error.CHECKSUM_MISMATCH,
                    "SHA-256 mismatch for ${remote.name}",
                )
            }
            if (destination.exists() && !destination.delete()) {
                throw InstallException(Error.STORAGE, "Could not replace ${remote.name}")
            }
            try {
                Os.rename(part.absolutePath, destination.absolutePath)
            } catch (error: ErrnoException) {
                throw InstallException(Error.STORAGE, "Could not store ${remote.name}", error)
            }
        } finally {
            connection?.disconnect()
            if (part.exists()) part.delete()
        }
    }

    private fun openFollowingRedirects(url: String): HttpURLConnection {
        var current = URL(url)
        repeat(MAX_REDIRECTS) {
            if (current.protocol != "https") {
                throw InstallException(Error.DOWNLOAD_FAILED, "Refusing non-HTTPS model URL")
            }
            val connection = (current.openConnection() as? HttpURLConnection)
                ?: throw InstallException(Error.DOWNLOAD_FAILED, "Not an HTTP model URL")
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "HonnyakuKonnyaku/1.0")
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    throw InstallException(Error.DOWNLOAD_FAILED, "Redirect without Location")
                }
                current = URL(current, location)
            } else if (code == HttpURLConnection.HTTP_OK) {
                return connection
            } else {
                connection.disconnect()
                throw InstallException(Error.DOWNLOAD_FAILED, "HTTP $code for ${current.host}")
            }
        }
        throw InstallException(Error.DOWNLOAD_FAILED, "Too many redirects")
    }

    companion object {
        const val WORKSPACE_NAME = "official-model-staging"
        const val MODEL_FILE_NAME = "translation.p3q"
        private const val MAX_REDIRECTS = 6
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 45_000
        private val PROGRESS_INTERVAL_NANOS = 150_000_000L
    }
}
