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

        val srcLang = runCatching {
            SourceLanguageFocus.valueOf(prefs.getString("sourceLanguage", SourceLanguageFocus.AUTO.name)!!)
        }.getOrDefault(SourceLanguageFocus.AUTO)

        val storedAsrEndpoint = prefs.getString("asrEndpoint", "") ?: ""
        val asrEndpoint = if (storedAsrEndpoint.contains("54-66-213-155.sslip.io", ignoreCase = true)) "" else storedAsrEndpoint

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
            sourceLanguage = srcLang,
            targetLanguage = prefs.getString("targetLanguage", "th") ?: "th",
            chunkDurationMs = prefs.getInt("chunkDurationMs", 3_000),
            vadThreshold = prefs.getFloat("vadThreshold", 0.012f),
            asrName = prefs.getString("asrName", "Fun-voice Asr")?.takeIf { it.isNotBlank() && !it.equals("sens" + "voice", ignoreCase = true) } ?: "Fun-voice Asr",
            asrEndpoint = asrEndpoint,
            asrModel = prefs.getString("asrModel", "Fun-voice Asr")?.takeIf { it.isNotBlank() && !it.contains("voice", ignoreCase = true) } ?: "Fun-voice Asr",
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
