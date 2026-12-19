package com.roubao.autopilot.voice

import android.icu.text.Transliterator
import android.util.Log
import java.text.Normalizer
import java.util.Locale

/**
 * 唤醒词匹配：允许同音字/近音字，例如“小灵”可以匹配 ASR 输出的“小玲”“晓灵”。
 *
 * 使用 Android 自带的 ICU Han-Latin 转写把汉字转为无音调拼音后比较前缀，
 * 因此不需要引入第三方拼音库；英文/数字按大小写不敏感匹配。
 */
object WakeWordMatcher {
    private const val TAG = "WakeWordMatcher"

    private val hanToLatin: Transliterator? by lazy {
        try {
            Transliterator.getInstance("Han-Latin")
        } catch (e: Exception) {
            Log.e(TAG, "Han-Latin transliterator unavailable, fallback to exact match", e)
            null
        }
    }

    data class Match(val command: String)

    /**
     * 判断 [text] 是否以 [wakeWord]（按拼音容错）开头。
     *
     * @return 匹配成功时返回 [Match]，其中 command 为唤醒词之后的指令文本；
     *         只有唤醒词时 command 为空字符串。不匹配返回 null。
     */
    fun match(text: String, wakeWord: String): Match? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null

        val wakeChars = wakeWord.filter { it.isLetterOrDigit() }
        if (wakeChars.isEmpty()) return null
        val targetPinyin = toPinyin(wakeChars)
        if (targetPinyin.isEmpty()) return null

        // 取转写文本开头与唤醒词等长的有效字符（跳过前导标点/空白）
        val indices = ArrayList<Int>(wakeChars.length)
        for ((index, ch) in trimmed.withIndex()) {
            if (ch.isLetterOrDigit()) {
                indices.add(index)
                if (indices.size == wakeChars.length) break
            }
        }
        if (indices.size < wakeChars.length) return null

        val prefix = buildString {
            indices.forEach { append(trimmed[it]) }
        }
        val prefixPinyin = toPinyin(prefix)
        val matched = if (hanToLatin != null) {
            prefixPinyin == targetPinyin
        } else {
            prefix.lowercase(Locale.ROOT) == wakeChars.lowercase(Locale.ROOT)
        }
        if (!matched) return null

        val endIndex = indices.last() + 1
        val remainder = trimmed.substring(endIndex).dropWhile { !it.isLetterOrDigit() }.trim()
        return Match(remainder)
    }

    private fun toPinyin(text: String): String {
        val transliterator = hanToLatin
        val source = if (transliterator != null) {
            try {
                synchronized(transliterator) {
                    transliterator.transliterate(text)
                }
            } catch (e: Exception) {
                text
            }
        } else {
            text
        }
        val decomposed = Normalizer.normalize(source, Normalizer.Form.NFD)
        val out = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) continue
            if (ch.isLetterOrDigit()) {
                out.append(ch.lowercaseChar())
            }
        }
        return out.toString()
    }
}
