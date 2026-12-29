package com.lazysubx.app.data

enum class ProcessingMode(val displayName: String) {
    FUNVOICE_GEMINI("Fun-voice ASR → Gemini แปล"),
    GEMINI_AUDIO_GEMINI("Gemini Audio ASR → Gemini แปล"),
    GEMINI_LIVE("Gemini Live แปลสดโดยตรง"),
    GEMINI_LIVE_TRANSLATE_PREVIEW("Gemini 3.5 Live Translate Preview")
}

enum class TranslationProvider(val displayName: String) {
    GEMINI("Gemini Context-Aware (ASR + Translation)"),
    GEMINI_CHUNK("Gemini 3.5 Flash Lite (ตัดช่วง)"),
    GEMINI_TEXT("Fun-voice Asr + Gemini"),
    GOOGLE_DIRECT("Google แปลตรง"),
    NVIDIA("NVIDIA NIM")
}

enum class SourceLanguageFocus(val code: String, val label: String) {
    AUTO("auto", "Auto Detect (เน้นญี่ปุ่น / จีน)"),
    JAPANESE("ja", "ญี่ปุ่น (Japanese)"),
    CHINESE("zh", "จีน (Chinese)"),
    ENGLISH("en", "อังกฤษ (English)"),
    KOREAN("ko", "เกาหลี (Korean)")
}

data class UserSettings(
    val overlayX: Int = -1,
    val overlayY: Int = -1,
    val overlayWidthDp: Int = 340,
    val overlayHeightDp: Int = 128,
    val fontSizeSp: Float = 18f,
    val backgroundAlpha: Float = 0.78f,
    val sentenceNewLine: Boolean = false,
    val bilingual: Boolean = false,
    val overlayAutoHideMs: Long = 5_000L,
    val playTranslatedAudio: Boolean = false,
    val translatedVolume: Float = 1.0f,
    val geminiFlashTestMode: Boolean = false,
    val geminiLiveEnabled: Boolean = false,
    val processingMode: ProcessingMode = ProcessingMode.FUNVOICE_GEMINI,
    val geminiLiveModel: String = "gemini-4-live-translate",
    val geminiLiveTranslatePreviewModel: String = "gemini-3.5-live-translate-preview",

    val sourceLanguage: SourceLanguageFocus = SourceLanguageFocus.AUTO,
    val targetLanguage: String = "th",
    val chunkDurationMs: Int = 3_000,
    val vadThreshold: Float = 0.012f,

    // ASR (Fun-voice Asr)
    val asrName: String = "Fun-voice Asr",
    val asrEndpoint: String = "",
    val asrModel: String = "funasr-nano",
    val asrApiKey: String = "",

    // Context-aware Gemini text translation (REST)
    val geminiModel: String = "gemini-3.5-flash-lite",
    val geminiApiKey: String = "",

    // NVIDIA NIM
    val translationProvider: TranslationProvider = TranslationProvider.GEMINI,
    val translatorName: String = "nvidia",
    val translatorEndpoint: String = "https://integrate.api.nvidia.com/v1",
    val translatorModel: String = "nvidia/nemotron-3.5-lightning-30b-a3b",
    val translatorApiKey: String = "",
    val systemPrompt: String = DEFAULT_PROMPT,
) {
    companion object {
        const val DEFAULT_PROMPT =
            "แปลคำพูดภาษาญี่ปุ่นหรือจีนเป็นภาษาไทยแบบภาษาพูดที่เป็นธรรมชาติ กระชับ อ่านแล้วเข้าใจทันทีเหมือนซับหนังจริง " +
            "ใช้ภาษาพูดที่ลื่นไหล ห้ามใช้คำว่า ครับ/ค่ะ เว้นแต่ต้นฉบับสุภาพมาก ตอบเฉพาะคำแปลภาษาไทยล้วนๆ ไม่ต้องใส่วงเล็บหรือคำอธิบาย"
    }
}
