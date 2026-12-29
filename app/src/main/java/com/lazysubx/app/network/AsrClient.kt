package com.lazysubx.app.network

import com.lazysubx.app.data.SourceLanguageFocus
import com.lazysubx.app.data.UserSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

data class TestResult(val success: Boolean, val message: String, val latencyMs: Long)

class AsrClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun transcribe(pcm16kMono: ByteArray, settings: UserSettings): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(settings.asrEndpoint.isNotBlank()) { "กรุณากำหนด Fun-voice Asr endpoint ของเซิร์ฟเวอร์ส่วนตัว" }
                val wavBytes = pcmToWav(pcm16kMono, sampleRate = 16_000, channels = 1)
                val bodyBuilder = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file",
                        "audio.wav",
                        wavBytes.toRequestBody("audio/wav".toMediaType())
                    )
                    .addFormDataPart("model", settings.asrModel.ifBlank { "Fun-voice Asr" })
                    .addFormDataPart("response_format", "json")

                if (settings.sourceLanguage != SourceLanguageFocus.AUTO) {
                    bodyBuilder.addFormDataPart("language", settings.sourceLanguage.code)
                }

                val reqBuilder = Request.Builder()
                    .url(settings.asrEndpoint.trim())
                    .post(bodyBuilder.build())

                if (settings.asrApiKey.isNotBlank()) {
                    reqBuilder.addHeader("Authorization", "Bearer ${settings.asrApiKey.trim()}")
                }

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code}: ${raw.take(180)}")
                    }
                    parseTranscript(raw)
                }
            }
        }

    suspend fun testConnection(settings: UserSettings): TestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val silentPcm = ByteArray(16_000)
        val result = transcribe(silentPcm, settings)
        val elapsed = System.currentTimeMillis() - start
        result.fold(
            onSuccess = { text ->
                TestResult(
                    success = true,
                    message = "เชื่อมต่อ ${settings.asrName} สำเร็จ (${elapsed}ms)" +
                        if (text.isNotBlank()) " · ผลลัพธ์: $text" else "",
                    latencyMs = elapsed
                )
            },
            onFailure = { err ->
                TestResult(
                    success = false,
                    message = "เชื่อมต่อไม่สำเร็จ: ${err.message}",
                    latencyMs = elapsed
                )
            }
        )
    }

    private fun parseTranscript(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            val json = JSONObject(trimmed)
            return json.optString("text", "").trim()
        }
        return trimmed
    }

    companion object {
        fun pcmToWav(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
            val byteRate = sampleRate * channels * 2
            val totalDataLen = pcm.size + 36
            val out = ByteArrayOutputStream(pcm.size + 44)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray())
                putInt(totalDataLen)
                put("WAVE".toByteArray())
                put("fmt ".toByteArray())
                putInt(16)
                putShort(1)
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort((channels * 2).toShort())
                putShort(16)
                put("data".toByteArray())
                putInt(pcm.size)
            }
            out.write(header.array())
            out.write(pcm)
            return out.toByteArray()
        }
    }
}
