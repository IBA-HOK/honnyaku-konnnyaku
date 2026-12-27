package com.kazumaproject.markdownhelperkeyboard.translation

/**
 * Extracts the Japanese or ASCII word span around a tapped cursor position so
 * Mac-style tap-to-reconvert can replace only the mistyped/misconverted word.
 */
internal object TapWordExtractor {

    data class WordSpan(
        val word: String,
        val deleteBefore: Int,
        val deleteAfter: Int,
    )

    private enum class CharKind {
        KANJI,
        KATAKANA,
        HIRAGANA,
        ASCII_WORD,
        OTHER,
    }

    fun extractAroundCursor(beforeCursor: String, afterCursor: String): WordSpan? {
        if (beforeCursor.isEmpty() && afterCursor.isEmpty()) return null

        val beforeKind = beforeCursor.lastOrNull()?.let(::classify) ?: CharKind.OTHER
        val afterKind = afterCursor.firstOrNull()?.let(::classify) ?: CharKind.OTHER

        // Avoid popping up when tapping at the very end of text to continue typing.
        if (afterCursor.isEmpty()) return null

        val targetKind = when {
            afterKind != CharKind.OTHER -> afterKind
            beforeKind != CharKind.OTHER -> beforeKind
            else -> return null
        }

        var leftCount = 0
        if (beforeKind == targetKind) {
            var i = beforeCursor.length - 1
            while (i >= 0 && matchesKind(beforeCursor[i], targetKind)) {
                leftCount++
                i--
            }
        }

        var rightCount = 0
        if (afterKind == targetKind) {
            var i = 0
            while (i < afterCursor.length && matchesKind(afterCursor[i], targetKind)) {
                rightCount++
                i++
            }
        }

        val word = beforeCursor.takeLast(leftCount) + afterCursor.take(rightCount)
        if (word.isEmpty() || word.length > MAX_WORD_LENGTH) return null
        return WordSpan(
            word = word,
            deleteBefore = leftCount,
            deleteAfter = rightCount,
        )
    }

    fun isPureHiragana(text: String): Boolean =
        text.isNotEmpty() && text.all { classify(it) == CharKind.HIRAGANA }

    fun katakanaToHiragana(text: String): String = buildString(text.length) {
        for (ch in text) {
            if (ch in '\u30A1'..'\u30F6') {
                append((ch.code - 0x60).toChar())
            } else {
                append(ch)
            }
        }
    }

    private fun matchesKind(ch: Char, kind: CharKind): Boolean {
        if (ch == 'ー' && (kind == CharKind.KATAKANA || kind == CharKind.HIRAGANA)) {
            return true
        }
        return classify(ch) == kind
    }

    private fun classify(ch: Char): CharKind = when {
        ch == '々' || ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' -> CharKind.KANJI
        ch in '\u30A1'..'\u30FA' || ch == 'ー' -> CharKind.KATAKANA
        ch in '\u3041'..'\u3096' -> CharKind.HIRAGANA
        ch.isLetterOrDigit() -> CharKind.ASCII_WORD
        else -> CharKind.OTHER
    }

    private const val MAX_WORD_LENGTH = 20
}
