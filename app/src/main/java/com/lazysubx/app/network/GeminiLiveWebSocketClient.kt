package com.lazysubx.app.network

import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.lazysubx.app.data.UserSettings
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Gemini Live Translate: audio in -> source + translated transcripts (no system prompt support). */
class GeminiLiveWebSocketClient(
    private val onStatus: (String, Boolean) -> Unit,
    private val onTranslatedDelta: (String) -> Unit,
    private val onSourceDelta: (String) -> Unit,
    private val onTurnComplete: () -> Unit,
    private val onAudioOutPcm24k: (ByteArray) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready = false
    private var settings: UserSettings? = null
    private var attempt = 0

    @Synchronized fun connect(settings: UserSettings) {
        close()
        this.settings = settings
        attempt = 0
        open()
    }

    @Synchronized private fun open() {
        val s = settings ?: return
        val key = s.geminiApiKey.trim()
        if (key.isEmpty()) { onStatus("กรุณาใส่ Gemini API Key", false); return }
        onStatus("กำลังเชื่อมต่อ Gemini Live...", false)
        val request = Request.Builder()
            .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
            .header("x-goog-api-key", key)
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) { ws.send(setup(s)) }
            override fun onMessage(ws: WebSocket, text: String) = handle(ws, text)
            override fun onMessage(ws: WebSocket, bytes: ByteString) = handle(ws, bytes.utf8())
            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
                retry(ws, "ปิด $code ${reason.take(80)}")
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) =
                retry(ws, response?.let { "HTTP ${it.code}" } ?: t.message.orEmpty())
        })
    }

    private fun setup(s: UserSettings): String {
        val generation = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("translationConfig", JSONObject()
                // ถ้าไม่ระบุ ค่าเริ่มต้นคือภาษาอังกฤษ
                .put("targetLanguageCode", s.targetLanguage.ifBlank { "th" })
                .put("echoTargetLanguage", false))
        val model = s.geminiLiveModel.ifBlank { "gemini-4-live-translate" }
        return JSONObject().put("setup", JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", generation)).toString()
    }

    private fun handle(ws: WebSocket, raw: String) {
        if (ws !== socket) return
        runCatching {
            val obj = JSONObject(raw)
            if (obj.has("setupComplete")) {
                ready = true
                attempt = 0
                onStatus("Gemini Live พร้อมแปลสด", true)
            }
            if (obj.has("goAway")) { retry(ws, "ต่ออายุเซสชัน"); return }
            val content = obj.optJSONObject("serverContent") ?: return
            content.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let(onSourceDelta)
            content.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let(onTranslatedDelta)
            val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
            for (i in 0 until (parts?.length() ?: 0)) {
                val data = parts?.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data").orEmpty()
                if (data.isNotEmpty()) onAudioOutPcm24k(Base64.decode(data, Base64.DEFAULT))
            }
            if (content.optBoolean("turnComplete")) onTurnComplete()
        }
    }

    @Synchronized private fun retry(ws: WebSocket, reason: String) {
        if (ws !== socket) return
        socket = null
        ready = false
        ws.cancel()
        attempt++
        val delay = minOf(attempt * 2000L, 15_000L)
        onStatus("เชื่อมต่อใหม่ใน ${delay / 1000} วิ ($reason)", false)
        handler.postDelayed({ open() }, delay)
    }

    fun sendPcm16kChunk(pcm: ByteArray, length: Int) {
        val ws = socket ?: return
        if (!ready || length <= 0) return
        val audio = JSONObject()
            .put("mimeType", "audio/pcm;rate=16000")
            .put("data", Base64.encodeToString(pcm, 0, length, Base64.NO_WRAP))
        ws.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
    }

    @Synchronized fun close() {
        handler.removeCallbacksAndMessages(null)
        settings = null
        ready = false
        socket?.close(1000, "bye")
        socket = null
    }
}
