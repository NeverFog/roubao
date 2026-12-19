package com.roubao.autopilot.voice

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 本地离线语音识别引擎（sherpa-onnx + SenseVoice small int8）。
 *
 * 模型文件不提交到 Git 仓库，需要放在：
 *   app/src/main/assets/asr/sense-voice/model.int8.onnx
 *   app/src/main/assets/asr/sense-voice/tokens.txt
 *
 * 输入为 16kHz 单声道 16bit PCM，推理在 IO 线程串行执行。
 */
object LocalAsrEngine {
    private const val TAG = "LocalAsrEngine"
    private const val SAMPLE_RATE = 16000
    private const val MODEL_ASSET = "asr/sense-voice/model.int8.onnx"
    private const val TOKENS_ASSET = "asr/sense-voice/tokens.txt"

    private val mutex = Mutex()
    @Volatile
    private var recognizer: OfflineRecognizer? = null

    suspend fun warmUp(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            ensureRecognizer(context.applicationContext)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize local ASR engine", e)
            Result.failure(e)
        }
    }

    suspend fun recognize(context: Context, pcm: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        try {
            val engine = ensureRecognizer(context.applicationContext)
            if (pcm.isEmpty()) return@withContext Result.failure(VolcAsrException("未识别到语音，请重试"))
            val samples = pcmToFloat(pcm)
            val text = mutex.withLock {
                val stream = engine.createStream()
                try {
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    engine.decode(stream)
                    engine.getResult(stream).text.trim()
                } finally {
                    stream.release()
                }
            }
            // 静音/环境噪声时 SenseVoice 可能只输出标点（如“。”），视为未识别到语音
            if (text.isEmpty() || text.none { it.isLetterOrDigit() }) {
                Result.failure(VolcAsrException("未识别到语音，请重试"))
            } else {
                Result.success(text)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Local recognition failed", e)
            Result.failure(VolcAsrException("本地语音识别失败：${e.message ?: "未知错误"}"))
        }
    }

    private fun ensureRecognizer(context: Context): OfflineRecognizer {
        recognizer?.let { return it }
        synchronized(this) {
            recognizer?.let { return it }
            check(modelFileExists(context)) {
                "未找到本地语音模型文件，请将 SenseVoice 模型放到 assets/$MODEL_ASSET"
            }
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = MODEL_ASSET,
                        language = "zh",
                        useInverseTextNormalization = true
                    ),
                    tokens = TOKENS_ASSET,
                    numThreads = 2,
                    debug = false
                ),
                decodingMethod = "greedy_search"
            )
            val engine = OfflineRecognizer(
                assetManager = context.assets,
                config = config
            )
            recognizer = engine
            return engine
        }
    }

    private fun modelFileExists(context: Context): Boolean {
        return try {
            val modelDir = MODEL_ASSET.substringBeforeLast('/')
            val modelName = MODEL_ASSET.substringAfterLast('/')
            val files = context.assets.list(modelDir) ?: return false
            files.contains(modelName)
        } catch (e: Exception) {
            false
        }
    }

    private fun pcmToFloat(pcm: ByteArray): FloatArray {
        val sampleCount = pcm.size / 2
        val samples = FloatArray(sampleCount)
        var byteIndex = 0
        var sampleIndex = 0
        while (byteIndex + 1 < pcm.size) {
            val sample = ((pcm[byteIndex].toInt() and 0xFF) or (pcm[byteIndex + 1].toInt() shl 8)).toShort()
            samples[sampleIndex++] = sample / 32768.0f
            byteIndex += 2
        }
        return samples
    }
}
