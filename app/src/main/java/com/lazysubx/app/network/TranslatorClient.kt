package com.lazysubx.app.network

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
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun translate(text: String, settings: UserSettings): Result<String> =
        withContext(Dispatchers.IO) {
            val clean = text.trim()
            if (clean.isBlank()) return@withContext Result.success("")
            when (settings.translationProvider) {
                TranslationProvider.GOOGLE_DIRECT -> translateGoogleDirect(clean, settings.targetLanguage)
                TranslationProvider.NVIDIA, TranslationProvider.GEMINI -> translateNvidiaNim(clean, settings)
            }
        }

    suspend fun testConnection(settings: UserSettings): TestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val sample = "おはようございます。今日はいい天気ですね。"
        val res = translate(sample, settings)
        val elapsed = System.currentTimeMillis() - start
        res.fold(
            onSuccess = { translated ->
                TestResult(
                    success = true,
                    message = "สำเร็จ (${elapsed}ms): \"$translated\"",
                    latencyMs = elapsed
                )
            },
            onFailure = { err ->
                TestResult(
                    success = false,
                    message = "ล้มเหลว: ${err.message}",
                    latencyMs = elapsed
                )
            }
        )
    }

    private fun translateNvidiaNim(text: String, settings: UserSettings): Result<String> = runCatching {
        val baseUrl = settings.translatorEndpoint.trim().trimEnd('/')
        val url = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
        val apiKey = settings.translatorApiKey.trim()
        require(apiKey.isNotBlank()) { "กรุณากรอก API Key ของ NVIDIA ก่อนใช้งาน" }

        val messages = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", settings.systemPrompt.ifBlank { UserSettings.DEFAULT_PROMPT })
            })
            put(JSONObject().apply {
                put("role", "user")
                put("content", text)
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

            require(cleaned.isNotBlank()) { "โมเดลไม่ได้ส่งข้อความคำแปลกลับมา" }
            cleaned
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
            sb.toString().trim()
        }
    }
}
