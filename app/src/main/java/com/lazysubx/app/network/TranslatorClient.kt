package com.lazysubx.app.network

import com.lazysubx.app.data.UserSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class TranslatorClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    fun translate(text: String, settings: UserSettings, contextLines: List<String>): Result<String> {
        val source = sanitizeSubtitle(text)
        if (source.isBlank()) return Result.success("")
        return translateWithGemini(source, settings, contextLines)
    }

    private fun translateWithGemini(
        source: String,
        settings: UserSettings,
        contextLines: List<String>
    ): Result<String> = runCatching {
        val apiKey = settings.geminiApiKey.trim()
        require(apiKey.isNotEmpty()) { "กรุณาใส่ Gemini API Key" }

        val model = settings.geminiModel.trim().ifBlank { DEFAULT_MODEL }
        require(model.matches(Regex("[A-Za-z0-9._-]+"))) { "ชื่อ Gemini Model ไม่ถูกต้อง" }

        val customPrompt = settings.systemPrompt.trim().ifBlank { UserSettings.DEFAULT_PROMPT }
        val systemPrompt = """
            $customPrompt

            กติกาบังคับ:
            - แปลข้อความต้นฉบับเป็นภาษาไทยเท่านั้น
            - ใช้ภาษาไทยธรรมชาติแบบบทสนทนาและซับไตเติล กระชับแต่ห้ามตัดความหมาย
            - รักษาชื่อบุคคล ชื่อสถานที่ ตัวเลข และความสัมพันธ์ของผู้พูดให้ถูกต้อง
            - ใช้บริบทก่อนหน้าเพื่อช่วยตีความเท่านั้น ห้ามแปลบริบทซ้ำ
            - ห้ามตอบคำอธิบาย คำเกริ่น Markdown, JSON, XML, code block หรือข้อความกำกับ
            - ห้ามเพิ่มเนื้อหาที่ไม่มีในต้นฉบับ
            - ส่งกลับเฉพาะคำแปลภาษาไทย ไม่มีเครื่องหมายครอบข้อความ
        """.trimIndent()

        val contextBlock = contextLines
            .map(::sanitizeSubtitle)
            .filter { it.isNotBlank() }
            .takeLast(MAX_CONTEXT_LINES)
            .joinToString("\n")

        val userText = buildString {
            if (contextBlock.isNotBlank()) {
                append("บริบทก่อนหน้า (ใช้เพื่อทำความเข้าใจเท่านั้น ห้ามแปลซ้ำ):\n")
                append("<context>\n")
                append(contextBlock)
                append("\n</context>\n\n")
            }
            append("ข้อความต้นฉบับที่ต้องแปลเพียงข้อความเดียว:\n")
            append("<source>\n")
            append(source)
            append("\n</source>")
        }

        val requestJson = JSONObject().apply {
            put("systemInstruction", JSONObject().put(
                "parts", JSONArray().put(JSONObject().put("text", systemPrompt))
            ))
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userText)))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                put("topP", 0.85)
                put("maxOutputTokens", 256)
            })
        }

        val request = Request.Builder()
            .url("$API_BASE/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(requestJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val raw = executeWithRetry(request)
        val root = JSONObject(raw)
        val candidate = root.optJSONArray("candidates")?.optJSONObject(0)
            ?: error(root.optJSONObject("error")?.optString("message") ?: "Gemini ไม่ส่งผลลัพธ์กลับมา")

        val finishReason = candidate.optString("finishReason")
        if (finishReason == "SAFETY" || finishReason == "RECITATION") {
            error("Gemini ไม่สามารถส่งคำแปลของข้อความนี้ได้ ($finishReason)")
        }

        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
            ?: error("รูปแบบคำตอบจาก Gemini ไม่ถูกต้อง")
        val output = buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.has("text")) append(part.optString("text"))
            }
        }
        val translated = sanitizeSubtitle(output)
        if (translated.isBlank()) error("Gemini ส่งคำแปลว่างกลับมา")
        translated
    }

    suspend fun testConnection(settings: UserSettings): Result<String> =
        withContext(Dispatchers.IO) {
            translateWithGemini("こんにちは。テストです。", settings, emptyList())
                .map { "Gemini พร้อมใช้งาน: $it" }
        }

    private fun executeWithRetry(request: Request): String {
        var lastError: Throwable? = null
        for (attempt in 0 until MAX_ATTEMPTS) {
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) return body

                    val apiMessage = runCatching {
                        JSONObject(body).optJSONObject("error")?.optString("message")
                    }.getOrNull().orEmpty()
                    val message = apiMessage.ifBlank { "HTTP ${response.code}: ${body.take(180)}" }
                    val retryable = response.code == 429 || response.code in 500..599
                    if (!retryable || attempt == MAX_ATTEMPTS - 1) error(message)
                    lastError = IOException(message)
                    val retryAfter = response.header("Retry-After")?.toLongOrNull()
                    Thread.sleep(((retryAfter ?: (1L shl attempt)) * 1000L).coerceIn(500L, 5000L))
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (error: IOException) {
                lastError = error
                if (attempt == MAX_ATTEMPTS - 1) throw error
                Thread.sleep(500L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("Gemini request failed")
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private const val API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
        private const val MAX_CONTEXT_LINES = 4
        private const val MAX_ATTEMPTS = 2
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun sanitizeSubtitle(raw: String): String {
            var value = raw
                .replace(Regex("<\\|[^|]+\\|>"), "")
                .replace("\r", " ")
                .trim()

            if (value.isBlank() || value.equals("null", ignoreCase = true)) return ""

            // Unwrap only common accidental formatting; preserve actual dialogue punctuation.
            if (value.startsWith("```")) {
                value = value.replace(Regex("^\\`\\`\\`(?:text|json)?\\s*", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s*\\`\\`\\`$"), "")
                    .trim()
            }

            if (value.startsWith("{") && value.endsWith("}")) {
                val unwrapped = runCatching {
                    val obj = JSONObject(value)
                    listOf("translation", "translatedText", "text", "result")
                        .firstNotNullOfOrNull { key -> obj.optString(key).takeIf { it.isNotBlank() && it != "null" } }
                }.getOrNull()
                if (!unwrapped.isNullOrBlank()) value = unwrapped.trim()
            }

            value = value
                .replace(Regex("^(?:คำแปล|คำแปลภาษาไทย|translation)\\s*[:：-]\\s*", RegexOption.IGNORE_CASE), "")
                .trim()
            return value
        }
    }
}
