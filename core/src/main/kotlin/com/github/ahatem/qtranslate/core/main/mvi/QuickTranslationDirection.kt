package com.github.ahatem.qtranslate.core.main.mvi

import com.github.ahatem.qtranslate.api.language.LanguageCode

/** Resolve the target for a new selection without changing the stored preference. */
internal fun quickTranslationTarget(
    text: String,
    preferred: LanguageCode,
    source: LanguageCode = LanguageCode.AUTO
): LanguageCode {
    // Keep explicitly chosen third-language destinations.
    if (preferred != LanguageCode.ENGLISH && !preferred.tag.startsWith("zh")) return preferred
    val chineseTarget = preferred.takeIf { it.tag.startsWith("zh") } ?: LanguageCode.CHINESE_SIMPLIFIED
    if (source != LanguageCode.AUTO) return if (source.tag.startsWith("zh")) LanguageCode.ENGLISH else chineseTarget

    var han = 0
    var otherLetters = 0
    val points = text.codePoints().iterator()
    while (points.hasNext()) {
        val point = points.nextInt()
        if (!Character.isLetter(point)) continue
        when (Character.UnicodeScript.of(point)) {
            Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.HANGUL -> return chineseTarget
            Character.UnicodeScript.HAN -> han++
            else -> otherLetters++
        }
    }
    if (han > 0 && han >= otherLetters) return LanguageCode.ENGLISH
    return chineseTarget
}
