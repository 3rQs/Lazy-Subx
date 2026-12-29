package com.lazysubx.app.network

import android.util.Base64
import com.lazysubx.app.data.UserSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class GeminiLiveWebSocketClient(
    private val onStatus: (String, Boolean) -> Unit,
    private val onTranslatedDelta: (String) -> Unit,
    private val onSourceDelta: (String) -> Unit,
    private val onTurnComplete: () -> Unit,
    private val onAudioOutPcm24k: (ByteArray) -> Unit = {},
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var webSocket: WebSocket? = null
    private val isSetupReady = AtomicBoolean(false)
    private val closedByUser = AtomicBoolean(false)
    @Volatile private var currentSettings: UserSettings? = null

    fun connect(settings: UserSettings) {
        val apiKey = settings.geminiApiKey.trim()
        if (apiKey.isBlank()) {
            onStatus("กรุณากรอก Gemini API Key ก่อนใช้งาน", false)
            return
        }
        closedByUser.set(false)
        isSetupReady.set(false)
        currentSettings = settings
        runCatching { webSocket?.close(1000, "reconnect") }

        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()

        onStatus("กำลังเชื่อมต่อ Gemini Live สตรีมสด...", false)
        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val modelName = settings.geminiLiveModel.ifBlank { "gemini-4-live-translate" }.trim()
                val fullModel = if (modelName.startsWith("models/")) modelName else "models/$modelName"

                val genConfig = JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    if (modelName.contains("translate", ignoreCase = true)) {
                        put("translationConfig", JSONObject().apply {
                            put("targetLanguageCode", settings.targetLanguage.ifBlank { "th" })
                            put("echoTargetLanguage", false)
                        })
                    }
                }

                val setupObj = JSONObject().apply {
                    put("model", fullModel)
                    put("generationConfig", genConfig)
                    put("outputAudioTranscription", JSONObject())
                    if (settings.bilingual) {
                        put("inputAudioTranscription", JSONObject())
                    }
                    val prompt = settings.systemPrompt.trim()
                    if (prompt.isNotBlank()) {
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                        })
                    }
                }

                val root = JSONObject().put("setup", setupObj)
                ws.send(root.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerJson(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerJson(bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                isSetupReady.set(false)
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                isSetupReady.set(false)
                if (!closedByUser.get()) {
                    onStatus("ตัดการเชื่อมต่อ ($code) กำลังต่อใหม่...", false)
                    currentSettings?.let { connect(it) }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                isSetupReady.set(false)
                if (!closedByUser.get()) {
                    val code = response?.code?.let { "HTTP $it " } ?: ""
                    onStatus("Live Error: $code${t.message}", false)
                }
            }
        })
    }

    fun sendPcm16kChunk(pcmBytes: ByteArray, length: Int) {
        if (!isSetupReady.get() || length <= 0) return
        val ws = webSocket ?: return
        val b64 = Base64.encodeToString(pcmBytes, 0, length, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject().apply {
                    put("data", b64)
                    put("mimeType", "audio/pcm;rate=16000")
                }
            )
        )
        ws.send(msg.toString())
    }

    fun close() {
        closedByUser.set(true)
        isSetupReady.set(false)
        runCatching { webSocket?.close(1000, "user_stop") }
        webSocket = null
    }

    private fun handleServerJson(raw: String) {
        runCatching {
            val json = JSONObject(raw)

            if (json.has("setupComplete")) {
                isSetupReady.set(true)
                onStatus("เชื่อมต่อ Gemini Live สตรีมสดแล้ว", true)
                return
            }

            if (json.has("goAway")) {
                // Server asks us to refresh session before 60-min limit
                if (!closedByUser.get()) {
                    currentSettings?.let { connect(it) }
                }
                return
            }

            val sc = json.optJSONObject("serverContent") ?: return

            // Translated Thai transcript streaming delta
            val outTrans = sc.optJSONObject("outputTranscription")
            if (outTrans != null && !outTrans.isNull("text")) {
                val delta = outTrans.optString("text", "")
                if (delta.isNotEmpty()) {
                    onTranslatedDelta(delta)
                }
            }

            // Optional source transcript (when bilingual is enabled)
            val inTrans = sc.optJSONObject("inputTranscription")
            if (inTrans != null && !inTrans.isNull("text")) {
                val delta = inTrans.optString("text", "")
                if (delta.isNotEmpty()) {
                    onSourceDelta(delta)
                }
            }

            // Optional translated audio playback (24kHz PCM)
            val modelTurn = sc.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.getJSONObject(i)
                    val inline = part.optJSONObject("inlineData")
                    if (inline != null && inline.optString("mimeType").startsWith("audio/pcm")) {
                        val data = inline.optString("data", "")
                        if (data.isNotEmpty()) {
                            onAudioOutPcm24k(Base64.decode(data, Base64.DEFAULT))
                        }
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                onTurnComplete()
            }
        }
    }

    companion object {
        suspend fun testLiveHandshake(settings: UserSettings): TestResult {
            val apiKey = settings.geminiApiKey.trim()
            if (apiKey.isBlank()) {
                return TestResult(false, "กรุณากรอก Gemini API Key ก่อนทดสอบ", 0)
            }
            val start = System.currentTimeMillis()
            val deferred = CompletableDeferred<TestResult>()
            val probe = GeminiLiveWebSocketClient(
                onStatus = { msg, ready ->
                    if (ready && !deferred.isCompleted) {
                        val ms = System.currentTimeMillis() - start
                        deferred.complete(TestResult(true, "เชื่อมต่อ Gemini Live (${settings.geminiLiveModel}) สำเร็จ (${ms}ms)", ms))
                    } else if (msg.startsWith("Live Error") && !deferred.isCompleted) {
                        deferred.complete(TestResult(false, msg, System.currentTimeMillis() - start))
                    }
                },
                onTranslatedDelta = {},
                onSourceDelta = {},
                onTurnComplete = {}
            )
            probe.connect(settings)
            val result = withTimeoutOrNull(10_000L) { deferred.await() }
                ?: TestResult(false, "หมดเวลาเชื่อมต่อ WebSocket (ตรวจ Key หรือชื่อโมเดล)", System.currentTimeMillis() - start)
            probe.close()
            return result
        }
    }
}
