package com.kazumaproject.markdownhelperkeyboard.translation

internal const val SOURCE_LIMIT = 180

/** Restrict context to the current line before the caret; never split an emoji at the limit. */
internal fun translationSource(beforeCursor: CharSequence?): String {
    val line = beforeCursor?.toString().orEmpty().substringAfterLast('\n').substringAfterLast('\r')
    val suffix = line.takeLast(SOURCE_LIMIT)
    return suffix.dropWhile { it.isLowSurrogate() }.trim()
}

/**
 * Direct entry must preserve the user's formatting. Send only the text itself to
 * the model, then put the original whitespace back around the translated result.
 */
internal data class DirectTranslationInput(
    val leadingWhitespace: String,
    val text: String,
    val trailingWhitespace: String,
) {
    fun withTranslation(translated: String): String =
        leadingWhitespace + translated.trim() + trailingWhitespace
}

internal fun directTranslationInput(beforeCursor: CharSequence?): DirectTranslationInput {
    val line = beforeCursor?.toString().orEmpty().substringAfterLast('\n').substringAfterLast('\r')
    val leading = line.takeWhile { it.isWhitespace() }
    val remainder = line.drop(leading.length)
    val trailing = remainder.takeLastWhile { it.isWhitespace() }
    val text = remainder.dropLast(trailing.length).takeLast(SOURCE_LIMIT)
        .dropWhile { it.isLowSurrogate() }
    return DirectTranslationInput(leading, text, trailing)
}
