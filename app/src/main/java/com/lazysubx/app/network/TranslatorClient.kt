package com.lazysubx.app.network

import android.util.Base64
import com.lazysubx.app.data.TranslationProvider
import com.lazysubx.app.data.UserSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class TranslatorClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    fun translate(text: String, settings: UserSettings, contextLines: List<String>): Result<String> {
        val clean = sanitizeSubtitle(text)
        if (clean.isBlank()) return Result.success("")
        return when (settings.translationProvider) {
            TranslationProvider.GOOGLE_DIRECT -> translateWithGoogleDirect(clean, settings)
            TranslationProvider.GEMINI_CHUNK, TranslationProvider.GEMINI -> translateTextWithGemini(clean, settings, contextLines)
            else -> translateTextWithGemini(clean, settings, contextLines)
        }
    }

    private fun translateTextWithGemini(text: String, settings: UserSettings, contextLines: List<String>): Result<String> = runCatching {
        val apiKey = settings.geminiApiKey.trim()
        require(apiKey.isNotEmpty()) { "ยังไม่ได้ใส่ Gemini API Key" }
        val model = settings.geminiModel.trim().ifEmpty { "gemini-3.5-flash-lite" }
        val sysPrompt = settings.systemPrompt.trim().ifEmpty {
            "แปลข้อความภาษาญี่ปุ่นหรือจีนเป็นภาษาไทยแบบซับไตเติลธรรมชาติ กระชับ ลื่นไหล ส่งออกเฉพาะคำแปลภาษาไทยล้วนๆ"
        }
        val ctxBlock = if (contextLines.isNotEmpty()) {
            "บริบทประโยคก่อนหน้า:\n" + contextLines.takeLast(6).joinToString("\n") + "\n\n"
        } else ""

        val bodyJson = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", "${ctxBlock}แปลประโยคนี้เป็นไทย:\n$text")))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.3)
                put("maxOutputTokens", 160)
            })
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val raw = executeWithRetry(req)
        run {
            val root = JSONObject(raw)
            val cand = root.optJSONArray("candidates")?.optJSONObject(0)
            val parts = cand?.optJSONObject("content")?.optJSONArray("parts")
            val out = buildString {
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        append(parts.optJSONObject(i)?.optString("text").orEmpty())
                    }
                }
            }
            sanitizeSubtitle(out)
        }
    }

    fun translateAudioDirectWithGemini(pcm16k: ByteArray, settings: UserSettings, contextLines: List<String>): Result<String> = runCatching {
        val apiKey = settings.geminiApiKey.trim()
        require(apiKey.isNotEmpty()) { "ยังไม่ได้ใส่ Gemini API Key" }
        val model = settings.geminiModel.trim().ifEmpty { "gemini-3.5-flash-lite" }
        val sysPrompt = settings.systemPrompt.trim().ifEmpty {
            "แปลเสียงพูดภาษาญี่ปุ่นหรือจีนเป็นภาษาไทยแบบซับไตเติลธรรมชาติ กระชับ ลื่นไหล"
        }
        val wavBytes = pcmToWav(pcm16k, 16000)
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val ctx = if (contextLines.isNotEmpty()) "บริบทก่อนหน้า: ${contextLines.takeLast(5).joinToString(" | ")}\n" else ""

        val parts = JSONArray()
            .put(JSONObject().put("text", "${ctx}แปลเสียงพูดนี้เป็นภาษาไทย:"))
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/wav").put("data", b64)))

        val bodyJson = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            put("generationConfig", JSONObject().put("temperature", 0.3).put("maxOutputTokens", 160))
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val raw = executeWithRetry(req)
        run {
            val root = JSONObject(raw)
            val p = root.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")
            val out = buildString {
                if (p != null) {
                    for (i in 0 until p.length()) append(p.optJSONObject(i)?.optString("text").orEmpty())
                }
            }
            sanitizeSubtitle(out)
        }
    }

    private fun translateWithGoogleDirect(text: String, settings: UserSettings): Result<String> = runCatching {
        val target = settings.targetLanguage.ifBlank { "th" }
        val encoded = URLEncoder.encode(text, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$target&dt=t&q=$encoded"
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val arr = JSONArray(raw).optJSONArray(0)
            val out = buildString {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        append(arr.optJSONArray(i)?.optString(0).orEmpty())
                    }
                }
            }
            sanitizeSubtitle(out)
        }
    }

    suspend fun testConnection(settings: UserSettings): Result<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        when (settings.translationProvider) {
            TranslationProvider.GOOGLE_DIRECT -> translateWithGoogleDirect("こんにちは", settings)
                .map { "Google Direct พร้อมใช้งาน ($it)" }
            else -> translateTextWithGemini("こんにちは", settings, emptyList())
                .map { "Gemini (${settings.geminiModel}) พร้อมใช้งาน ($it)" }
        }
    }

    private fun executeWithRetry(request: Request): String {
        for (attempt in 0..2) {
            try {
                client.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (response.isSuccessful) return raw
                    val retryable = response.code == 429 || response.code in 500..599
                    val message = "HTTP ${response.code}: ${raw.take(160)}"
                    if (!retryable || attempt == 2) error(message)
                    val retryAfterMs = response.header("Retry-After")?.toLongOrNull()?.times(1000L)
                    Thread.sleep((retryAfterMs ?: (500L shl attempt)).coerceIn(500L, 8_000L))
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (io: IOException) {
                if (attempt == 2) throw io
                Thread.sleep(500L shl attempt)
            }
        }
        error("Gemini request failed after retries")
    }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val out = ByteArrayOutputStream(44 + pcm.size)
        val totalDataLen = pcm.size + 36
        val byteRate = sampleRate * 2
        fun writeIntLE(v: Int) {
            out.write(v and 0xff); out.write((v shr 8) and 0xff)
            out.write((v shr 16) and 0xff); out.write((v shr 24) and 0xff)
        }
        fun writeShortLE(v: Int) {
            out.write(v and 0xff); out.write((v shr 8) and 0xff)
        }
        out.write("RIFF".toByteArray()); writeIntLE(totalDataLen); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); writeIntLE(16); writeShortLE(1); writeShortLE(1)
        writeIntLE(sampleRate); writeIntLE(byteRate); writeShortLE(2); writeShortLE(16)
        out.write("data".toByteArray()); writeIntLE(pcm.size); out.write(pcm)
        return out.toByteArray()
    }

    companion object {
        fun sanitizeSubtitle(raw: String): String {
            val cleaned = raw
                .replace(Regex("<\\|[^|]+\\|>"), "")
                .replace("\r", " ")
                .trim()
            if (cleaned.equals("null", ignoreCase = true)) return ""
            return cleaned
        }
    }
}
