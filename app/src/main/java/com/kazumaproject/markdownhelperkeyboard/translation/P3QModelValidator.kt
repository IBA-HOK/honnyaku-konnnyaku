package com.kazumaproject.markdownhelperkeyboard.translation

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bounds and metadata checks for microPLaMo `.p3q` model files.
 *
 * The native loader maps the file and computes tensor pointers from the header without
 * checking them against the mapped size. Every check here runs before the file can be
 * installed as `filesDir/translation.p3q`, so a rejected file can never reach the native
 * loader. The layout mirrors `plamo3_open` in the microPLaMo engine, including its
 * 64-byte alignment between tensors.
 */
internal object P3QModelValidator {

    const val HEADER_SIZE = 192
    const val HEADER_FIELDS_SIZE = 132
    const val MIN_FILE_SIZE = 192L
    const val MAX_MODEL_BYTES = 512L * 1024L * 1024L

    private const val MIN_TOKENIZER_BYTES = 4L + 256L * 4L
    private const val MAX_TOKENIZER_BYTES = 8L * 1024L * 1024L
    private const val MAX_TOKEN_SCORE = 1e8f

    // PLaMo 3 Translate 0.8B architecture (microPLaMo). Only the vocabulary size may be
    // smaller than the original model because compress presets prune it.
    private const val MODEL_HIDDEN_SIZE = 1_536L
    private const val MODEL_INTERMEDIATE_SIZE = 6_144L
    private const val MODEL_NUM_LAYERS = 16L
    private const val MODEL_NUM_HEADS = 16L
    private const val MODEL_NUM_KV_HEADS = 1L
    private const val MODEL_HEAD_DIM = 128L
    private const val MODEL_WINDOW_SIZE = 2_048L
    private const val MODEL_SWA_PATTERN = 8L
    private const val MODEL_MAX_VOCAB_SIZE = 107_520L

    private val MAGIC = byteArrayOf(0x50, 0x4C, 0x41, 0x4D, 0x4F, 0x33, 0x4E, 0x00)

    private const val OFFSET_VERSION = 8
    private const val OFFSET_VOCAB_SIZE = 12
    private const val OFFSET_HIDDEN_SIZE = 16
    private const val OFFSET_INTERMEDIATE_SIZE = 20
    private const val OFFSET_NUM_LAYERS = 24
    private const val OFFSET_NUM_HEADS = 28
    private const val OFFSET_NUM_KV_HEADS = 32
    private const val OFFSET_HEAD_DIM = 36
    private const val OFFSET_WINDOW_SIZE = 40
    private const val OFFSET_SWA_PATTERN = 44
    private const val OFFSET_QTYPE_EMBED = 92
    private const val OFFSET_QTYPE_ATTN = 96
    private const val OFFSET_QTYPE_MLP = 100
    private const val OFFSET_QTYPE_HEAD = 104
    private const val OFFSET_TOKENIZER_OFFSET = 108
    private const val OFFSET_TOKENIZER_SIZE = 116
    private const val OFFSET_WEIGHTS_OFFSET = 124

    data class ModelInfo(
        val vocabSize: Int,
        val hiddenSize: Int,
        val intermediateSize: Int,
        val numLayers: Int,
        val numHeads: Int,
        val numKvHeads: Int,
        val headDim: Int,
        val windowSize: Int,
        val swaPattern: Int,
        val tokenizerOffset: Long,
        val tokenizerSize: Long,
        val weightsOffset: Long,
        /** Minimum file size that covers every tensor read by the native loader. */
        val expectedFileSize: Long,
    )

    sealed interface Result {
        data class Valid(val info: ModelInfo) : Result
        data class Invalid(val reason: Reason, val detail: String) : Result
    }

    enum class Reason {
        FILE_TOO_SMALL,
        FILE_TOO_LARGE,
        NOT_P3Q,
        UNSUPPORTED_VERSION,
        INVALID_HEADER,
        INVALID_LAYOUT,
        INVALID_TOKENIZER,
        UNSUPPORTED_MODEL,
        SIZE_MISMATCH,
    }

    /**
     * Validates a header read from the start of the file.
     *
     * @param sourceSize size reported by the content provider, or null when unknown. When
     * present it must cover the tensor layout and stay within [MAX_MODEL_BYTES].
     */
    fun validateHeader(header: ByteArray, sourceSize: Long? = null): Result {
        if (header.size < HEADER_SIZE) {
            return Result.Invalid(Reason.FILE_TOO_SMALL, "headerBytes=${header.size}")
        }
        if (sourceSize != null) {
            if (sourceSize < MIN_FILE_SIZE) {
                return Result.Invalid(Reason.FILE_TOO_SMALL, "sourceSize=$sourceSize")
            }
            if (sourceSize > MAX_MODEL_BYTES) {
                return Result.Invalid(Reason.FILE_TOO_LARGE, "sourceSize=$sourceSize")
            }
        }
        return try {
            val info = parseHeader(header)
            if (sourceSize != null && sourceSize != info.expectedFileSize) {
                Result.Invalid(
                    Reason.SIZE_MISMATCH,
                    "sourceSize=$sourceSize expected=${info.expectedFileSize}",
                )
            } else {
                Result.Valid(info)
            }
        } catch (rejected: Rejected) {
            Result.Invalid(rejected.reason, rejected.message ?: rejected.reason.name)
        }
    }

    /**
     * Fully validates a file that is about to be installed or is already installed:
     * header, minimum size, tensor layout bounds, and the tokenizer record table.
     */
    fun validateFile(file: File): Result {
        if (!file.isFile) {
            return Result.Invalid(Reason.FILE_TOO_SMALL, "not a regular file")
        }
        val length = try {
            file.length()
        } catch (_: SecurityException) {
            return Result.Invalid(Reason.FILE_TOO_SMALL, "cannot read file length")
        }
        if (length < MIN_FILE_SIZE) {
            return Result.Invalid(Reason.FILE_TOO_SMALL, "length=$length")
        }
        if (length > MAX_MODEL_BYTES) {
            return Result.Invalid(Reason.FILE_TOO_LARGE, "length=$length")
        }
        val header = try {
            readHeader(file)
        } catch (_: IOException) {
            return Result.Invalid(Reason.INVALID_HEADER, "failed to read header")
        } ?: return Result.Invalid(Reason.FILE_TOO_SMALL, "incomplete header")
        val headerResult = validateHeader(header, length)
        if (headerResult is Result.Invalid) return headerResult
        val info = (headerResult as Result.Valid).info
        return try {
            validateTokenizer(file, info)
            Result.Valid(info)
        } catch (rejected: Rejected) {
            Result.Invalid(rejected.reason, rejected.message ?: rejected.reason.name)
        } catch (_: IOException) {
            Result.Invalid(Reason.INVALID_TOKENIZER, "failed to read tokenizer")
        }
    }

    private fun readHeader(file: File): ByteArray? {
        val header = ByteArray(HEADER_SIZE)
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < header.size) {
                val read = input.read(header, offset, header.size - offset)
                if (read < 0) return null
                if (read > 0) offset += read
            }
        }
        return header
    }

    private fun parseHeader(header: ByteArray): ModelInfo {
        for (index in MAGIC.indices) {
            if (header[index] != MAGIC[index]) {
                reject(Reason.NOT_P3Q, "unexpected magic")
            }
        }
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val version = buffer.getInt(OFFSET_VERSION)
        if (version != 1) {
            reject(Reason.UNSUPPORTED_VERSION, "version=$version")
        }

        val vocabSize = buffer.u32(OFFSET_VOCAB_SIZE)
        if (vocabSize <= 0L || vocabSize > MODEL_MAX_VOCAB_SIZE) {
            reject(Reason.UNSUPPORTED_MODEL, "vocabSize=$vocabSize")
        }
        val hiddenSize = buffer.u32(OFFSET_HIDDEN_SIZE)
        if (hiddenSize != MODEL_HIDDEN_SIZE) {
            reject(Reason.UNSUPPORTED_MODEL, "hiddenSize=$hiddenSize")
        }
        val intermediateSize = buffer.u32(OFFSET_INTERMEDIATE_SIZE)
        if (intermediateSize != MODEL_INTERMEDIATE_SIZE) {
            reject(Reason.UNSUPPORTED_MODEL, "intermediateSize=$intermediateSize")
        }
        val numLayers = buffer.u32(OFFSET_NUM_LAYERS)
        if (numLayers != MODEL_NUM_LAYERS) {
            reject(Reason.UNSUPPORTED_MODEL, "numLayers=$numLayers")
        }
        val numHeads = buffer.u32(OFFSET_NUM_HEADS)
        if (numHeads != MODEL_NUM_HEADS) {
            reject(Reason.UNSUPPORTED_MODEL, "numHeads=$numHeads")
        }
        val numKvHeads = buffer.u32(OFFSET_NUM_KV_HEADS)
        if (numKvHeads != MODEL_NUM_KV_HEADS) {
            reject(Reason.UNSUPPORTED_MODEL, "numKvHeads=$numKvHeads")
        }
        val headDim = buffer.u32(OFFSET_HEAD_DIM)
        if (headDim != MODEL_HEAD_DIM) {
            reject(Reason.UNSUPPORTED_MODEL, "headDim=$headDim")
        }
        val windowSize = buffer.u32(OFFSET_WINDOW_SIZE)
        if (windowSize != MODEL_WINDOW_SIZE) {
            reject(Reason.UNSUPPORTED_MODEL, "windowSize=$windowSize")
        }
        val swaPattern = buffer.u32(OFFSET_SWA_PATTERN)
        if (swaPattern != MODEL_SWA_PATTERN) {
            reject(Reason.UNSUPPORTED_MODEL, "swaPattern=$swaPattern")
        }

        val qtypeEmbed = qtype(buffer, OFFSET_QTYPE_EMBED, "embed")
        val qtypeAttn = qtype(buffer, OFFSET_QTYPE_ATTN, "attn")
        val qtypeMlp = qtype(buffer, OFFSET_QTYPE_MLP, "mlp")
        val qtypeHead = qtype(buffer, OFFSET_QTYPE_HEAD, "head")

        val tokenizerOffset = buffer.getLong(OFFSET_TOKENIZER_OFFSET)
        val tokenizerSize = buffer.getLong(OFFSET_TOKENIZER_SIZE)
        val weightsOffset = buffer.getLong(OFFSET_WEIGHTS_OFFSET)
        if (tokenizerOffset < HEADER_FIELDS_SIZE) {
            reject(Reason.INVALID_HEADER, "tokenizerOffset=$tokenizerOffset")
        }
        if (tokenizerSize < MIN_TOKENIZER_BYTES) {
            reject(Reason.INVALID_TOKENIZER, "tokenizerSize=$tokenizerSize")
        }
        if (tokenizerSize > MAX_TOKENIZER_BYTES) {
            reject(Reason.INVALID_TOKENIZER, "tokenizerSize=$tokenizerSize")
        }
        if (weightsOffset < HEADER_FIELDS_SIZE || weightsOffset > MAX_MODEL_BYTES) {
            reject(Reason.INVALID_LAYOUT, "weightsOffset=$weightsOffset")
        }
        val tokenizerEnd = add(tokenizerOffset, tokenizerSize)
        if (tokenizerEnd > weightsOffset) {
            reject(
                Reason.INVALID_LAYOUT,
                "tokenizerEnd=$tokenizerEnd > weightsOffset=$weightsOffset",
            )
        }

        val qdim = multiply(numHeads, headDim)
        val qkvDim = add(qdim, multiply(2L, headDim))

        var offset = align64(weightsOffset)
        fun take(bytes: Long) {
            if (bytes < 0L) {
                reject(Reason.INVALID_LAYOUT, "negative tensor size")
            }
            offset = align64(offset)
            if (offset > MAX_MODEL_BYTES || bytes > MAX_MODEL_BYTES - offset) {
                reject(Reason.INVALID_LAYOUT, "tensor layout exceeds maximum model size")
            }
            offset += bytes
        }

        // Same tensor order as plamo3_open: embeddings, all layers, final norm, lm_head.
        take(multiply(vocabSize, rowBytes(hiddenSize, qtypeEmbed)))
        repeat(numLayers.toInt()) {
            take(multiply(hiddenSize, 4L))
            take(multiply(headDim, 4L))
            take(multiply(headDim, 4L))
            take(multiply(qkvDim, rowBytes(hiddenSize, qtypeAttn)))
            take(multiply(hiddenSize, rowBytes(qdim, qtypeAttn)))
            take(multiply(hiddenSize, 4L))
            take(multiply(hiddenSize, 4L))
            take(multiply(multiply(intermediateSize, 2L), rowBytes(hiddenSize, qtypeMlp)))
            take(multiply(hiddenSize, rowBytes(intermediateSize, qtypeMlp)))
            take(multiply(hiddenSize, 4L))
        }
        take(multiply(hiddenSize, 4L))
        take(multiply(vocabSize, rowBytes(hiddenSize, qtypeHead)))

        return ModelInfo(
            vocabSize = vocabSize.toInt(),
            hiddenSize = hiddenSize.toInt(),
            intermediateSize = intermediateSize.toInt(),
            numLayers = numLayers.toInt(),
            numHeads = numHeads.toInt(),
            numKvHeads = numKvHeads.toInt(),
            headDim = headDim.toInt(),
            windowSize = windowSize.toInt(),
            swaPattern = swaPattern.toInt(),
            tokenizerOffset = tokenizerOffset,
            tokenizerSize = tokenizerSize,
            weightsOffset = weightsOffset,
            expectedFileSize = offset,
        )
    }

    private fun validateTokenizer(file: File, info: ModelInfo) {
        if (info.tokenizerOffset + info.tokenizerSize > file.length()) {
            reject(Reason.INVALID_TOKENIZER, "tokenizer region outside file")
        }
        val stream = FileInputStream(file)
        try {
            stream.channel.position(info.tokenizerOffset)
            BufferedInputStream(stream, 64 * 1024).use { input ->
                val reader = BlobReader(input, info.tokenizerSize)
                val count = reader.readUInt32()
                if (count <= 0L || count > MODEL_MAX_VOCAB_SIZE || count != info.vocabSize.toLong()) {
                    reject(Reason.INVALID_TOKENIZER, "tokenizerCount=$count vocab=${info.vocabSize}")
                }
                repeat(256) {
                    val byteToken = reader.readInt32()
                    if (byteToken < 0 || byteToken >= info.vocabSize) {
                        reject(Reason.INVALID_TOKENIZER, "byteTokenId=$byteToken")
                    }
                }
                repeat(count.toInt()) {
                    val score = reader.readFloat()
                    if (!score.isFinite() || kotlin.math.abs(score) > MAX_TOKEN_SCORE) {
                        reject(Reason.INVALID_TOKENIZER, "invalid token score")
                    }
                    val length = reader.readUInt16()
                    val flags = reader.readUInt8()
                    reader.readUInt8() // reserved padding byte
                    if (flags > 2) {
                        reject(Reason.INVALID_TOKENIZER, "tokenFlags=$flags")
                    }
                    reader.skipFully(length.toLong())
                }
                if (reader.remaining != 0L) {
                    reject(Reason.INVALID_TOKENIZER, "trailing tokenizer bytes=${reader.remaining}")
                }
            }
        } finally {
            if (stream.channel.isOpen) runCatching { stream.close() }
        }
    }

    private fun qtype(buffer: ByteBuffer, offset: Int, name: String): Int {
        val raw = buffer.u32(offset)
        if (raw !in 0L..3L) {
            reject(Reason.INVALID_HEADER, "$name qtype=$raw")
        }
        return raw.toInt()
    }

    /** Row size in bytes for a quantized `rows x cols` matrix, matching native `row_bytes`. */
    private fun rowBytes(cols: Long, qtype: Int): Long = when (qtype) {
        0, 3 -> {
            if (cols % 32L != 0L) reject(Reason.INVALID_HEADER, "cols=$cols not divisible by 32")
            multiply(cols / 32L, 18L)
        }
        1 -> {
            if (cols % 32L != 0L) reject(Reason.INVALID_HEADER, "cols=$cols not divisible by 32")
            multiply(cols / 32L, 14L)
        }
        2 -> {
            if (cols % 64L != 0L) reject(Reason.INVALID_HEADER, "cols=$cols not divisible by 64")
            multiply(cols / 64L, 20L)
        }
        else -> reject(Reason.INVALID_HEADER, "unknown qtype=$qtype")
    }

    private fun align64(value: Long): Long = (value + 63L) and -64L

    private fun multiply(first: Long, second: Long): Long {
        if (first < 0L || second < 0L || (first != 0L && second > Long.MAX_VALUE / first)) {
            reject(Reason.INVALID_LAYOUT, "layout overflow")
        }
        return first * second
    }

    private fun add(first: Long, second: Long): Long {
        if (first < 0L || second < 0L || first > Long.MAX_VALUE - second) {
            reject(Reason.INVALID_LAYOUT, "layout overflow")
        }
        return first + second
    }

    private fun reject(reason: Reason, detail: String): Nothing {
        throw Rejected(reason, detail)
    }

    private fun ByteBuffer.u32(offset: Int): Long =
        getInt(offset).toLong() and 0xFFFF_FFFFL

    private class Rejected(val reason: Reason, message: String) : Exception(message)

    /** Reads only the declared tokenizer blob, never past its `remaining` budget. */
    private class BlobReader(
        private val input: InputStream,
        size: Long,
    ) {
        var remaining: Long = size
            private set
        private val scratch = ByteArray(8)

        fun readUInt8(): Int {
            readInto(1)
            return scratch[0].toInt() and 0xFF
        }

        fun readUInt16(): Int {
            readInto(2)
            return (scratch[0].toInt() and 0xFF) or ((scratch[1].toInt() and 0xFF) shl 8)
        }

        fun readInt32(): Int {
            readInto(4)
            return (scratch[0].toInt() and 0xFF) or
                ((scratch[1].toInt() and 0xFF) shl 8) or
                ((scratch[2].toInt() and 0xFF) shl 16) or
                ((scratch[3].toInt() and 0xFF) shl 24)
        }

        fun readUInt32(): Long = readInt32().toLong() and 0xFFFF_FFFFL

        fun readFloat(): Float = Float.fromBits(readInt32())

        fun skipFully(count: Long) {
            if (count < 0L || remaining < count) {
                reject(Reason.INVALID_TOKENIZER, "tokenizer record exceeds blob")
            }
            var left = count
            while (left > 0L) {
                val skipped = input.skip(left)
                if (skipped > 0L) {
                    left -= skipped
                    continue
                }
                if (input.read() < 0) {
                    reject(Reason.INVALID_TOKENIZER, "truncated tokenizer blob")
                }
                left -= 1L
            }
            remaining -= count
        }

        private fun readInto(count: Int) {
            if (count < 0 || remaining < count) {
                reject(Reason.INVALID_TOKENIZER, "tokenizer record exceeds blob")
            }
            var offset = 0
            while (offset < count) {
                val read = input.read(scratch, offset, count - offset)
                if (read < 0) {
                    reject(Reason.INVALID_TOKENIZER, "truncated tokenizer blob")
                }
                if (read > 0) offset += read
            }
            remaining -= count
        }
    }
}
