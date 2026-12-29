package com.lazysubx.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class SettingsRepository(context: Context) {
    private val prefs = context.getSharedPreferences("lazy_subx_settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private fun load(): UserSettings {
        val provider = runCatching {
            TranslationProvider.valueOf(prefs.getString("translationProvider", TranslationProvider.GEMINI.name)!!)
        }.getOrDefault(TranslationProvider.GEMINI)

        val processingMode = runCatching {
            ProcessingMode.valueOf(prefs.getString("processingMode", ProcessingMode.FUNVOICE_GEMINI.name)!!)
        }.getOrDefault(ProcessingMode.FUNVOICE_GEMINI)

        val srcLang = runCatching {
            SourceLanguageFocus.valueOf(prefs.getString("sourceLanguage", SourceLanguageFocus.AUTO.name)!!)
        }.getOrDefault(SourceLanguageFocus.AUTO)

        val asrEndpoint = prefs.getString("asrEndpoint", "") ?: ""
        // Migrate the Preview model out of the old shared Live setting.
        val savedLiveModel = prefs.getString("geminiLiveModel", null)
        val liveModel = savedLiveModel
            ?.takeIf { it.isNotBlank() && it != "gemini-3.5-live-translate-preview" }
            ?: "gemini-4-live"
        val liveTranslatePreviewModel = prefs.getString(
            "geminiLiveTranslatePreviewModel",
            if (savedLiveModel == "gemini-3.5-live-translate-preview") savedLiveModel else "gemini-3.5-live-translate-preview"
        ) ?: "gemini-3.5-live-translate-preview"

        return UserSettings(
            overlayX = prefs.getInt("overlayX", -1),
            overlayY = prefs.getInt("overlayY", -1),
            overlayWidthDp = prefs.getInt("overlayWidthDp", 340),
            overlayHeightDp = prefs.getInt("overlayHeightDp", 128),
            fontSizeSp = prefs.getFloat("fontSizeSp", 18f),
            backgroundAlpha = prefs.getFloat("backgroundAlpha", 0.78f),
            sentenceNewLine = prefs.getBoolean("sentence_new_line", false),
        bilingual = prefs.getBoolean("bilingual", false),
            overlayAutoHideMs = prefs.getLong("overlayAutoHideMs", 5_000L),
            playTranslatedAudio = prefs.getBoolean("playTranslatedAudio", false),
            translatedVolume = prefs.getFloat("translatedVolume", 1.0f),
            geminiFlashTestMode = prefs.getBoolean("geminiFlashTestMode", false),
            // Gemini 4 Live Translate requires Vertex AI OAuth + a project-scoped backend token broker.
            // Do not enable the API-key-only WebSocket path; it cannot authenticate to this model.
            geminiLiveEnabled = false,
            processingMode = processingMode,
            geminiLiveModel = liveModel,
            geminiLiveTranslatePreviewModel = liveTranslatePreviewModel,
            sourceLanguage = srcLang,
            targetLanguage = prefs.getString("targetLanguage", "th") ?: "th",
            chunkDurationMs = prefs.getInt("chunkDurationMs", 3_000),
            vadThreshold = prefs.getFloat("vadThreshold", 0.012f),
            asrName = prefs.getString("asrName", "Fun-voice Asr")?.takeIf { it.isNotBlank() && !it.equals("sens" + "voice", ignoreCase = true) } ?: "Fun-voice Asr",
            asrEndpoint = asrEndpoint,
            asrModel = prefs.getString("asrModel", null)
                ?.takeIf { it.isNotBlank() && !it.equals("Fun-voice Asr", ignoreCase = true) }
                ?: "funasr-nano",
            asrApiKey = prefs.getString("asrApiKey", "") ?: "",
            geminiModel = prefs.getString("geminiModel", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite",
            geminiApiKey = prefs.getString("geminiApiKey", "") ?: "",
            translationProvider = provider,
            translatorName = prefs.getString("translatorName", "nvidia") ?: "nvidia",
            translatorEndpoint = prefs.getString("translatorEndpoint", "https://integrate.api.nvidia.com/v1")
                ?: "https://integrate.api.nvidia.com/v1",
            translatorModel = prefs.getString("translatorModel", "nvidia/nemotron-3.5-lightning-30b-a3b")
                ?: "nvidia/nemotron-3.5-lightning-30b-a3b",
            translatorApiKey = prefs.getString("translatorApiKey", "") ?: "",
            systemPrompt = prefs.getString("systemPrompt", UserSettings.DEFAULT_PROMPT) ?: UserSettings.DEFAULT_PROMPT,
        )
    }

    fun update(transform: (UserSettings) -> UserSettings): UserSettings {
        var next = _settings.value
        _settings.update { current ->
            transform(current).also { next = it }
        }
        save(next)
        return next
    }

    fun exportSettingsJson(includeSecrets: Boolean = false): String {
        val s = _settings.value
        return org.json.JSONObject().apply {
            put("format", "lazy-subx-settings")
            put("version", 1)
            put("overlayX", s.overlayX)
            put("overlayY", s.overlayY)
            put("overlayWidthDp", s.overlayWidthDp)
            put("overlayHeightDp", s.overlayHeightDp)
            put("fontSizeSp", s.fontSizeSp.toDouble())
            put("backgroundAlpha", s.backgroundAlpha.toDouble())
            put("sentenceNewLine", s.sentenceNewLine)
            put("bilingual", s.bilingual)
            put("overlayAutoHideMs", s.overlayAutoHideMs)
            put("playTranslatedAudio", s.playTranslatedAudio)
            put("translatedVolume", s.translatedVolume.toDouble())
            put("geminiFlashTestMode", s.geminiFlashTestMode)
            put("geminiLiveEnabled", s.geminiLiveEnabled)
            put("processingMode", s.processingMode.name)
            put("geminiLiveModel", s.geminiLiveModel)
            put("geminiLiveTranslatePreviewModel", s.geminiLiveTranslatePreviewModel)
            put("sourceLanguage", s.sourceLanguage.name)
            put("targetLanguage", s.targetLanguage)
            put("chunkDurationMs", s.chunkDurationMs)
            put("vadThreshold", s.vadThreshold.toDouble())
            put("asrName", s.asrName)
            put("asrEndpoint", s.asrEndpoint)
            put("asrModel", s.asrModel)
            put("geminiModel", s.geminiModel)
            put("translationProvider", s.translationProvider.name)
            put("translatorName", s.translatorName)
            put("translatorEndpoint", s.translatorEndpoint)
            put("translatorModel", s.translatorModel)
            put("systemPrompt", s.systemPrompt)
        }.also { json ->
            // API keys are excluded by default so a normal backup can be shared safely.
            if (includeSecrets) {
                json.put("asrApiKey", s.asrApiKey)
                json.put("geminiApiKey", s.geminiApiKey)
                json.put("translatorApiKey", s.translatorApiKey)
            }
        }.toString(2)
    }

    fun importSettingsJson(json: String): UserSettings {
        val root = org.json.JSONObject(json)
        require(root.optString("format") == "lazy-subx-settings") { "ไฟล์นี้ไม่ใช่ไฟล์สำรองการตั้งค่า Lazy-Subx" }
        require(root.optInt("version", 0) in 1..1) { "ไม่รองรับเวอร์ชันไฟล์ตั้งค่านี้" }
        val defaults = UserSettings()
        val current = _settings.value
        val imported = defaults.copy(
            overlayX = root.optInt("overlayX", defaults.overlayX),
            overlayY = root.optInt("overlayY", defaults.overlayY),
            overlayWidthDp = root.optInt("overlayWidthDp", defaults.overlayWidthDp).coerceIn(160, 1200),
            overlayHeightDp = root.optInt("overlayHeightDp", defaults.overlayHeightDp).coerceIn(64, 1200),
            fontSizeSp = root.optDouble("fontSizeSp", defaults.fontSizeSp.toDouble()).toFloat().coerceIn(10f, 48f),
            backgroundAlpha = root.optDouble("backgroundAlpha", defaults.backgroundAlpha.toDouble()).toFloat().coerceIn(0f, 1f),
            sentenceNewLine = root.optBoolean("sentenceNewLine", defaults.sentenceNewLine),
            bilingual = root.optBoolean("bilingual", defaults.bilingual),
            overlayAutoHideMs = root.optLong("overlayAutoHideMs", defaults.overlayAutoHideMs).coerceIn(0L, 60_000L),
            playTranslatedAudio = root.optBoolean("playTranslatedAudio", defaults.playTranslatedAudio),
            translatedVolume = root.optDouble("translatedVolume", defaults.translatedVolume.toDouble()).toFloat().coerceIn(0f, 1f),
            geminiFlashTestMode = root.optBoolean("geminiFlashTestMode", defaults.geminiFlashTestMode),
            geminiLiveEnabled = false,
            processingMode = runCatching { ProcessingMode.valueOf(root.optString("processingMode", defaults.processingMode.name)) }.getOrDefault(defaults.processingMode),
            geminiLiveModel = root.optString("geminiLiveModel", defaults.geminiLiveModel)
                .takeIf { it.isNotBlank() && it != "gemini-3.5-live-translate-preview" } ?: defaults.geminiLiveModel,
            geminiLiveTranslatePreviewModel = root.optString(
                "geminiLiveTranslatePreviewModel",
                root.optString("geminiLiveModel", defaults.geminiLiveTranslatePreviewModel)
                    .takeIf { it == "gemini-3.5-live-translate-preview" } ?: defaults.geminiLiveTranslatePreviewModel
            ).ifBlank { defaults.geminiLiveTranslatePreviewModel },
            sourceLanguage = runCatching { SourceLanguageFocus.valueOf(root.optString("sourceLanguage", defaults.sourceLanguage.name)) }.getOrDefault(defaults.sourceLanguage),
            targetLanguage = root.optString("targetLanguage", defaults.targetLanguage).ifBlank { "th" },
            chunkDurationMs = root.optInt("chunkDurationMs", defaults.chunkDurationMs).coerceIn(1000, 10_000),
            vadThreshold = root.optDouble("vadThreshold", defaults.vadThreshold.toDouble()).toFloat().coerceIn(0.0001f, 0.1f),
            asrName = root.optString("asrName", defaults.asrName),
            asrEndpoint = root.optString("asrEndpoint", defaults.asrEndpoint),
            asrModel = root.optString("asrModel", defaults.asrModel),
            asrApiKey = root.optString("asrApiKey", current.asrApiKey),
            geminiModel = root.optString("geminiModel", defaults.geminiModel),
            geminiApiKey = root.optString("geminiApiKey", current.geminiApiKey),
            translationProvider = runCatching { TranslationProvider.valueOf(root.optString("translationProvider", defaults.translationProvider.name)) }.getOrDefault(defaults.translationProvider),
            translatorName = root.optString("translatorName", defaults.translatorName),
            translatorEndpoint = root.optString("translatorEndpoint", defaults.translatorEndpoint),
            translatorModel = root.optString("translatorModel", defaults.translatorModel),
            translatorApiKey = root.optString("translatorApiKey", current.translatorApiKey),
            systemPrompt = root.optString("systemPrompt", defaults.systemPrompt)
        )
        save(imported)
        _settings.value = imported
        return imported
    }

    private fun save(s: UserSettings) {
        prefs.edit()
            .putInt("overlayX", s.overlayX)
            .putInt("overlayY", s.overlayY)
            .putInt("overlayWidthDp", s.overlayWidthDp)
            .putInt("overlayHeightDp", s.overlayHeightDp)
            .putFloat("fontSizeSp", s.fontSizeSp)
            .putFloat("backgroundAlpha", s.backgroundAlpha)
            .putBoolean("sentence_new_line", s.sentenceNewLine)
            .putBoolean("bilingual", s.bilingual)
            .putLong("overlayAutoHideMs", s.overlayAutoHideMs)
            .putBoolean("playTranslatedAudio", s.playTranslatedAudio)
            .putFloat("translatedVolume", s.translatedVolume)
            .putBoolean("geminiFlashTestMode", s.geminiFlashTestMode)
            .putBoolean("geminiLiveEnabled", s.geminiLiveEnabled)
            .putString("processingMode", s.processingMode.name)
            .putString("geminiLiveModel", s.geminiLiveModel)
            .putString("geminiLiveTranslatePreviewModel", s.geminiLiveTranslatePreviewModel)
            .putString("sourceLanguage", s.sourceLanguage.name)
            .putString("targetLanguage", s.targetLanguage)
            .putInt("chunkDurationMs", s.chunkDurationMs)
            .putFloat("vadThreshold", s.vadThreshold)
            .putString("asrName", s.asrName)
            .putString("asrEndpoint", s.asrEndpoint)
            .putString("asrModel", s.asrModel)
            .putString("asrApiKey", s.asrApiKey)
            .putString("geminiModel", s.geminiModel)
            .putString("geminiApiKey", s.geminiApiKey)
            .putString("translationProvider", s.translationProvider.name)
            .putString("translatorName", s.translatorName)
            .putString("translatorEndpoint", s.translatorEndpoint)
            .putString("translatorModel", s.translatorModel)
            .putString("translatorApiKey", s.translatorApiKey)
            .putString("systemPrompt", s.systemPrompt)
            .apply()
    }
}
