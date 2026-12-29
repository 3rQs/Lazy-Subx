package com.lazysubx.app.data

enum class TranslationProvider(val displayName: String) {
    GEMINI("Gemini ฟังเสียงแปลตรง (แนะนำ)"),
    GEMINI_TEXT("Sensvoice + Gemini แปล"),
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
    // ---- Overlay geometry & appearance ----
    val overlayX: Int = -1,
    val overlayY: Int = -1,
    val overlayWidthDp: Int = 340,
    val overlayHeightDp: Int = 128,
    val fontSizeSp: Float = 18f,
    val backgroundAlpha: Float = 0.78f,
    val bilingual: Boolean = false,
    val overlayAutoHideMs: Long = 5_000L,
    val playTranslatedAudio: Boolean = false,
    val translatedVolume: Float = 1.0f,
    val geminiFlashTestMode: Boolean = false,

    // ---- Language & Audio Capture ----
    val sourceLanguage: SourceLanguageFocus = SourceLanguageFocus.AUTO,
    val targetLanguage: String = "th",
    val chunkDurationMs: Int = 3_500,
    val vadThreshold: Float = 0.012f,

    // ---- ASR Settings (Sensvoice) ----
    val asrName: String = "Sensvoice",
    val asrEndpoint: String = "https://54-66-213-155.sslip.io/v1/audio/transcriptions",
    val asrModel: String = "Sensvoice",
    val asrApiKey: String = "",

    // ---- Gemini Settings (Default: gemini-3.5-flash-lite) ----
    val geminiModel: String = "gemini-3.5-flash-lite",
    val geminiApiKey: String = "",

    // ---- NVIDIA / OpenAI-compatible Translator Settings ----
    val translationProvider: TranslationProvider = TranslationProvider.GEMINI,
    val translatorName: String = "nvidia",
    val translatorEndpoint: String = "https://integrate.api.nvidia.com/v1",
    val translatorModel: String = "nvidia/nemotron-3.5-lightning-30b-a3b",
    val translatorApiKey: String = "",
    val systemPrompt: String = DEFAULT_PROMPT,
) {
    companion object {
        const val DEFAULT_PROMPT =
            "แปลคำพูดภาษาญี่ปุ่นหรือจีนเป็นภาษาไทยแบบภาษาพูดที่เป็นธรรมชาติ กระชับ อ่านแล้วเข้าใจทันทีเหมือนซับหนังจริง\n" +
            "กฎเหล็ก:\n" +
            "1. ใช้ภาษาพูดไทยธรรมชาติ ห้ามใช้คำว่า \"ครับ/ค่ะ\" ห้ามแปลแข็งหรือทางการเกินจริง\n" +
            "2. ตอบเฉพาะคำแปลภาษาไทยล้วนๆ ห้ามใส่วงเล็บ ห้ามใส่อธิบาย ห้ามใส่จุด \".\" ท้ายประโยค\n" +
            "3. ถ้าไม่มีเสียงพูด เป็นเสียงดนตรี หรือเสียงรบกวน ให้ตอบกลับเป็นค่าว่างทันที (ห้ามพิมพ์คำว่า ไม่มีข้อความ หรือ ค่าว่าง)"
    }
}
