package com.github.ahatem.qtranslate.ui.swing.shared.widgets

import com.github.ahatem.qtranslate.api.language.LanguageCode
import kotlin.test.Test
import kotlin.test.assertEquals

class CompactLanguageNameTest {
    @Test
    fun `compact picker distinguishes scripts and follows the interface locale`() {
        val ui = LanguageCode("zh-CN")
        assertEquals("简中", compactLanguageName(LanguageCode.CHINESE_SIMPLIFIED, ui))
        assertEquals("繁中", compactLanguageName(LanguageCode.CHINESE_TRADITIONAL, ui))
        assertEquals("自动", compactLanguageName(LanguageCode.AUTO, ui))
        assertEquals("自動", compactLanguageName(LanguageCode.AUTO, LanguageCode("zh-TW")))
        assertEquals("ZH-CN", compactLanguageName(LanguageCode.CHINESE_SIMPLIFIED, LanguageCode.ENGLISH))
        assertEquals("ZH-TW", compactLanguageName(LanguageCode.CHINESE_TRADITIONAL, LanguageCode.ENGLISH))
    }
}
