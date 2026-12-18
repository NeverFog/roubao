package com.roubao.autopilot.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.roubao.autopilot.data.DEFAULT_WAKE_WORD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

private const val TAG = "VoiceController"
private const val SAMPLE_RATE = 16000
private const val READ_CHUNK_SIZE = 3200 // 100ms 的 16bit 单声道 PCM，便于及时响应停止
private const val CHUNK_DURATION_MS = 100L

// 本机能量 VAD 参数（连续唤醒模式）
private const val SPEECH_RMS_THRESHOLD = 700.0
private const val SILENCE_DURATION_MS = 1200L
private const val MIN_SPEECH_MS = 500L
private const val MAX_UTTERANCE_MS = 30_000L
private const val PRE_ROLL_CHUNKS = 3 // 约 300ms 前置音频，避免吃掉首字
private const val DEFAULT_FOLLOW_UP_MS = 10_000L

enum class VoiceState { IDLE, STARTING, RECORDING, TRANSCRIBING, WAKE_LISTENING, WAKE_FOLLOW_UP }

data class VoiceUiState(
    val state: VoiceState = VoiceState.IDLE,
    val partialText: String = "",
    val error: String? = null,
    val wakeModeActive: Boolean = false
)

/**
 * 麦克风录音 + 火山流式识别的统一控制器，支持两种模式：
 *
 * 1. 单次录音：IDLE -> STARTING -> RECORDING -> TRANSCRIBING -> IDLE，由 [finish] 返回最终文本。
 * 2. 语音唤醒连续监听：WAKE_LISTENING / WAKE_FOLLOW_UP，本机 VAD 分句，每句发给火山识别，
 *    命中唤醒词后通过 [onCommand] 回调指令；任务执行期间可 [pauseWake]。
 */
class VoiceController(context: Context) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = _state

    /** 唤醒模式下识别出指令时的回调，始终在主线程触发。 */
    var onCommand: ((String) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    // 单次录音状态
    private var session: VolcAsrSession? = null
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    @Volatile private var stopRequested = false
    @Volatile private var recordingId = 0L

    // 连续唤醒状态
    private var wakeModeActive = false
    private var wakePaused = false
    private var wakeApiKey = ""
    private var wakeWord = DEFAULT_WAKE_WORD
    private var followUpWindowMs = DEFAULT_FOLLOW_UP_MS
    @Volatile private var wakeStopRequested = false
    @Volatile private var wakeGeneration = 0L
    @Volatile private var wakeSession: VolcAsrSession? = null
    private var wakeJob: Job? = null
    private var wakeRecord: AudioRecord? = null

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun setError(message: String) {
        _state.update { it.copy(state = VoiceState.IDLE, error = message) }
    }

    fun clearError() {
        _state.update { if (it.error == null) it else it.copy(error = null) }
    }

    // ---------------------------------------------------------------------
    // 单次录音模式
    // ---------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    fun start(apiKey: String): Boolean {
        if (wakeModeActive) return false
        if (_state.value.state != VoiceState.IDLE) return false
        if (apiKey.isBlank()) {
            setError("请先在设置中配置语音识别 API Key")
            return false
        }
        if (!hasMicPermission()) {
            setError("需要麦克风权限才能使用语音输入")
            return false
        }

        cancelInternal()
        val id = ++recordingId
        stopRequested = false
        _state.value = VoiceUiState(state = VoiceState.STARTING)

        val newSession = VolcAsrClient(apiKey).connect { text ->
            if (recordingId == id && !stopRequested) {
                _state.update { current ->
                    if (current.state == VoiceState.RECORDING || current.state == VoiceState.STARTING) {
                        current.copy(partialText = text)
                    } else {
                        current
                    }
                }
            }
        }
        session = newSession

        recordingJob = scope.launch {
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuffer, READ_CHUNK_SIZE * 4)
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            } catch (e: Exception) {
                failStart(id, "无法访问麦克风：${e.message ?: "未知错误"}")
                return@launch
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                failStart(id, "麦克风初始化失败")
                return@launch
            }
            audioRecord = record
            val buffer = ByteArray(READ_CHUNK_SIZE)
            try {
                record.startRecording()
                if (recordingId != id || stopRequested) return@launch
                _state.update { current ->
                    if (recordingId == id) current.copy(state = VoiceState.RECORDING) else current
                }
                while (isActive && !stopRequested) {
                    val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        newSession.send(buffer.copyOf(read))
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (e: SecurityException) {
                if (!stopRequested) failStart(id, "没有麦克风权限")
            } catch (e: Exception) {
                if (!stopRequested && isActive) {
                    Log.e(TAG, "Recording failed", e)
                    failStart(id, "录音失败：${e.message ?: "未知错误"}")
                }
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
                if (audioRecord === record) audioRecord = null
            }
        }
        return true
    }

    private fun failStart(id: Long, message: String) {
        if (recordingId != id) return
        Log.e(TAG, message)
        session?.cancel()
        session = null
        audioRecord?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        audioRecord = null
        _state.value = VoiceUiState(state = VoiceState.IDLE, error = message)
    }

    /** 停止单次录音并等待最终识别结果。必须在协程中调用。 */
    suspend fun finish(): Result<String> {
        val currentSession = session
        val currentState = _state.value.state
        if (currentSession == null || (currentState != VoiceState.RECORDING && currentState != VoiceState.STARTING)) {
            return Result.failure(VolcAsrException("当前没有正在录制的语音"))
        }
        _state.update { it.copy(state = VoiceState.TRANSCRIBING) }
        stopRequested = true
        recordingJob?.join()
        recordingJob = null
        currentSession.finish()

        val result = try {
            Result.success(currentSession.await())
        } catch (e: Exception) {
            Result.failure(VolcAsrException(e.message ?: "语音识别失败"))
        }
        if (session === currentSession) session = null
        _state.value = VoiceUiState(
            state = VoiceState.IDLE,
            error = result.exceptionOrNull()?.message
        )
        return result
    }

    /** 取消单次录音与识别，不等待结果。 */
    fun cancel() {
        recordingId++
        cancelInternal()
        if (!wakeModeActive) _state.value = VoiceUiState()
    }

    private fun cancelInternal() {
        stopRequested = true
        recordingJob?.cancel()
        recordingJob = null
        audioRecord?.let { record ->
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        audioRecord = null
        session?.cancel()
        session = null
    }

    // ---------------------------------------------------------------------
    // 语音唤醒连续监听模式
    // ---------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    fun startWakeMode(
        apiKey: String,
        wakeWord: String,
        followUpWindowMs: Long = DEFAULT_FOLLOW_UP_MS
    ): Boolean {
        recordingId++
        cancelInternal()
        wakeModeActive = false
        wakePaused = false
        stopWakeLoopResources()
        if (apiKey.isBlank()) {
            _state.value = VoiceUiState(
                state = VoiceState.IDLE,
                error = "请先在设置中配置语音识别 API Key",
                wakeModeActive = false
            )
            return false
        }
        if (!hasMicPermission()) {
            _state.value = VoiceUiState(
                state = VoiceState.IDLE,
                error = "需要麦克风权限才能使用语音唤醒",
                wakeModeActive = false
            )
            return false
        }

        wakeApiKey = apiKey
        this.wakeWord = wakeWord.trim().ifEmpty { DEFAULT_WAKE_WORD }
        this.followUpWindowMs = followUpWindowMs
        wakeModeActive = true
        wakePaused = false
        wakeStopRequested = false
        _state.value = VoiceUiState(state = VoiceState.WAKE_LISTENING, wakeModeActive = true)
        launchWakeLoop()
        return true
    }

    /** 任务执行期间暂停监听，保留唤醒模式开关。 */
    fun pauseWake() {
        if (!wakeModeActive || wakePaused) return
        wakePaused = true
        stopWakeLoopResources()
        _state.value = VoiceUiState(state = VoiceState.IDLE, wakeModeActive = true)
    }

    /** 关闭唤醒模式并释放麦克风。 */
    fun stopWakeMode() {
        val wasWake = wakeModeActive || _state.value.wakeModeActive
        wakeModeActive = false
        wakePaused = false
        wakeStopRequested = true
        stopWakeLoopResources()
        if (wasWake) _state.value = VoiceUiState()
    }

    private fun launchWakeLoop() {
        val generation = ++wakeGeneration
        wakeJob = scope.launch { runWakeLoop(generation) }
    }

    private fun stopWakeLoopResources() {
        wakeGeneration++
        wakeStopRequested = true
        wakeJob?.cancel()
        wakeJob = null
        wakeSession?.cancel()
        wakeSession = null
        wakeRecord?.let { record ->
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        wakeRecord = null
    }

    @SuppressLint("MissingPermission")
    private suspend fun runWakeLoop(generation: Long) {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuffer, READ_CHUNK_SIZE * 4)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: Exception) {
            failWake("无法访问麦克风：${e.message ?: "未知错误"}", generation)
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            failWake("麦克风初始化失败", generation)
            return
        }
        wakeRecord = record

        val preRoll = ArrayDeque<ByteArray>()
        val buffer = ByteArray(READ_CHUNK_SIZE)
        var speechActive = false
        var utteranceStart = 0L
        var lastVoiceTime = 0L
        var speechMs = 0L
        var followUpUntil = 0L
        var speechStartedInFollowUp = false
        var currentSession: VolcAsrSession? = null

        try {
            record.startRecording()
            while (isActive && !wakeStopRequested && wakeGeneration == generation) {
                val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (read <= 0) {
                    if (read < 0 && isActive && !wakeStopRequested) {
                        failWake("录音读取失败", generation)
                        break
                    }
                    continue
                }
                val chunk = buffer.copyOf(read)
                val rms = rmsOf(chunk)
                val now = System.currentTimeMillis()

                if (!speechActive) {
                    if (followUpUntil > 0 && now > followUpUntil) {
                        followUpUntil = 0
                        _state.update { current ->
                            if (current.state == VoiceState.WAKE_FOLLOW_UP) {
                                current.copy(state = VoiceState.WAKE_LISTENING, partialText = "")
                            } else {
                                current
                            }
                        }
                    }
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        speechActive = true
                        utteranceStart = now
                        lastVoiceTime = now
                        speechMs = CHUNK_DURATION_MS
                        speechStartedInFollowUp = followUpUntil > 0 && now <= followUpUntil
                        _state.update { it.copy(error = null, partialText = "") }
                        val newSession = VolcAsrClient(wakeApiKey).connect { text ->
                            if (!wakeStopRequested && wakeGeneration == generation) {
                                _state.update { current ->
                                    if (current.state == VoiceState.WAKE_LISTENING ||
                                        current.state == VoiceState.WAKE_FOLLOW_UP
                                    ) {
                                        current.copy(partialText = text)
                                    } else {
                                        current
                                    }
                                }
                            }
                        }
                        currentSession = newSession
                        wakeSession = newSession
                        preRoll.forEach { newSession.send(it) }
                        preRoll.clear()
                        newSession.send(chunk)
                    } else {
                        preRoll.addLast(chunk)
                        while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
                    }
                } else {
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        lastVoiceTime = now
                        speechMs += CHUNK_DURATION_MS
                    }
                    currentSession?.send(chunk)
                    val silenceMs = now - lastVoiceTime
                    val tooLong = now - utteranceStart >= MAX_UTTERANCE_MS
                    if (silenceMs >= SILENCE_DURATION_MS || tooLong) {
                        speechActive = false
                        utteranceStart = 0
                        val finishedSession = currentSession
                        currentSession = null
                        if (wakeSession === finishedSession) wakeSession = null
                        val transcript = finishWakeUtterance(finishedSession, speechMs >= MIN_SPEECH_MS, generation)
                        speechMs = 0
                        if (transcript != null && wakeGeneration == generation) {
                            followUpUntil = handleWakeTranscript(transcript, followUpUntil, speechStartedInFollowUp)
                        }
                        speechStartedInFollowUp = false
                        drainRecord(record)
                        preRoll.clear()
                    }
                }
            }
        } catch (e: SecurityException) {
            if (!wakeStopRequested && wakeGeneration == generation) failWake("没有麦克风权限", generation)
        } catch (e: Exception) {
            if (!wakeStopRequested && isActive && wakeGeneration == generation) {
                Log.e(TAG, "Wake loop failed", e)
                failWake("语音唤醒失败：${e.message ?: "未知错误"}", generation)
            }
        } finally {
            currentSession?.cancel()
            if (wakeSession === currentSession) wakeSession = null
            runCatching { record.stop() }
            runCatching { record.release() }
            if (wakeRecord === record) wakeRecord = null
        }
    }

    private suspend fun finishWakeUtterance(session: VolcAsrSession?, hasSpeech: Boolean, generation: Long): String? {
        if (session == null) return null
        if (!hasSpeech) {
            session.cancel()
            if (wakeGeneration == generation) _state.update { it.copy(partialText = "") }
            return null
        }
        session.finish()
        val result = try {
            session.await()
        } catch (e: Exception) {
            if (!wakeStopRequested && wakeGeneration == generation) {
                _state.update {
                    it.copy(
                        state = if (it.state == VoiceState.WAKE_FOLLOW_UP) VoiceState.WAKE_FOLLOW_UP else VoiceState.WAKE_LISTENING,
                        partialText = "",
                        error = e.message ?: "语音识别失败"
                    )
                }
            }
            return null
        }
        if (wakeGeneration != generation) return null
        _state.update { it.copy(partialText = "") }
        return result
    }

    /**
     * 匹配唤醒词。返回更新后的“等待指令”截止时间（0 表示未处于该窗口）。
     * - 文本以唤醒词开头且有后续内容：直接作为指令
     * - 只有唤醒词：进入 follow-up 等待窗口
     * - 处于等待窗口内：整句作为指令
     * - 其他情况：忽略
     */
    private fun handleWakeTranscript(text: String, followUpUntil: Long, startedInFollowUp: Boolean): Long {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return followUpUntil
        val now = System.currentTimeMillis()
        val afterWake = extractAfterWakeWord(trimmed, wakeWord)
        if (afterWake != null) {
            if (afterWake.isNotEmpty()) {
                _state.update { it.copy(state = VoiceState.WAKE_LISTENING, partialText = "", error = null) }
                emitCommand(afterWake)
                return 0
            }
            _state.update { it.copy(state = VoiceState.WAKE_FOLLOW_UP, partialText = "", error = null) }
            return now + followUpWindowMs
        }
        if (startedInFollowUp) {
            _state.update { it.copy(state = VoiceState.WAKE_LISTENING, partialText = "", error = null) }
            emitCommand(trimmed)
            return 0
        }
        _state.update { it.copy(partialText = "") }
        return followUpUntil
    }

    /**
     * 如果文本以唤醒词开头，返回唤醒词之后的指令文本（可能为空字符串）；
     * 否则返回 null。匹配时忽略空白和常见中英文标点。
     */
    private fun extractAfterWakeWord(text: String, wake: String): String? {
        val chars = wake.trim().filterNot { it.isWhitespace() }
        if (chars.isEmpty()) return null
        val wakePattern = chars.joinToString("\\s*") { Regex.escape(it.toString()) }
        val punctuation = "[\\s\\p{Punct}，。！？、：；“”‘’（）《》【】…—]*"
        val regex = Regex("^$punctuation$wakePattern$punctuation")
        val trimmed = text.trim()
        val match = regex.find(trimmed) ?: return null
        if (match.range.first != 0) return null
        return trimmed.substring(match.range.last + 1).trim()
    }

    private fun emitCommand(command: String) {
        val listener = onCommand ?: return
        mainHandler.post { listener(command) }
    }

    private fun failWake(message: String, generation: Long) {
        if (wakeGeneration != generation) return
        Log.e(TAG, message)
        wakeGeneration++
        wakeStopRequested = true
        wakeSession?.cancel()
        wakeSession = null
        _state.value = VoiceUiState(
            state = VoiceState.IDLE,
            error = message,
            wakeModeActive = wakeModeActive
        )
    }

    private fun rmsOf(pcm: ByteArray): Double {
        val sampleCount = pcm.size / 2
        if (sampleCount == 0) return 0.0
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
            sum += sample * sample
            i += 2
        }
        return sqrt(sum / sampleCount)
    }

    private fun drainRecord(record: AudioRecord) {
        val buffer = ByteArray(READ_CHUNK_SIZE)
        var guard = 0
        while (guard < 50) {
            val read = try {
                record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            } catch (e: Exception) {
                -1
            }
            if (read <= 0) break
            guard++
        }
    }

    /** 页面销毁时释放录音与协程资源。 */
    fun release() {
        recordingId++
        cancelInternal()
        wakeModeActive = false
        wakePaused = false
        stopWakeLoopResources()
        _state.value = VoiceUiState()
        scope.cancel()
    }
}
