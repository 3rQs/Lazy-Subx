package com.lazysubx.app.data

enum class TranslationProvider(val displayName: String) {
    NVIDIA("NVIDIA NIM (หลัก)"),
    GOOGLE_DIRECT("Google Translate (แปลตรง)"),
    GEMINI("Gemini")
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
    val bilingual: Boolean = true,
    val overlayAutoHideMs: Long = 5_000L,
    val playTranslatedAudio: Boolean = false,
    val translatedVolume: Float = 1.0f,
    val geminiFlashTestMode: Boolean = false,

    val sourceLanguage: SourceLanguageFocus = SourceLanguageFocus.AUTO,
    val targetLanguage: String = "th",
    val chunkDurationMs: Int = 3_000,
    val vadThreshold: Float = 0.012f,

    val asrName: String = "Sensvoice",
    val asrEndpoint: String = "https://54-66-213-155.sslip.io/v1/audio/transcriptions",
    val asrModel: String = "Sensvoice",
    val asrApiKey: String = "",

    val translationProvider: TranslationProvider = TranslationProvider.NVIDIA,
    val translatorName: String = "nvidia",
    val translatorEndpoint: String = "https://integrate.api.nvidia.com/v1",
    val translatorModel: String = "nvidia/nemotron-3.5-lightning-30b-a3b",
    val translatorApiKey: String = "",
    val systemPrompt: String = DEFAULT_PROMPT,
) {
    companion object {
        const val DEFAULT_PROMPT =
            "คุณคือนักแปลซับไตเติลมืออาชีพ เชี่ยวชาญการแปลภาษาญี่ปุ่นและภาษาจีนเป็นภาษาไทยที่เป็นธรรมชาติ " +
            "เข้าใจบริบทบทสนทนา สแลง และอารมณ์ของตัวละคร แปลให้กระชับ อ่านง่ายเหมือนซับไตเติลจริง " +
            "ตอบกลับเฉพาะคำแปลภาษาไทยเท่านั้น ไม่ต้องอธิบาย ไม่ต้องใส่คำนำหรือเครื่องหมายคำพูด"
    }
}
