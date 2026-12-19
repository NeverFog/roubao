package com.roubao.autopilot.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * 本地语音播报（语义输出），使用系统 TextToSpeech 引擎。
 * 唤醒确认、解析到指令时播报“好的，准备……”，打断时播报“好的，已停止”。
 */
object SpeechOutput {
    private const val TAG = "SpeechOutput"
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pendingText: String? = null

    fun warmUp(context: Context) {
        if (tts != null) return
        val appContext = context.applicationContext
        val engine = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val current = tts
                if (current != null) {
                    val lang = current.setLanguage(Locale.SIMPLIFIED_CHINESE)
                    if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                        Log.w(TAG, "Chinese TTS unavailable (result=$lang), fallback to default locale")
                        current.setLanguage(Locale.getDefault())
                    }
                    current.setSpeechRate(1.05f)
                    ready = true
                    pendingText?.let { text ->
                        pendingText = null
                        speakText(text)
                    }
                }
            } else {
                Log.e(TAG, "TextToSpeech init failed: $status")
            }
        }
        tts = engine
    }

    fun speak(context: Context, text: String) {
        if (text.isBlank()) return
        if (tts == null) {
            pendingText = text
            warmUp(context)
            return
        }
        if (!ready) {
            pendingText = text
            return
        }
        speakText(text)
    }

    private fun speakText(text: String) {
        val engine = tts ?: return
        try {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "roubao-${System.currentTimeMillis()}")
        } catch (e: Exception) {
            Log.e(TAG, "speak failed", e)
        }
    }

    fun stop() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    fun release() {
        pendingText = null
        ready = false
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}
