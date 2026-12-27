package com.kazumaproject.markdownhelperkeyboard.translation

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class P3QModelValidatorTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** Vocabulary and quantization vary by compression preset; architecture does not. */
    private data class Shape(
        val vocab: Int = 107_520,
        val qEmbed: Int = 0,
        val qAttn: Int = 3,
        val qMlp: Int = 3,
        val qHead: Int = 3,
    )

    private data class Fixture(
        val shape: Shape,
        val header: ByteArray,
        val tokenizerOffset: Long,
        val weightsOffset: Long,
        val expectedSize: Long,
    )

    @Test
    fun fullSizeLayoutMatchesRealMicroPlamo0_8bModel() {
        val header = buildHeader(
            Shape(),
            tokenizerOffset = 192,
            tokenizerSize = 1_722_505,
            weightsOffset = 1_722_752,
        )
        val result = P3QModelValidator.validateHeader(header)
        assertTrue(result is P3QModelValidator.Result.Valid)
        val info = (result as P3QModelValidator.Result.Valid).info
        assertEquals(107_520, info.vocabSize)
        assertEquals(1_536, info.hiddenSize)
        assertEquals(6_144, info.intermediateSize)
        assertEquals(16, info.numLayers)
        assertEquals(16, info.numHeads)
        assertEquals(1, info.numKvHeads)
        assertEquals(128, info.headDim)
        assertEquals(2_048, info.windowSize)
        assertEquals(8, info.swaPattern)
        assertEquals(502_899_072L, info.expectedFileSize)
    }

    @Test
    fun validModelPassesHeaderAndFileValidation() {
        val file = temporaryFolder.newFile("valid.p3q")
        val fixture = writeValidModel(file)

        val headerResult = P3QModelValidator.validateHeader(fixture.header, file.length())
        assertTrue(headerResult is P3QModelValidator.Result.Valid)
        val info = (headerResult as P3QModelValidator.Result.Valid).info
        assertEquals(fixture.expectedSize, info.expectedFileSize)
        assertEquals(fixture.shape.vocab, info.vocabSize)

        val fileResult = P3QModelValidator.validateFile(file)
        assertTrue(fileResult is P3QModelValidator.Result.Valid)
        assertEquals(
            fixture.expectedSize,
            (fileResult as P3QModelValidator.Result.Valid).info.expectedFileSize,
        )
    }

    @Test
    fun q2ModelAcceptsTheSame0_8bArchitecture() {
        val header = buildHeader(
            Shape(qEmbed = 2, qAttn = 2, qMlp = 2, qHead = 2),
            tokenizerOffset = 192,
            tokenizerSize = 1_722_505,
            weightsOffset = 1_722_752,
        )
        val result = P3QModelValidator.validateHeader(header)
        assertTrue(result is P3QModelValidator.Result.Valid)
        assertTrue(
            (result as P3QModelValidator.Result.Valid).info.expectedFileSize <
                P3QModelValidator.MAX_MODEL_BYTES,
        )
    }

    @Test
    fun rejectsWrongMagicAndVersion() {
        val header = realHeader()
        val wrongMagic = header.copyOf().also { it[0] = 0x51.toByte() }
        assertInvalid(
            P3QModelValidator.validateHeader(wrongMagic),
            P3QModelValidator.Reason.NOT_P3Q,
        )
        val wrongVersion = header.copyOf().also { bytes ->
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 2)
        }
        assertInvalid(
            P3QModelValidator.validateHeader(wrongVersion),
            P3QModelValidator.Reason.UNSUPPORTED_VERSION,
        )
    }

    @Test
    fun rejectsArchitectureThatIsNotPLaMo3Translate0_8b() {
        val header = realHeader()
        fun mutated(offset: Int, value: Int) = header.copyOf().also { bytes ->
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
        }

        assertInvalid(
            P3QModelValidator.validateHeader(mutated(12, 107_521)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutated(16, 1_024)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutated(20, 4_096)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutated(24, 8)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutated(28, 8)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutated(32, 2)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutated(36, 64)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutated(40, 1_024)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutated(44, 4)),
            P3QModelValidator.Reason.UNSUPPORTED_MODEL,
        )
    }

    @Test
    fun rejectsInvalidQuantizationType() {
        val header = realHeader()
        val mutated = header.copyOf().also { bytes ->
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(92, 4)
        }
        assertInvalid(
            P3QModelValidator.validateHeader(mutated),
            P3QModelValidator.Reason.INVALID_HEADER,
        )
    }

    @Test
    fun rejectsInvalidTokenizerAndLayoutOffsets() {
        val fixture = Fixture(Shape(), realHeader(), 192, 1_722_752, 502_899_072L)
        fun mutatedLong(offset: Int, value: Long) = fixture.header.copyOf().also { bytes ->
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putLong(offset, value)
        }

        assertInvalid(
            P3QModelValidator.validateHeader(
                mutatedLong(116, fixture.weightsOffset - fixture.tokenizerOffset + 1),
            ),
            P3QModelValidator.Reason.INVALID_LAYOUT,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutatedLong(116, 1024)),
            P3QModelValidator.Reason.INVALID_TOKENIZER,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(mutatedLong(116, 9L * 1024L * 1024L)),
            P3QModelValidator.Reason.INVALID_TOKENIZER,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(
                mutatedLong(124, P3QModelValidator.MAX_MODEL_BYTES + 1),
            ),
            P3QModelValidator.Reason.INVALID_LAYOUT,
        )
    }

    @Test
    fun rejectsSourceSizeThatDoesNotMatchTheComputedLayout() {
        val header = realHeader()
        val expected = 502_899_072L
        assertInvalid(
            P3QModelValidator.validateHeader(header, expected - 1),
            P3QModelValidator.Reason.SIZE_MISMATCH,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(header, expected + 1),
            P3QModelValidator.Reason.SIZE_MISMATCH,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(header, 100),
            P3QModelValidator.Reason.FILE_TOO_SMALL,
        )
        assertInvalid(
            P3QModelValidator.validateHeader(
                header,
                P3QModelValidator.MAX_MODEL_BYTES + 1,
            ),
            P3QModelValidator.Reason.FILE_TOO_LARGE,
        )
    }

    @Test
    fun rejectsTruncatedFiles() {
        val short = temporaryFolder.newFile("short.p3q").apply { writeBytes(ByteArray(100)) }
        assertInvalid(
            P3QModelValidator.validateFile(short),
            P3QModelValidator.Reason.FILE_TOO_SMALL,
        )

        val truncated = temporaryFolder.newFile("truncated.p3q")
        val fixture = writeValidModel(truncated)
        RandomAccessFile(truncated, "rw").use { it.setLength(fixture.expectedSize - 1) }
        assertInvalid(
            P3QModelValidator.validateFile(truncated),
            P3QModelValidator.Reason.SIZE_MISMATCH,
        )
    }

    @Test
    fun rejectsMalformedTokenizerRecords() {
        val file = temporaryFolder.newFile("tokenizer.p3q")
        val fixture = writeValidModel(file)
        val offset = fixture.tokenizerOffset
        val vocab = fixture.shape.vocab

        RandomAccessFile(file, "rw").use { it.writeAt(offset, leInt(vocab + 1)) }
        assertInvalid(P3QModelValidator.validateFile(file), P3QModelValidator.Reason.INVALID_TOKENIZER)
        RandomAccessFile(file, "rw").use { it.writeAt(offset, leInt(vocab)) }

        RandomAccessFile(file, "rw").use { it.writeAt(offset + 4, leInt(-1)) }
        assertInvalid(P3QModelValidator.validateFile(file), P3QModelValidator.Reason.INVALID_TOKENIZER)
        RandomAccessFile(file, "rw").use { it.writeAt(offset + 4, leInt(0)) }

        RandomAccessFile(file, "rw").use { it.writeAt(offset + 1034, byteArrayOf(3.toByte())) }
        assertInvalid(P3QModelValidator.validateFile(file), P3QModelValidator.Reason.INVALID_TOKENIZER)
        RandomAccessFile(file, "rw").use { it.writeAt(offset + 1034, byteArrayOf(2.toByte())) }

        RandomAccessFile(file, "rw").use {
            it.writeAt(offset + 1032, byteArrayOf(0xFF.toByte(), 0xFF.toByte()))
        }
        assertInvalid(P3QModelValidator.validateFile(file), P3QModelValidator.Reason.INVALID_TOKENIZER)
    }

    private fun realHeader(): ByteArray = buildHeader(
        Shape(),
        tokenizerOffset = 192,
        tokenizerSize = 1_722_505,
        weightsOffset = 1_722_752,
    )

    private fun assertInvalid(
        result: P3QModelValidator.Result,
        reason: P3QModelValidator.Reason,
    ) {
        assertTrue("Expected Invalid but was $result", result is P3QModelValidator.Result.Invalid)
        assertEquals(reason, (result as P3QModelValidator.Result.Invalid).reason)
    }

    private fun writeValidModel(
        file: File,
        shape: Shape = Shape(vocab = 32_000),
    ): Fixture {
        val blob = tokenizerBlob(shape.vocab)
        val tokenizerOffset = P3QModelValidator.HEADER_SIZE.toLong()
        val weightsOffset = align64(tokenizerOffset + blob.size)
        val header = buildHeader(
            shape,
            tokenizerOffset = tokenizerOffset,
            tokenizerSize = blob.size.toLong(),
            weightsOffset = weightsOffset,
        )
        val expectedSize = expectedSize(shape, weightsOffset)
        // Sparse file: only the header and tokenizer blob are physically written.
        RandomAccessFile(file, "rw").use { output ->
            output.setLength(expectedSize)
            output.seek(0)
            output.write(header)
            output.write(blob)
        }
        return Fixture(shape, header, tokenizerOffset, weightsOffset, expectedSize)
    }

    private fun buildHeader(
        shape: Shape,
        tokenizerOffset: Long,
        tokenizerSize: Long,
        weightsOffset: Long,
    ): ByteArray {
        val header = ByteArray(P3QModelValidator.HEADER_SIZE)
        val magic = byteArrayOf(0x50, 0x4C, 0x41, 0x4D, 0x4F, 0x33, 0x4E, 0x00)
        magic.copyInto(header)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(8, 1)
        buffer.putInt(12, shape.vocab)
        buffer.putInt(16, HIDDEN_SIZE.toInt())
        buffer.putInt(20, INTERMEDIATE_SIZE.toInt())
        buffer.putInt(24, NUM_LAYERS.toInt())
        buffer.putInt(28, NUM_HEADS.toInt())
        buffer.putInt(32, NUM_KV_HEADS.toInt())
        buffer.putInt(36, HEAD_DIM.toInt())
        buffer.putInt(40, WINDOW_SIZE.toInt())
        buffer.putInt(44, SWA_PATTERN.toInt())
        buffer.putFloat(48, 1e-5f)
        buffer.putFloat(52, 10_000f)
        buffer.putFloat(56, 1_000_000f)
        buffer.putFloat(60, 256f)
        buffer.putFloat(64, 4096f)
        buffer.putFloat(68, 32f)
        buffer.putFloat(72, 1f)
        buffer.putInt(76, 1)
        buffer.putInt(80, 2)
        buffer.putInt(84, 16)
        buffer.putInt(88, 3)
        buffer.putInt(92, shape.qEmbed)
        buffer.putInt(96, shape.qAttn)
        buffer.putInt(100, shape.qMlp)
        buffer.putInt(104, shape.qHead)
        buffer.putLong(108, tokenizerOffset)
        buffer.putLong(116, tokenizerSize)
        buffer.putLong(124, weightsOffset)
        return header
    }

    /** Minimal valid tokenizer: `vocab` records with zero-length byte-fallback pieces. */
    private fun tokenizerBlob(vocab: Int): ByteArray {
        val output = ByteArrayOutputStream()
        output.write(leInt(vocab))
        repeat(256) { index -> output.write(leInt(index % vocab)) }
        repeat(vocab) {
            output.write(leInt(java.lang.Float.floatToIntBits(-1f)))
            output.write(0)
            output.write(0)
            output.write(2)
            output.write(0)
        }
        return output.toByteArray()
    }

    private fun expectedSize(shape: Shape, weightsOffset: Long): Long {
        var offset = align64(weightsOffset)
        fun take(bytes: Long) {
            offset = align64(offset)
            offset += bytes
        }
        val qdim = NUM_HEADS * HEAD_DIM
        val qkvDim = qdim + 2L * HEAD_DIM
        fun rowBytes(cols: Long, qtype: Int): Long = when (qtype) {
            0, 3 -> (cols / 32L) * 18L
            1 -> (cols / 32L) * 14L
            2 -> (cols / 64L) * 20L
            else -> error("unexpected qtype $qtype")
        }

        take(shape.vocab * rowBytes(HIDDEN_SIZE, shape.qEmbed))
        repeat(NUM_LAYERS.toInt()) {
            take(HIDDEN_SIZE * 4L)
            take(HEAD_DIM * 4L)
            take(HEAD_DIM * 4L)
            take(qkvDim * rowBytes(HIDDEN_SIZE, shape.qAttn))
            take(HIDDEN_SIZE * rowBytes(qdim, shape.qAttn))
            take(HIDDEN_SIZE * 4L)
            take(HIDDEN_SIZE * 4L)
            take((INTERMEDIATE_SIZE * 2L) * rowBytes(HIDDEN_SIZE, shape.qMlp))
            take(HIDDEN_SIZE * rowBytes(INTERMEDIATE_SIZE, shape.qMlp))
            take(HIDDEN_SIZE * 4L)
        }
        take(HIDDEN_SIZE * 4L)
        take(shape.vocab * rowBytes(HIDDEN_SIZE, shape.qHead))
        return offset
    }

    private fun align64(value: Long): Long = (value + 63L) and -64L

    private fun leInt(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun RandomAccessFile.writeAt(offset: Long, bytes: ByteArray) {
        seek(offset)
        write(bytes)
    }

    private companion object {
        const val HIDDEN_SIZE = 1_536L
        const val INTERMEDIATE_SIZE = 6_144L
        const val NUM_LAYERS = 16L
        const val NUM_HEADS = 16L
        const val NUM_KV_HEADS = 1L
        const val HEAD_DIM = 128L
        const val WINDOW_SIZE = 2_048L
        const val SWA_PATTERN = 8L
    }
}
