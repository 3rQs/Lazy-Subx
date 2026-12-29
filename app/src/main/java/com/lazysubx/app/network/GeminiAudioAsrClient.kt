package com.lazysubx.app.network

import com.lazysubx.app.data.SourceLanguageFocus
import com.lazysubx.app.data.UserSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Experimental Gemini-audio ASR path.
 * Audio is transcribed verbatim first; the existing TranslatorClient then translates
 * that transcript into Thai as a separate request.
 */
class GeminiAudioAsrClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    suspend fun transcribe(pcm16kMono: ByteArray, settings: UserSettings): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(settings.geminiApiKey.isNotBlank()) { "กรุณาใส่ Gemini API Key" }
                require(pcm16kMono.isNotEmpty()) { "ไม่มีข้อมูลเสียงสำหรับถอดความ" }

                val wav = AsrClient.pcmToWav(pcm16kMono, 16_000, 1)
                val languageInstruction = when (settings.sourceLanguage) {
                    SourceLanguageFocus.JAPANESE -> "The spoken language is Japanese."
                    SourceLanguageFocus.CHINESE -> "The spoken language is Chinese."
                    SourceLanguageFocus.ENGLISH -> "The spoken language is English."
                    SourceLanguageFocus.KOREAN -> "The spoken language is Korean."
                    SourceLanguageFocus.AUTO -> "Detect the spoken language automatically, especially Japanese or Chinese."
                }
                val prompt = """
                    Transcribe the supplied audio verbatim.
                    $languageInstruction
                    Preserve the original spoken language and writing system.
                    Do NOT translate, summarize, paraphrase, explain, or invent words.
                    Return only the words that are actually audible. If speech is unclear, omit only the unclear fragment.
                    Output plain text only.
                """.trimIndent()

                val payload = JSONObject().put(
                    "contents",
                    JSONArray().put(JSONObject().put("role", "user").put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", prompt))
                            .put(JSONObject().put("inlineData", JSONObject()
                                .put("mimeType", "audio/wav")
                                .put("data", Base64.getEncoder().encodeToString(wav)))
                            )
                    ))
                ).put("generationConfig", JSONObject()
                    .put("temperature", 0.0)
                    .put("maxOutputTokens", 512)
                )

                val model = settings.geminiModel.trim().ifBlank { TranslatorClient.DEFAULT_MODEL }
                val request = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    .header("x-goog-api-key", settings.geminiApiKey.trim())
                    .header("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                client.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val message = runCatching {
                            JSONObject(raw).optJSONObject("error")?.optString("message")
                        }.getOrNull().orEmpty()
                        error(message.ifBlank { "Gemini Audio ASR HTTP ${response.code}: ${raw.take(180)}" })
                    }
                    val root = JSONObject(raw)
                    val candidate = root.optJSONArray("candidates")?.optJSONObject(0)
                        ?: error(root.optJSONObject("error")?.optString("message") ?: "Gemini Audio ASR ไม่ส่งผลลัพธ์")
                    val finishReason = candidate.optString("finishReason")
                    if (finishReason == "SAFETY" || finishReason == "RECITATION") {
                        error("Gemini Audio ASR ไม่สามารถถอดเสียงช่วงนี้ได้ ($finishReason)")
                    }
                    val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
                        ?: error("รูปแบบผลลัพธ์ Gemini Audio ASR ไม่ถูกต้อง")
                    val transcript = buildString {
                        for (i in 0 until parts.length()) {
                            val part = parts.optJSONObject(i) ?: continue
                            if (part.has("text")) append(part.optString("text"))
                        }
                    }.trim()
                    if (transcript.isBlank()) error("Gemini Audio ASR ส่งข้อความว่าง")
                    transcript
                }
            }
        }
}
