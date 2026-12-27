package com.kazumaproject.markdownhelperkeyboard.translation

internal const val SOURCE_LIMIT = 180

/** Restrict context to the current line before the caret; never split an emoji at the limit. */
internal fun translationSource(beforeCursor: CharSequence?): String {
    val line = beforeCursor?.toString().orEmpty().substringAfterLast('\n').substringAfterLast('\r')
    val suffix = line.takeLast(SOURCE_LIMIT)
    return suffix.dropWhile { it.isLowSurrogate() }.trim()
}
