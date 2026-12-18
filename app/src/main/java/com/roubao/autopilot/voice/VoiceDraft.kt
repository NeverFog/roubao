package com.roubao.autopilot.voice

/**
 * 语音识别结果是持续修订的文本。用户手动编辑输入框后，
 * 迟到的识别结果不应覆盖已修改的内容。
 */
class VoiceDraft {
    private var base = ""
    private var last = ""
    private var manuallyEdited = false

    fun begin(current: String) {
        base = current
        last = current
        manuallyEdited = false
    }

    fun update(transcript: String, current: String): String {
        if (transcript.isEmpty()) return current
        if (current != last) manuallyEdited = true
        if (manuallyEdited) return current
        val separator = if (base.isEmpty() || base.endsWith(" ") || base.endsWith("\n")) "" else " "
        last = base + separator + transcript
        return last
    }

    fun reset() {
        base = ""
        last = ""
        manuallyEdited = false
    }
}
