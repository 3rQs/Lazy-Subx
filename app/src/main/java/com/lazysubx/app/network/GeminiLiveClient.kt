package com.lazysubx.app.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini may emit transcript deltas or cumulative snapshots. Merge strict
 * cumulative extensions without deleting genuine repeated spoken words.
 */
internal class LiveTranscriptAccumulator {
    private val text = StringBuilder()
    private val checkpointPrefix = StringBuilder()
    private var cumulativeSnapshots = false
    val value: String get() = text.toString()

    fun append(chunk: String): Boolean {
        val continuation = if (checkpointPrefix.isNotEmpty() && chunk.startsWith(checkpointPrefix.toString())) {
            chunk.substring(checkpointPrefix.length)
        } else chunk
        if (continuation.isEmpty()) return false
        if (text.isNotEmpty() && continuation.length > text.length && continuation.startsWith(text.toString())) {
            text.append(continuation.substring(text.length))
            cumulativeSnapshots = true
        } else if (cumulativeSnapshots && continuation == text.toString()) {
            return false
        } else {
            text.append(continuation)
        }
        return true
    }

    fun checkpoint() {
        if (cumulativeSnapshots) checkpointPrefix.append(text)
        text.clear()
    }

    fun reset() {
        text.clear()
        checkpointPrefix.clear()
        cumulativeSnapshots = false
    }
}

/** Gemini Live Translation: continuous PCM input, source/translation transcript events. */
class GeminiLiveClient(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val targetLanguage: String = "th",
    private val contextHint: String = "",
    private val customTranslationGuidance: String = "",
    private val onDraft: (source: String, translated: String) -> Unit = { _, _ -> },
    private val onFinal: (source: String, translated: String) -> Unit = { _, _ -> },
    private val onError: (message: String) -> Unit = {},
    private val onGoAway: (timeLeftMs: Long) -> Unit = {},
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val setupReady = CompletableDeferred<Unit>()
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closed = AtomicBoolean(false)
    private val errorDelivered = AtomicBoolean(false)
    private val transcriptLock = Any()
    private val audioLock = Any()
    private val pendingAudio = ByteArrayOutputStream(AUDIO_FRAME_BYTES * 2)
    private val sourceText = LiveTranscriptAccumulator()
    private val translatedText = LiveTranscriptAccumulator()
    private var quietCommitJob: Job? = null
    private var maxCommitJob: Job? = null

    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready = false

    suspend fun connect() {
        require(apiKey.isNotBlank()) { "กรุณาใส่ Gemini API Key" }
        require(model.matches(Regex("[A-Za-z0-9._-]+"))) { "ชื่อ Gemini Live model ไม่ถูกต้อง" }
        require(targetLanguage.isNotBlank()) { "กรุณากำหนดภาษาเป้าหมาย" }
        val request = Request.Builder().url(ENDPOINT).header("x-goog-api-key", apiKey.trim()).build()

        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send(buildSetupMessage(model, targetLanguage, contextHint, customTranslationGuidance))) {
                    reportFailure("ส่งคำสั่งเริ่ม Gemini Live ไม่สำเร็จ")
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) = handleServerMessage(text)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                ready = false
                val message = when (response?.code) {
                    401, 403 -> "Gemini Live ปฏิเสธ API Key หรือยังไม่มีสิทธิ์ใช้โมเดล"
                    404 -> "ไม่พบ Gemini Live model ที่ตั้งค่าไว้"
                    else -> "การเชื่อมต่อ Gemini Live ขัดข้อง กรุณาตรวจสอบอินเทอร์เน็ตและสิทธิ์ API"
                }
                reportFailure(message)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed.get()) {
                    ready = false
                    reportFailure("Gemini Live ปิดการเชื่อมต่อ (รหัส $code)")
                }
            }
        })
        withTimeout(15_000L) { setupReady.await() }
        ready = true
    }

    private fun handleServerMessage(raw: String) {
        val root = runCatching { JSONObject(raw) }.getOrElse {
            reportFailure("Gemini Live ส่งข้อมูลที่อ่านไม่ได้")
            return
        }
        if (root.has("error")) {
            val status = root.optJSONObject("error")?.optString("status").orEmpty()
            val message = when (status) {
                "UNAUTHENTICATED", "PERMISSION_DENIED" -> "Gemini Live ไม่มีสิทธิ์เข้าถึง API หรือโมเดลนี้"
                "NOT_FOUND" -> "ไม่พบ Gemini Live model ที่ตั้งค่าไว้"
                else -> "Gemini Live ปฏิเสธการตั้งค่าเซสชัน"
            }
            setupReady.completeExceptionally(IllegalStateException(message))
            reportFailure(message)
            return
        }
        if (root.has("setupComplete")) {
            setupReady.complete(Unit)
            return
        }
        if (root.has("goAway")) {
            val rawTimeLeft = root.optJSONObject("goAway")?.optString("timeLeft").orEmpty()
            val seconds = Regex("^([0-9]+(?:\\.[0-9]+)?)s$").find(rawTimeLeft)
                ?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            runCatching { onGoAway(((seconds ?: 0.0) * 1000.0).toLong()) }
            return
        }
        val content = root.optJSONObject("serverContent") ?: return
        var draftSource = ""
        var draftTranslation = ""
        var changed = false
        synchronized(transcriptLock) {
            val input = content.optJSONObject("inputTranscription")?.optString("text").orEmpty()
            val output = content.optJSONObject("outputTranscription")?.optString("text").orEmpty()
            if (input.isNotBlank()) changed = sourceText.append(input) || changed
            if (output.isNotBlank()) changed = translatedText.append(output) || changed
            draftSource = sourceText.value
            draftTranslation = translatedText.value
        }
        if (changed) {
            runCatching { onDraft(draftSource, draftTranslation) }
            scheduleCommit(QUIET_COMMIT_MS)
        }
        if (content.optBoolean("interrupted")) {
            synchronized(transcriptLock) {
                sourceText.reset()
                translatedText.reset()
                quietCommitJob?.cancel()
                maxCommitJob?.cancel()
                quietCommitJob = null
                maxCommitJob = null
            }
            runCatching { onDraft("", "") }
            return
        }
        if (content.optBoolean("turnComplete") || content.optBoolean("generationComplete")) {
            scheduleCommit(TURN_TAIL_COMMIT_MS)
        }
    }

    /**
     * Live Translate is a continuous stream, so a hard turnComplete event is not
     * guaranteed at every natural subtitle boundary. Commit after transcript
     * quiet, with a maximum pending duration to prevent unbounded draft growth.
     */
    private fun scheduleCommit(quietMs: Long) {
        synchronized(transcriptLock) {
            quietCommitJob?.cancel()
            quietCommitJob = timerScope.launch {
                delay(quietMs)
                commitPendingTurn()
            }
            if (maxCommitJob?.isActive != true) {
                maxCommitJob = timerScope.launch {
                    delay(MAX_PENDING_TURN_MS)
                    commitPendingTurn()
                }
            }
        }
    }

    private fun commitPendingTurn() {
        val pair = synchronized(transcriptLock) {
            val source = sourceText.value.trim()
            val translated = translatedText.value.trim()
            if (source.isBlank() || translated.isBlank()) {
                null
            } else {
                sourceText.checkpoint()
                translatedText.checkpoint()
                quietCommitJob?.cancel()
                maxCommitJob?.cancel()
                quietCommitJob = null
                maxCommitJob = null
                source to translated
            }
        } ?: return
        runCatching { onFinal(pair.first, pair.second) }
        runCatching { onDraft("", "") }
    }

    /** Accepts arbitrary PCM and emits only complete 100 ms frames. */
    fun sendAudio(pcm16kMono: ByteArray): Boolean = synchronized(audioLock) {
        if (!ready || closed.get()) return@synchronized false
        pendingAudio.write(pcm16kMono)
        val all = pendingAudio.toByteArray()
        var offset = 0
        while (all.size - offset >= AUDIO_FRAME_BYTES) {
            if (!sendFrame(all.copyOfRange(offset, offset + AUDIO_FRAME_BYTES))) return@synchronized false
            offset += AUDIO_FRAME_BYTES
        }
        pendingAudio.reset()
        if (offset < all.size) pendingAudio.write(all, offset, all.size - offset)
        true
    }

    fun finishInput() {
        synchronized(audioLock) {
            if (!ready || closed.get()) return
            val remainder = pendingAudio.toByteArray()
            pendingAudio.reset()
            if (remainder.isNotEmpty()) {
                val padded = ByteArray(AUDIO_FRAME_BYTES)
                remainder.copyInto(padded, endIndex = minOf(remainder.size, padded.size))
                sendFrame(padded)
            }
            socket?.send(audioStreamEndMessage())
        }
    }

    private fun sendFrame(frame: ByteArray): Boolean {
        if (frame.size != AUDIO_FRAME_BYTES) return false
        val activeSocket = socket ?: return false
        if (activeSocket.queueSize() > MAX_OUTBOUND_QUEUE_BYTES) return false
        return activeSocket.send(buildAudioMessage(frame))
    }

    private fun reportFailure(message: String) {
        ready = false
        setupReady.completeExceptionally(IllegalStateException(message))
        if (!closed.get() && errorDelivered.compareAndSet(false, true)) runCatching { onError(message) }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready = false
        socket?.close(1000, "session finished")
        socket = null
        timerScope.cancel()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }

    suspend fun testConnection(): TestResult {
        val started = System.currentTimeMillis()
        return try {
            connect()
            val elapsed = System.currentTimeMillis() - started
            close()
            TestResult(true, "Gemini Live เชื่อมต่อและตั้งค่าเซสชันสำเร็จ (\${elapsed}ms)", elapsed)
        } catch (error: Exception) {
            close()
            val elapsed = System.currentTimeMillis() - started
            TestResult(false, error.message ?: "Gemini Live connection failed", elapsed)
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-4-live-translate"
        const val SAMPLE_RATE_HZ = 16_000
        const val AUDIO_FRAME_DURATION_MS = 100
        const val AUDIO_FRAME_BYTES = SAMPLE_RATE_HZ * 2 * AUDIO_FRAME_DURATION_MS / 1000
        private const val MAX_OUTBOUND_QUEUE_BYTES = 256 * 1024
        private const val QUIET_COMMIT_MS = 1_250L
        private const val TURN_TAIL_COMMIT_MS = 500L
        private const val MAX_PENDING_TURN_MS = 15_000L
        private const val ENDPOINT = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        internal fun buildSetupMessage(
            model: String,
            targetLanguage: String,
            contextHint: String = "",
            customTranslationGuidance: String = ""
        ): String =
            JSONObject().put("setup", JSONObject()
                .put("model", "models/$model")
                .put("systemInstruction", JSONObject().put(
                    "parts", JSONArray().put(JSONObject().put("text", buildSystemInstruction(contextHint, customTranslationGuidance)))
                ))
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put("generationConfig", JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put("translationConfig", JSONObject()
                        .put("targetLanguageCode", targetLanguage)
                        .put("echoTargetLanguage", true))
                )
            ).toString()

        private fun buildSystemInstruction(contextHint: String, customTranslationGuidance: String): String {
            val instruction = StringBuilder()
                .append("Translate incoming Japanese or Chinese speech into natural, concise Thai suitable for live subtitles. ")
                .append("Use the ongoing audio context to resolve omitted subjects, pronouns, references, speaker intent, and tone. ")
                .append("Keep names, numbers, dates, and recurring terms consistent. Preserve meaning and emotional tone. ")
                .append("Do not summarize, explain, add details, or guess missing content. Translate only into natural Thai. ")
            val guidance = customTranslationGuidance.trim().take(1_000)
            if (guidance.isNotBlank()) {
                instruction.append("Additional translation guidance: ").append(guidance).append(" ")
            }
            val context = contextHint.trim().takeLast(1_200)
            if (context.isNotBlank()) {
                instruction.append(" Previous conversation context for reference only; do not translate it again: ")
                    .append(context)
            }
            return instruction.toString()
        }

        internal fun buildAudioMessage(frame: ByteArray): String {
            require(frame.size == AUDIO_FRAME_BYTES) { "Gemini Live audio frame must be exactly 100 ms" }
            val audio = JSONObject().put("data", Base64.getEncoder().encodeToString(frame))
                .put("mimeType", "audio/pcm;rate=16000")
            return JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString()
        }

        internal fun audioStreamEndMessage(): String =
            JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString()
    }
}
