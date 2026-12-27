package com.kazumaproject.markdownhelperkeyboard.translation

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.kazumaproject.markdownhelperkeyboard.R
import com.kazumaproject.markdownhelperkeyboard.databinding.ActivityTranslationModelImportBinding
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Permission-free import UI for the microPLaMo translation model, launched from the IME.
 *
 * Official model downloads run in [ModelDownloadService] (foreground service) so users can
 * close this screen or switch apps while downloading and converting in the background.
 */
class ModelImportActivity : ComponentActivity() {

    private lateinit var binding: ActivityTranslationModelImportBinding
    private var importJob: Job? = null
    private var pickerOpen = false

    private val modelFile: File
        get() = File(filesDir, MODEL_FILE_NAME)

    private val modelPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pickerOpen = false
        if (uri == null) {
            setStatus(getString(R.string.translation_model_import_cancelled))
        } else {
            startImport(uri)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Proceed regardless of whether notification permission was granted.
        launchBackgroundDownloadService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityTranslationModelImportBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bars.bottom,
            )
            WindowInsetsCompat.CONSUMED
        }
        binding.pickButton.setOnClickListener { launchModelPicker() }
        binding.downloadButton.setOnClickListener { onDownloadButtonClicked() }
        binding.closeButton.setOnClickListener { finish() }
        refreshInstalledModelLabel()
        cleanupStaleTemporaryFiles()
        observeBackgroundDownload()
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onDestroy()
    }

    private fun observeBackgroundDownload() {
        lifecycleScope.launch {
            ModelDownloadState.state.collectLatest { state ->
                when (state) {
                    ModelDownloadState.State.Idle -> {
                        if (importJob?.isActive != true) {
                            updateDownloadButtonUi(running = false)
                            binding.importProgress.isVisible = false
                        }
                    }

                    ModelDownloadState.State.Preparing -> {
                        updateDownloadButtonUi(running = true)
                        binding.importProgress.isVisible = true
                        binding.importProgress.isIndeterminate = true
                        setStatus(getString(R.string.translation_model_download_preparing))
                    }

                    is ModelDownloadState.State.Running -> {
                        updateDownloadButtonUi(running = true)
                        updateOfficialProgress(state.progress)
                    }

                    ModelDownloadState.State.Success -> {
                        updateDownloadButtonUi(running = false)
                        binding.importProgress.isVisible = false
                        binding.importProgress.isIndeterminate = true
                        setStatus(getString(R.string.translation_model_download_success))
                        refreshInstalledModelLabel()
                    }

                    is ModelDownloadState.State.Failed -> {
                        updateDownloadButtonUi(running = false)
                        binding.importProgress.isVisible = false
                        binding.importProgress.isIndeterminate = true
                        setStatus(getString(ModelDownloadService.errorMessageRes(state.error)))
                    }

                    ModelDownloadState.State.Cancelled -> {
                        updateDownloadButtonUi(running = false)
                        binding.importProgress.isVisible = false
                        binding.importProgress.isIndeterminate = true
                        setStatus(getString(R.string.translation_model_download_cancelled))
                    }
                }
            }
        }
    }

    private fun updateDownloadButtonUi(running: Boolean) {
        val localImporting = importJob?.isActive == true
        binding.pickButton.isEnabled = !running && !localImporting && !pickerOpen
        binding.downloadButton.isEnabled = !localImporting && !pickerOpen
        binding.downloadButton.setText(
            if (running) R.string.translation_model_download_cancel else R.string.translation_model_download,
        )
    }

    private fun onDownloadButtonClicked() {
        if (ModelDownloadState.isActive) {
            startService(ModelDownloadService.cancelIntent(this))
            return
        }
        startOfficialDownload()
    }

    private fun launchModelPicker() {
        if (pickerOpen || importJob?.isActive == true || ModelDownloadState.isActive) return
        pickerOpen = true
        try {
            modelPicker.launch(arrayOf("*/*"))
        } catch (error: ActivityNotFoundException) {
            pickerOpen = false
            Timber.w(error, "No document picker is available")
            setStatus(getString(R.string.translation_model_import_picker_unavailable))
        } catch (error: RuntimeException) {
            pickerOpen = false
            Timber.w(error, "Failed to launch the document picker")
            setStatus(getString(R.string.translation_model_import_error_read))
        }
    }

    private fun startImport(uri: Uri) {
        if (importJob?.isActive == true || ModelDownloadState.isActive) return
        setImporting(true)
        binding.importProgress.isIndeterminate = true
        setStatus(getString(R.string.translation_model_import_checking))
        importJob = lifecycleScope.launch {
            try {
                when (val outcome = withContext(Dispatchers.IO) { importModel(uri) }) {
                    is ImportOutcome.Success -> {
                        setStatus(getString(R.string.translation_model_import_success))
                        refreshInstalledModelLabel()
                    }

                    is ImportOutcome.Failure -> {
                        outcome.detail?.let { Timber.w("Translation model import failed: %s", it) }
                        setStatus(getString(outcome.messageRes))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Timber.e(error, "Unexpected translation model import failure")
                setStatus(getString(R.string.translation_model_import_error_copy))
            } finally {
                if (!isDestroyed) setImporting(false)
            }
        }
    }

    private fun startOfficialDownload() {
        if (pickerOpen || importJob?.isActive == true || ModelDownloadState.isActive) return
        if (!P3QConverter.isDeviceSupported()) {
            setStatus(getString(R.string.translation_model_download_unsupported))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchBackgroundDownloadService()
    }

    private fun launchBackgroundDownloadService() {
        ContextCompat.startForegroundService(this, ModelDownloadService.startIntent(this))
    }

    private fun updateOfficialProgress(progress: OfficialModelInstaller.Progress) {
        binding.importProgress.isVisible = true
        when (progress.phase) {
            OfficialModelInstaller.Phase.DOWNLOADING -> {
                binding.importProgress.isIndeterminate = progress.percent == null
                progress.percent?.let { binding.importProgress.progress = it }
                setStatus(
                    getString(
                        R.string.translation_model_download_progress,
                        progress.percent ?: 0,
                        formatFileSize(progress.downloadedBytes),
                        formatFileSize(progress.totalBytes),
                    ),
                )
            }

            OfficialModelInstaller.Phase.CONVERTING -> {
                binding.importProgress.isIndeterminate = progress.percent == null
                progress.percent?.let { binding.importProgress.progress = it }
                setStatus(
                    getString(
                        R.string.translation_model_converting_progress,
                        progress.percent ?: 0,
                    ),
                )
            }

            OfficialModelInstaller.Phase.VERIFYING -> {
                binding.importProgress.isIndeterminate = progress.percent == null
                progress.percent?.let { binding.importProgress.progress = it }
                setStatus(getString(R.string.translation_model_verifying))
            }
        }
    }

    private suspend fun importModel(uri: Uri): ImportOutcome {
        val reportedSize = queryReportedSize(uri)
        if (reportedSize != null) {
            if (reportedSize < P3QModelValidator.MIN_FILE_SIZE) {
                return ImportOutcome.Failure(R.string.translation_model_import_error_size, "reportedSize=$reportedSize")
            }
            if (reportedSize > P3QModelValidator.MAX_MODEL_BYTES) {
                return ImportOutcome.Failure(R.string.translation_model_import_error_size, "reportedSize=$reportedSize")
            }
        }

        val input = try {
            contentResolver.openInputStream(uri)
        } catch (error: IOException) {
            Timber.w(error, "Could not open the selected model document")
            null
        } catch (error: SecurityException) {
            Timber.w(error, "Could not access the selected model document")
            null
        } ?: return ImportOutcome.Failure(R.string.translation_model_import_error_read, "openInputStream failed")

        input.use { stream ->
            val header = try {
                readHeader(stream)
            } catch (error: IOException) {
                Timber.w(error, "Could not read the selected model header")
                return ImportOutcome.Failure(R.string.translation_model_import_error_read, "header read failed")
            } ?: return ImportOutcome.Failure(
                R.string.translation_model_import_error_size,
                "file is shorter than the ${P3QModelValidator.HEADER_SIZE}-byte header",
            )

            val headerResult = P3QModelValidator.validateHeader(header, reportedSize)
            if (headerResult is P3QModelValidator.Result.Invalid) {
                return validationFailure(headerResult)
            }
            val info = (headerResult as P3QModelValidator.Result.Valid).info

            val requiredBytes = maxOf(info.expectedFileSize, reportedSize ?: 0L)
            val usableBytes = runCatching { filesDir.usableSpace }.getOrDefault(0L)
            if (usableBytes in 1 until requiredBytes) {
                return ImportOutcome.Failure(
                    R.string.translation_model_import_error_space,
                    "usable=$usableBytes required=$requiredBytes",
                )
            }

            val temporary = try {
                File.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX, filesDir)
            } catch (error: IOException) {
                Timber.w(error, "Could not create the model import temporary file")
                return ImportOutcome.Failure(R.string.translation_model_import_error_copy, "createTempFile failed")
            }
            try {
                val totalBytes = try {
                    copyToTemporary(stream, header, temporary, info.expectedFileSize)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: SourceSizeExceededException) {
                    Timber.w(error, "Selected translation model is larger than its header describes")
                    return ImportOutcome.Failure(
                        R.string.translation_model_import_error_size,
                        "source exceeds expected size",
                    )
                } catch (error: IOException) {
                    Timber.w(error, "Could not copy the selected translation model")
                    return ImportOutcome.Failure(R.string.translation_model_import_error_copy, "copy failed: ${error.message}")
                }
                if (totalBytes != info.expectedFileSize) {
                    return ImportOutcome.Failure(
                        R.string.translation_model_import_error_size,
                        "copied=$totalBytes expected=${info.expectedFileSize}",
                    )
                }
                if (reportedSize != null && totalBytes != reportedSize) {
                    return ImportOutcome.Failure(
                        R.string.translation_model_import_error_size,
                        "copied=$totalBytes reported=$reportedSize",
                    )
                }

                val fileResult = P3QModelValidator.validateFile(temporary)
                if (fileResult is P3QModelValidator.Result.Invalid) {
                    return validationFailure(fileResult)
                }

                try {
                    Os.rename(temporary.absolutePath, modelFile.absolutePath)
                } catch (error: ErrnoException) {
                    Timber.w(error, "Could not atomically replace the translation model")
                    return ImportOutcome.Failure(R.string.translation_model_import_error_copy, "rename failed: ${error.errno}")
                } catch (error: SecurityException) {
                    Timber.w(error, "Could not atomically replace the translation model")
                    return ImportOutcome.Failure(R.string.translation_model_import_error_copy, "rename denied")
                }
                return ImportOutcome.Success(totalBytes)
            } finally {
                if (temporary.exists() && !temporary.delete()) {
                    Timber.w("Could not delete temporary translation model %s", temporary.absolutePath)
                }
            }
        }
    }

    private suspend fun copyToTemporary(
        input: InputStream,
        header: ByteArray,
        temporary: File,
        expectedFileSize: Long,
    ): Long {
        FileOutputStream(temporary).use { fileOutput ->
            BufferedOutputStream(fileOutput, COPY_BUFFER_SIZE).use { output ->
                output.write(header)
                var totalBytes = header.size.toLong()
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                var lastProgressAt = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    val nextTotal = totalBytes + read
                    if (nextTotal > expectedFileSize) {
                        throw SourceSizeExceededException(
                            "source exceeds the expected model size $expectedFileSize",
                        )
                    }
                    output.write(buffer, 0, read)
                    totalBytes = nextTotal
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastProgressAt >= PROGRESS_INTERVAL_MS) {
                        lastProgressAt = now
                        withContext(Dispatchers.Main) {
                            setStatus(
                                getString(
                                    R.string.translation_model_import_copying,
                                    formatFileSize(totalBytes),
                                ),
                            )
                        }
                    }
                }
                output.flush()
                fileOutput.fd.sync()
                return totalBytes
            }
        }
    }

    private fun readHeader(input: InputStream): ByteArray? {
        val header = ByteArray(P3QModelValidator.HEADER_SIZE)
        var offset = 0
        while (offset < header.size) {
            val read = input.read(header, offset, header.size - offset)
            if (read < 0) return null
            if (read > 0) offset += read
        }
        return header
    }

    private fun queryReportedSize(uri: Uri): Long? {
        return try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex < 0 || cursor.isNull(sizeIndex)) {
                    null
                } else {
                    cursor.getLong(sizeIndex).takeIf { it >= 0L }
                }
            }
        } catch (error: SecurityException) {
            Timber.w(error, "Could not query the selected model size")
            null
        } catch (error: RuntimeException) {
            Timber.w(error, "Could not query the selected model size")
            null
        }
    }

    private fun validationFailure(
        invalid: P3QModelValidator.Result.Invalid,
    ): ImportOutcome.Failure {
        val messageRes = when (invalid.reason) {
            P3QModelValidator.Reason.NOT_P3Q ->
                R.string.translation_model_import_error_not_p3q

            P3QModelValidator.Reason.UNSUPPORTED_VERSION ->
                R.string.translation_model_import_error_version

            P3QModelValidator.Reason.FILE_TOO_SMALL,
            P3QModelValidator.Reason.FILE_TOO_LARGE,
            P3QModelValidator.Reason.SIZE_MISMATCH ->
                R.string.translation_model_import_error_size

            P3QModelValidator.Reason.UNSUPPORTED_MODEL ->
                R.string.translation_model_import_error_unsupported_model

            P3QModelValidator.Reason.INVALID_HEADER,
            P3QModelValidator.Reason.INVALID_LAYOUT,
            P3QModelValidator.Reason.INVALID_TOKENIZER ->
                R.string.translation_model_import_error_invalid
        }
        return ImportOutcome.Failure(messageRes, "${invalid.reason}: ${invalid.detail}")
    }

    private fun setImporting(importing: Boolean) {
        binding.importProgress.isVisible = importing || ModelDownloadState.isActive
        binding.pickButton.isEnabled = !importing && !pickerOpen && !ModelDownloadState.isActive
        binding.downloadButton.isEnabled = !importing && !pickerOpen
        if (importing) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun refreshInstalledModelLabel() {
        val file = modelFile
        binding.currentModel.text = if (file.isFile && file.length() > 0L) {
            getString(
                R.string.translation_model_import_current_model,
                formatFileSize(file.length()),
            )
        } else {
            getString(R.string.translation_model_import_no_model)
        }
    }

    private fun cleanupStaleTemporaryFiles() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val cutoff = System.currentTimeMillis() - STALE_TEMP_AGE_MS
                runCatching {
                    filesDir.listFiles()?.forEach { file ->
                        if (file.isFile &&
                            file.name.startsWith(TEMP_FILE_PREFIX) &&
                            file.name.endsWith(TEMP_FILE_SUFFIX) &&
                            file.lastModified() < cutoff
                        ) {
                            file.delete()
                        }
                    }
                }
            }
        }
    }

    private fun setStatus(text: String) {
        binding.importStatus.text = text
    }

    private fun formatFileSize(bytes: Long): String = Formatter.formatShortFileSize(this, bytes)

    private sealed interface ImportOutcome {
        data class Success(val size: Long) : ImportOutcome
        data class Failure(val messageRes: Int, val detail: String? = null) : ImportOutcome
    }

    private class SourceSizeExceededException(message: String) : IOException(message)

    companion object {
        private const val MODEL_FILE_NAME = "translation.p3q"
        private const val TEMP_FILE_PREFIX = "translation-p3q-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private const val COPY_BUFFER_SIZE = 64 * 1024
        private const val PROGRESS_INTERVAL_MS = 250L
        private const val STALE_TEMP_AGE_MS = 60L * 60L * 1000L
    }
}
