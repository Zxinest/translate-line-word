package com.github.ahatem.qtranslate.core.main.mvi

import com.github.ahatem.qtranslate.api.language.LanguageCode
import kotlin.test.Test
import kotlin.test.assertEquals

class QuickTranslationDirectionTest {
    @Test
    fun `new selections alternate directions without using the previous result target`() {
        val chinese = LanguageCode.CHINESE_SIMPLIFIED
        val english = LanguageCode.ENGLISH
        assertEquals(english, quickTranslationTarget("你好，世界！", chinese))
        assertEquals(chinese, quickTranslationTarget("Hello, world!", english))
        assertEquals(chinese, quickTranslationTarget("東京へ行きます", chinese))
        assertEquals(chinese, quickTranslationTarget("한국어 문장", chinese))
        assertEquals(LanguageCode("fr"), quickTranslationTarget("你好", LanguageCode("fr")))
    }
}
