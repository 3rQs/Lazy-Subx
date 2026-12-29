package com.lazysubx.app.network

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveClientTest {
    @Test fun setupRequestsThaiTranslationAndBothTranscriptionStreams() {
        val setup = JSONObject(GeminiLiveClient.buildSetupMessage("gemini-4-live-translate", "th")).getJSONObject("setup")
        assertEquals("models/gemini-4-live-translate", setup.getString("model"))
        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
        assertEquals("th", setup.getJSONObject("generationConfig").getJSONObject("translationConfig").getString("targetLanguageCode"))
    }
    @Test fun liveSetupIncludesNaturalThaiAndPreviousSessionContext() {
        val setup = JSONObject(
            GeminiLiveClient.buildSetupMessage("gemini-4-live-translate", "th", "คนเดิมกำลังอธิบายเหตุการณ์ต่อเนื่อง")
        ).getJSONObject("setup")
        val instruction = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(instruction.contains("natural, concise Thai"))
        assertTrue(instruction.contains("คนเดิมกำลังอธิบายเหตุการณ์ต่อเนื่อง"))
    }

    @Test fun liveSetupIncludesUserTranslationGuidance() {
        val setup = JSONObject(
            GeminiLiveClient.buildSetupMessage("gemini-4-live-translate", "th", "", "คงชื่อเฉพาะและใช้ภาษาไทยธรรมชาติ")
        ).getJSONObject("setup")
        val instruction = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(instruction.contains("คงชื่อเฉพาะและใช้ภาษาไทยธรรมชาติ"))
    }

    @Test fun cumulativeTranscriptSnapshotsAreMergedWithoutDuplicatingText() {
        val transcript = LiveTranscriptAccumulator()
        assertTrue(transcript.append("Hello"))
        assertTrue(transcript.append("Hello world"))
        assertEquals("Hello world", transcript.value)
        assertTrue(!transcript.append("Hello world"))
        transcript.checkpoint()
        assertTrue(transcript.append("Hello world again"))
        assertEquals(" again", transcript.value)
    }

    @Test fun repeatedSpeechDeltasAreNotMistakenForCumulativeSnapshots() {
        val transcript = LiveTranscriptAccumulator()
        transcript.append("Hello")
        transcript.append("Hello")
        assertEquals("HelloHello", transcript.value)
    }

    @Test fun audioFramesUseExactPcm16kMonoProtocol() {
        val frame = ByteArray(GeminiLiveClient.AUDIO_FRAME_BYTES) { (it % 127).toByte() }
        val audio = JSONObject(GeminiLiveClient.buildAudioMessage(frame)).getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertTrue(Base64.getDecoder().decode(audio.getString("data")).contentEquals(frame))
    }
    @Test(expected = IllegalArgumentException::class) fun audioEncoderRejectsIncompleteFrames() {
        GeminiLiveClient.buildAudioMessage(ByteArray(100))
    }
    @Test fun streamEndUsesRealtimeInputAudioStreamEnd() {
        assertTrue(JSONObject(GeminiLiveClient.audioStreamEndMessage()).getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
    }
}
