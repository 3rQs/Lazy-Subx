package com.lazysubx.app.network

import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.lazysubx.app.data.UserSettings
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class GeminiLiveWebSocketClient(
    private val onStatus: (String, Boolean) -> Unit,
    private val onTranslatedDelta: (String) -> Unit,
    private val onSourceDelta: (String) -> Unit,
    private val onTurnComplete: () -> Unit,
    private val onAudioOutPcm24k: (ByteArray) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionSeq = AtomicLong(0L)

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var isReady: Boolean = false
    @Volatile private var closedByUser: Boolean = false
    @Volatile private var latestSettings: UserSettings? = null
    @Volatile private var reconnectAttempt: Int = 0

    private var pendingReconnect: Runnable? = null
    private var handshakeWatchdog: Runnable? = null

    fun connect(settings: UserSettings) {
        closedByUser = false
        latestSettings = settings
        reconnectAttempt = 0
        cancelTimers()
        openSocket(settings)
    }

    private fun openSocket(settings: UserSettings) {
        if (closedByUser) return
        val apiKey = settings.geminiApiKey.trim()
        if (apiKey.isEmpty()) {
            onStatus("กรุณาใส่ Gemini API Key ก่อนใช้งาน", false)
            return
        }

        val sid = sessionSeq.incrementAndGet()
        isReady = false
        runCatching { webSocket?.cancel() }
        webSocket = null

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .build()

        onStatus(
            if (reconnectAttempt == 0) "กำลังเชื่อมต่อ Gemini Live..."
            else "กำลังเชื่อมต่อใหม่ (ครั้งที่ $reconnectAttempt)...",
            false
        )

        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (sid != sessionSeq.get() || closedByUser) {
                    ws.close(1000, "stale")
                    return
                }
                val setupMsg = buildSetupJson(settings)
                val sent = ws.send(setupMsg)
                if (!sent) {
                    scheduleReconnect(sid, "ส่งคำสั่งตั้งค่าไม่สำเร็จ")
                    return
                }
                startHandshakeWatchdog(sid, ws)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (sid != sessionSeq.get() || closedByUser) return
                handleServerJson(sid, text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (sid != sessionSeq.get() || closedByUser) return
                handleServerJson(sid, bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                if (sid != sessionSeq.get()) return
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (sid != sessionSeq.get() || closedByUser) return
                isReady = false
                cancelWatchdog()
                scheduleReconnect(sid, "การเชื่อมต่อถูกปิด ($code)")
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (sid != sessionSeq.get() || closedByUser) return
                isReady = false
                cancelWatchdog()
                val codeInfo = response?.code?.let { "HTTP $it" } ?: (t.message ?: "เน็ตสะดุด")
                scheduleReconnect(sid, codeInfo)
            }
        })
        webSocket = ws
    }

    private fun startHandshakeWatchdog(sid: Long, ws: WebSocket) {
        cancelWatchdog()
        val task = Runnable {
            if (sid == sessionSeq.get() && !isReady && !closedByUser) {
                runCatching { ws.cancel() }
                scheduleReconnect(sid, "เซิร์ฟเวอร์ตอบช้าเกิน 10 วิ")
            }
        }
        handshakeWatchdog = task
        mainHandler.postDelayed(task, 10_000L)
    }

    private fun cancelWatchdog() {
        handshakeWatchdog?.let { mainHandler.removeCallbacks(it) }
        handshakeWatchdog = null
    }

    private fun cancelTimers() {
        cancelWatchdog()
        pendingReconnect?.let { mainHandler.removeCallbacks(it) }
        pendingReconnect = null
    }

    private fun scheduleReconnect(sid: Long, reason: String) {
        if (closedByUser || sid != sessionSeq.get()) return
        cancelTimers()
        reconnectAttempt++
        val delayMs = when (reconnectAttempt) {
            1 -> 1500L
            2 -> 3000L
            3 -> 5000L
            else -> 8000L
        }
        onStatus("เชื่อมต่อใหม่ใน ${delayMs / 1000} วิ ($reason)", false)
        val task = Runnable {
            val s = latestSettings
            if (!closedByUser && s != null && sid == sessionSeq.get()) {
                openSocket(s)
            }
        }
        pendingReconnect = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun buildSetupJson(settings: UserSettings): String {
        val sysPrompt = settings.systemPrompt.trim().ifEmpty {
            "แปลเสียงพูดภาษาญี่ปุ่นหรือจีนเป็นภาษาไทยแบบซับไตเติลธรรมชาติ กระชับ ลื่นไหล ไม่ต้องอธิบายเพิ่ม"
        }
        val setup = JSONObject().apply {
            put("model", "models/gemini-4-live-translate")
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
            })
            put("outputAudioTranscription", JSONObject())
            put("inputAudioTranscription", JSONObject())
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
            })
        }
        return JSONObject().put("setup", setup).toString()
    }

    private fun handleServerJson(sid: Long, raw: String) {
        runCatching {
            val obj = JSONObject(raw)
            if (obj.has("setupComplete")) {
                cancelWatchdog()
                isReady = true
                reconnectAttempt = 0
                onStatus("Gemini Live พร้อมแปลสด", true)
                return
            }
            if (obj.has("goAway")) {
                isReady = false
                scheduleReconnect(sid, "รีเฟรชเซสชันอัตโนมัติ")
                return
            }
            val sc = obj.optJSONObject("serverContent") ?: return
            sc.optJSONObject("outputTranscription")?.optString("text")?.let { txt ->
                if (txt.isNotEmpty()) onTranslatedDelta(txt)
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.let { txt ->
                if (txt.isNotEmpty()) onSourceDelta(txt)
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType")
                    val b64 = inline.optString("data")
                    if (mime.startsWith("audio/pcm") && b64.isNotEmpty()) {
                        val pcm = Base64.decode(b64, Base64.DEFAULT)
                        onAudioOutPcm24k(pcm)
                    }
                }
            }
            if (sc.optBoolean("turnComplete", false)) {
                onTurnComplete()
            }
        }
    }

    fun sendPcm16kChunk(pcm: ByteArray, length: Int) {
        val ws = webSocket ?: return
        if (!isReady || closedByUser || length <= 0) return
        val b64 = Base64.encodeToString(pcm, 0, length, Base64.NO_WRAP)
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", b64)
            )
        ).toString()
        val ok = ws.send(payload)
        if (!ok) {
            isReady = false
            scheduleReconnect(sessionSeq.get(), "ส่งเสียงไม่ผ่าน")
        }
    }

    fun close() {
        closedByUser = true
        sessionSeq.incrementAndGet()
        isReady = false
        cancelTimers()
        runCatching { webSocket?.close(1000, "bye") }
        webSocket = null
    }
}
