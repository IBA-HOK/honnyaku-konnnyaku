package com.kazumaproject.markdownhelperkeyboard.translation

/**
 * Pinned official PLaMo 3 Translate 0.8B files.
 *
 * The revision and SHA-256 values are intentionally fixed so a broken or changed
 * upstream file cannot be converted and installed silently.
 */
internal object OfficialModelSpec {
    const val REPOSITORY = "pfnet/plamo-3-translate-0.8b"
    const val REVISION = "81cf269eda669a128657aae7337fe6518eda772a"
    const val BASE_URL = "https://huggingface.co/$REPOSITORY/resolve/$REVISION/"

    data class RemoteFile(
        val name: String,
        val size: Long,
        val sha256: String,
    ) {
        val url: String get() = BASE_URL + name
    }

    val config = RemoteFile(
        name = "config.json",
        size = 1_332L,
        sha256 = "b825929ff52a9b94f911df21622cde1a2edf0a71c0710ab06b0dc60c83cacbd0",
    )
    val tokenizer = RemoteFile(
        name = "tokenizer.jsonl",
        size = 3_526_723L,
        sha256 = "bdce9e430e65931b28c56de2054f52b4cf8ed59b322db125e016d724d06dbb0e",
    )
    val safetensors = RemoteFile(
        name = "model.safetensors",
        size = 1_780_709_128L,
        sha256 = "7c9f0066d166c075bdbe83ada3d444e08bd7a6ee3f345f47a1f3c442aa6898c5",
    )

    val files: List<RemoteFile> = listOf(config, tokenizer, safetensors)
    val downloadBytes: Long = files.fold(0L) { total, file -> total + file.size }

    /** The native converter's Q4_0_R4 output for the full 0.8B vocabulary. */
    const val ESTIMATED_OUTPUT_BYTES = 502_899_072L
    private const val SPACE_MARGIN_BYTES = 32L * 1024L * 1024L
    val requiredFreeBytes: Long = downloadBytes + ESTIMATED_OUTPUT_BYTES + SPACE_MARGIN_BYTES
}
