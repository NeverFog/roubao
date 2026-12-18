package com.roubao.autopilot.voice

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 火山引擎 / 豆包流式语音识别客户端。
 *
 * 协议与 iOS 端 VolcASR.swift 保持一致：
 * - WebSocket 连接 wss://openspeech.bytedance.com/api/v3/sauc/bigmodel
 * - 16kHz 单声道 16bit PCM，每 6400 字节（200ms）一帧
 * - 帧格式：4 字节头 + 4 字节大端 payload 长度 + gzip 压缩的 payload
 */
class VolcAsrException(message: String) : Exception(message)

class VolcAsrClient(private val apiKey: String) {

    companion object {
        const val ENDPOINT = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel"
        const val RESOURCE = "volc.seedasr.sauc.duration"
        private const val TAG = "VolcAsrClient"

        /** 长连接共用客户端，避免每次录音都创建线程池 */
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }
    }

    fun connect(onPartial: (String) -> Unit): VolcAsrSession {
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("X-Api-Key", apiKey)
            .header("X-Api-Resource-Id", RESOURCE)
            .header("X-Api-Connect-Id", UUID.randomUUID().toString())
            .build()
        Log.d(TAG, "Connecting streaming ASR")
        return VolcAsrSession(sharedClient, request, onPartial)
    }
}

/**
 * 一次流式识别会话：持续推流 PCM，结束时发送最后一帧并等待最终文本。
 */
class VolcAsrSession internal constructor(
    client: OkHttpClient,
    request: Request,
    private val onPartial: (String) -> Unit
) {
    companion object {
        private const val TAG = "VolcAsrSession"
        private const val CHUNK_SIZE = 6400
        private const val MAX_FRAME_SIZE = 4 * 1024 * 1024
        private const val FINAL_TIMEOUT_SECONDS = 30L

        private val timeoutExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "volc-asr-timeout").apply { isDaemon = true }
        }
    }

    private val result = CompletableDeferred<String>()
    private val lock = Any()
    private var socket: WebSocket? = null
    private var connected = false
    private var finishRequested = false
    private var closed = false
    private val pending = ByteArrayOutputStream()
    private val bufferedBeforeOpen = mutableListOf<ByteArray>()
    private var latestText = ""
    private var timeoutFuture: ScheduledFuture<*>? = null

    init {
        client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (closed) {
                        webSocket.cancel()
                        return
                    }
                    socket = webSocket
                    connected = true
                    val initBody = JSONObject().apply {
                        put("user", JSONObject().put("uid", "roubao"))
                        put("audio", JSONObject().apply {
                            put("format", "pcm")
                            put("rate", 16000)
                            put("bits", 16)
                            put("channel", 1)
                        })
                        put("request", JSONObject().apply {
                            put("model_name", "bigmodel")
                            put("enable_itn", true)
                            put("enable_punc", true)
                        })
                    }
                    webSocket.send(
                        VolcAsrCodec.frame(
                            type = 1,
                            flags = 0,
                            serialization = 1,
                            payload = initBody.toString().toByteArray(Charsets.UTF_8)
                        ).toByteString()
                    )
                    bufferedBeforeOpen.forEach { appendAudioLocked(webSocket, it) }
                    bufferedBeforeOpen.clear()
                    if (finishRequested) {
                        sendFinalLocked(webSocket)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (result.isCompleted) return
                try {
                    val parsed = VolcAsrCodec.parse(bytes.toByteArray())
                    if (parsed.text != null && parsed.text != latestText) {
                        latestText = parsed.text
                        onPartial(latestText)
                    }
                    if (parsed.final) {
                        val text = latestText.trim()
                        if (text.isEmpty()) {
                            fail(VolcAsrException("未识别到语音，请重试"))
                        } else {
                            succeed(text)
                        }
                    }
                } catch (e: Exception) {
                    fail(e)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WebSocket failure: ${t.message}")
                fail(VolcAsrException("语音识别连接失败：${t.message ?: "网络错误"}"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!result.isCompleted) {
                    fail(VolcAsrException("语音识别连接已关闭"))
                }
            }
        })
    }

    /** 追加一段 PCM 音频，按 6400 字节切帧发送。 */
    fun send(audio: ByteArray) {
        if (audio.isEmpty()) return
        synchronized(lock) {
            if (closed || finishRequested) return
            if (!connected) {
                bufferedBeforeOpen.add(audio)
                return
            }
            val ws = socket ?: return
            appendAudioLocked(ws, audio)
        }
    }

    private fun appendAudioLocked(webSocket: WebSocket, audio: ByteArray) {
        pending.write(audio)
        if (pending.size() < CHUNK_SIZE) return
        val bytes = pending.toByteArray()
        var offset = 0
        while (bytes.size - offset >= CHUNK_SIZE) {
            val chunk = bytes.copyOfRange(offset, offset + CHUNK_SIZE)
            webSocket.send(
                VolcAsrCodec.frame(type = 2, flags = 0, serialization = 0, payload = chunk).toByteString()
            )
            offset += CHUNK_SIZE
        }
        pending.reset()
        if (offset < bytes.size) {
            pending.write(bytes, offset, bytes.size - offset)
        }
    }

    /** 结束推流并发送最后一帧，之后通过 [await] 获取最终文本。 */
    fun finish() {
        synchronized(lock) {
            if (closed || finishRequested) return
            finishRequested = true
            if (!connected) return
            val ws = socket ?: return
            sendFinalLocked(ws)
            scheduleTimeoutLocked()
        }
    }

    private fun sendFinalLocked(webSocket: WebSocket) {
        val remaining = pending.toByteArray()
        pending.reset()
        webSocket.send(
            VolcAsrCodec.frame(type = 2, flags = 2, serialization = 0, payload = remaining).toByteString()
        )
        scheduleTimeoutLocked()
    }

    private fun scheduleTimeoutLocked() {
        if (timeoutFuture != null) return
        timeoutFuture = timeoutExecutor.schedule({
            fail(VolcAsrException("语音识别超时，请检查网络后重试"))
        }, FINAL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    suspend fun await(): String = result.await()

    fun cancel() {
        synchronized(lock) {
            if (closed) return
            closed = true
            timeoutFuture?.cancel(false)
            timeoutFuture = null
            socket?.cancel()
        }
        result.cancel()
    }

    private fun succeed(text: String) {
        synchronized(lock) {
            if (closed) return
            closed = true
            timeoutFuture?.cancel(false)
            timeoutFuture = null
            socket?.close(1000, "done")
        }
        result.complete(text)
    }

    private fun fail(error: Throwable) {
        synchronized(lock) {
            if (closed) return
            closed = true
            timeoutFuture?.cancel(false)
            timeoutFuture = null
            socket?.cancel()
        }
        result.completeExceptionally(error)
    }
}

/**
 * 火山流式 ASR 帧编解码（bigmodel v3 SAUC 二进制协议）。
 */
object VolcAsrCodec {
    private const val MAX_FRAME_SIZE = 4 * 1024 * 1024

    data class Result(val text: String?, val final: Boolean)

    fun frame(type: Int, flags: Int = 0, serialization: Int = 0, payload: ByteArray): ByteArray {
        val body = gzip(payload)
        val header = byteArrayOf(
            0x11,
            ((type shl 4) or (flags and 0x0F)).toByte(),
            ((serialization shl 4) or 0x01).toByte(),
            0
        )
        val out = ByteArrayOutputStream(8 + body.size)
        out.write(header)
        out.write((body.size ushr 24) and 0xFF)
        out.write((body.size ushr 16) and 0xFF)
        out.write((body.size ushr 8) and 0xFF)
        out.write(body.size and 0xFF)
        out.write(body)
        return out.toByteArray()
    }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private fun gunzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var total = 0
        GZIPInputStream(ByteArrayInputStream(data)).use { input ->
            val buffer = ByteArray(16_384)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_FRAME_SIZE) throw VolcAsrException("语音服务返回了无效数据")
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    fun parse(bytes: ByteArray): Result {
        if (bytes.size < 8 || (bytes[0].toInt() and 0xF0) != 0x10) {
            throw VolcAsrException("语音服务返回了无效数据")
        }
        val type = (bytes[1].toInt() and 0xFF) ushr 4
        val flags = bytes[1].toInt() and 0x0F
        var offset = (bytes[0].toInt() and 0x0F) * 4

        fun uint(at: Int): Long {
            if (at < 4 || at + 4 > bytes.size) throw VolcAsrException("语音服务返回了无效数据")
            var value = 0L
            for (i in 0 until 4) {
                value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
            }
            return value
        }

        if (type == 15) {
            throw VolcAsrException("语音服务错误（${uint(offset)}），请检查 Key、资源权限与账户状态")
        }
        if (type != 9) {
            throw VolcAsrException("语音服务返回了无效数据")
        }
        if (flags and 1 != 0) offset += 4
        val size = uint(offset).toInt()
        offset += 4
        if (size < 0 || size > MAX_FRAME_SIZE || offset + size > bytes.size) {
            throw VolcAsrException("语音服务返回了无效数据")
        }
        var body = bytes.copyOfRange(offset, offset + size)
        if ((bytes[2].toInt() and 0x0F) == 1) {
            body = gunzip(body)
        }
        val json = JSONObject(String(body, Charsets.UTF_8))
        val result = json.optJSONObject("result")
            ?: json.optJSONArray("result")?.optJSONObject(0)
        val text = if (result != null && result.has("text") && !result.isNull("text")) {
            result.optString("text")
        } else {
            null
        }
        return Result(text = text, final = flags and 2 != 0)
    }
}
