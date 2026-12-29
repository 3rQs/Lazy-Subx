package com.lazysubx.app.network

import android.util.Base64
import com.lazysubx.app.data.TranslationProvider
import com.lazysubx.app.data.UserSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class TranslatorClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun translate(
        text: String,
        settings: UserSettings,
        recentContext: List<String> = emptyList()
    ): Result<String> = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isBlank()) return@withContext Result.success("")
        when (settings.translationProvider) {
            TranslationProvider.GOOGLE_DIRECT -> translateGoogleDirect(clean, settings.targetLanguage)
            TranslationProvider.GEMINI, TranslationProvider.GEMINI_CHUNK, TranslationProvider.GEMINI_TEXT ->
                translateTextWithGemini(clean, settings, recentContext)
            TranslationProvider.NVIDIA -> translateNvidiaNim(clean, settings, recentContext)
        }
    }

    suspend fun translateAudioDirectWithGemini(
        pcm16kMono: ByteArray,
        settings: UserSettings,
        recentContext: List<String> = emptyList()
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = settings.geminiApiKey.trim()
            require(apiKey.isNotBlank()) { "กรุณากรอก Gemini API Key ก่อนใช้งาน" }
            val model = settings.geminiModel.ifBlank { "gemini-3.5-flash-lite" }.trim()
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"

            val wavBytes = AsrClient.pcmToWav(pcm16kMono, sampleRate = 16_000, channels = 1)
            val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)

            val contextHint = if (recentContext.isNotEmpty()) {
                "บริบทคำแปลก่อนหน้า (เพื่อความต่อเนื่อง):\n${recentContext.takeLast(3).joinToString("\n")}\n\n"
            } else ""

            val instructionText = "${contextHint}ฟังเสียงพูดในไฟล์นี้แล้วแปลเป็นภาษาไทยธรรมชาติทันที (ถ้าไม่มีเสียงพูดหรือมีแต่เสียงดนตรี/เสียงรบกวน ให้ตอบค่าว่าง):"

            val payload = JSONObject().apply {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", settings.systemPrompt.ifBlank { UserSettings.DEFAULT_PROMPT })))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("inlineData", JSONObject().apply {
                            put("mimeType", "audio/wav")
                            put("data", b64)
                        }))
                        put(JSONObject().put("text", instructionText))
                    })
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.25)
                    put("maxOutputTokens", 256)
                })
            }

            executeGeminiRequest(url, payload)
        }
    }

    suspend fun testGemini(settings: UserSettings): TestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val sample = "おはようございます。今日はすごくいい天気だね！"
        val res = translateTextWithGemini(sample, settings, emptyList())
        val elapsed = System.currentTimeMillis() - start
        res.fold(
            onSuccess = { out -> TestResult(true, "Gemini สำเร็จ (${elapsed}ms): \"$out\"", elapsed) },
            onFailure = { err -> TestResult(false, "Gemini ล้มเหลว: ${err.message}", elapsed) }
        )
    }

    suspend fun testConnection(settings: UserSettings): TestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val sample = "おはようございます。今日はいい天気ですね。"
        val res = when (settings.translationProvider) {
            TranslationProvider.GOOGLE_DIRECT -> translateGoogleDirect(sample, settings.targetLanguage)
            TranslationProvider.GEMINI, TranslationProvider.GEMINI_CHUNK, TranslationProvider.GEMINI_TEXT ->
                translateTextWithGemini(sample, settings, emptyList())
            TranslationProvider.NVIDIA -> translateNvidiaNim(sample, settings, emptyList())
        }
        val elapsed = System.currentTimeMillis() - start
        res.fold(
            onSuccess = { translated ->
                TestResult(true, "สำเร็จ (${elapsed}ms): \"$translated\"", elapsed)
            },
            onFailure = { err ->
                TestResult(false, "ล้มเหลว: ${err.message}", elapsed)
            }
        )
    }

    private fun translateTextWithGemini(
        text: String,
        settings: UserSettings,
        recentContext: List<String>
    ): Result<String> = runCatching {
        val apiKey = settings.geminiApiKey.trim()
        require(apiKey.isNotBlank()) { "กรุณากรอก Gemini API Key ก่อนใช้งาน" }
        val model = settings.geminiModel.ifBlank { "gemini-3.5-flash-lite" }.trim()
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"

        val userPrompt = buildString {
            if (recentContext.isNotEmpty()) {
                append("บริบทก่อนหน้า:\n")
                append(recentContext.takeLast(3).joinToString("\n"))
                append("\n\nประโยคล่าสุดที่ต้องแปล:\n")
            }
            append(text)
        }

        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", settings.systemPrompt.ifBlank { UserSettings.DEFAULT_PROMPT })))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.25)
                put("maxOutputTokens", 256)
            })
        }

        executeGeminiRequest(url, payload)
    }

    private fun executeGeminiRequest(url: String, payload: JSONObject): String {
        val req = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Gemini HTTP ${resp.code}: ${body.take(220)}")
            }
            val json = JSONObject(body)
            val candidates = json.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val parts = candidates.getJSONObject(0)
                .optJSONObject("content")
                ?.optJSONArray("parts") ?: return ""

            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (p.optBoolean("thought", false)) continue
                if (!p.isNull("text")) sb.append(p.optString("text", ""))
            }
            return sanitizeSubtitle(sb.toString())
        }
    }

    private fun translateNvidiaNim(
        text: String,
        settings: UserSettings,
        recentContext: List<String>
    ): Result<String> = runCatching {
        val baseUrl = settings.translatorEndpoint.trim().trimEnd('/')
        val url = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
        val apiKey = settings.translatorApiKey.trim()
        require(apiKey.isNotBlank()) { "กรุณากรอก API Key ของ NVIDIA ก่อนใช้งาน" }

        val userContent = if (recentContext.isNotEmpty()) {
            "บริบทก่อนหน้า:\n${recentContext.takeLast(2).joinToString("\n")}\n\nแปลประโยคนี้:\n$text"
        } else text

        val messages = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", settings.systemPrompt.ifBlank { UserSettings.DEFAULT_PROMPT })
            })
            put(JSONObject().apply {
                put("role", "user")
                put("content", userContent)
            })
        }

        val payload = JSONObject().apply {
            put("model", settings.translatorModel.ifBlank { "nvidia/nemotron-3.5-lightning-30b-a3b" })
            put("messages", messages)
            put("temperature", 0.3)
            put("top_p", 0.9)
            put("max_tokens", 512)
            put("stream", false)
            put("chat_template_kwargs", JSONObject().apply {
                put("enable_thinking", false)
            })
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("NVIDIA HTTP ${resp.code}: ${body.take(220)}")
            }
            val json = JSONObject(body)
            val msg = json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")

            val rawContent = if (msg.isNull("content")) "" else msg.optString("content", "")
            val cleaned = rawContent
                .replace(Regex("<think>[\\s\\S]*?</think>"), "")
                .trim()
            sanitizeSubtitle(cleaned)
        }
    }

    private fun translateGoogleDirect(text: String, targetLang: String): Result<String> = runCatching {
        val encoded = URLEncoder.encode(text, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetLang&dt=t&q=$encoded"
        val req = Request.Builder()
            .url(url)
            .addHeader("User-Agent", "Mozilla/5.0")
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Google Translate HTTP ${resp.code}")
            val outer = JSONArray(body)
            val segments = outer.getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONArray(i)
                val part = seg?.optString(0).orEmpty()
                sb.append(part)
            }
            sanitizeSubtitle(sb.toString())
        }
    }

    companion object {
        private val JUNK_PATTERNS = listOf(
            "ไม่มีข้อความ", "ไม่มีเสียงพูด", "ค่าว่าง", "คำแปล:", "null", "(empty)"
        )

        fun sanitizeSubtitle(raw: String): String {
            val s = raw.trim()
                .removePrefix("\"")
                .removeSuffix("\"")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (s.isBlank()) return ""
            val lower = s.lowercase()
            if (JUNK_PATTERNS.any { lower.contains(it) }) return ""
            val stripped = s.replace(Regex("[\\s.,!?。、！？…\\-~()\\[\\]（）【】·'\"]+"), "")
            if (stripped.isEmpty()) return ""
            return s.trimEnd('.', '。')
        }
    }
}
