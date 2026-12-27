package com.kazumaproject.markdownhelperkeyboard.translation

import org.junit.Assert.assertEquals
import org.junit.Test

class TranslationSourceTest {
    @Test fun readsOnlyCurrentLine() {
        assertEquals("今日は晴れ", translationSource("前の段落\r\n 今日は晴れ "))
        assertEquals("", translationSource("翻訳しない\n"))
        assertEquals("", translationSource(null))
    }

    @Test fun boundedContextDoesNotExposeSplitSurrogate() {
        val tail = "あ".repeat(SOURCE_LIMIT - 1)
        assertEquals(tail, translationSource("前😀$tail"))
        assertEquals("日$tail", translationSource("前日$tail"))
    }
}
