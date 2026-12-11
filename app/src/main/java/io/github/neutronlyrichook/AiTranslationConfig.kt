package io.github.neutronlyrichook

import android.content.Context
import android.content.SharedPreferences

/**
 * AI translation configuration aligned with `lyricon-source` (`AiConfig` + `AiTranslationOptions`).
 */
data class AiTranslationConfig(
    val baseUrl: String = LyricAiTranslator.DEFAULT_OPENAI_BASE_URL,
    val apiKey: String = "",
    val model: String = "",
    val temperature: Float = 0.7f,
    val topP: Float = 1.0f,
    val presencePenalty: Float = 0.3f,
    val frequencyPenalty: Float = 0.3f,
    val targetLanguage: String = "简体中文",
    val stylePrompt: String = LyricAiTranslator.DEFAULT_STYLE_PROMPT,
    val ignoreChinese: Boolean = true,
    val autoTranslate: Boolean = false,
    val googleFallback: Boolean = true,
    val googleBaseUrl: String = LyricAiTranslator.DEFAULT_GOOGLE_URL,
    val bingFallback: Boolean = true,
    val bingBaseUrl: String = LyricAiTranslator.DEFAULT_BING_URL
) {
    val isAiUsable: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() &&
            (apiKey.isNotBlank() || baseUrl.trim().startsWith("http://", ignoreCase = true))

    val hasAnyEngine: Boolean
        get() = isAiUsable || googleFallback || bingFallback
}

class AiTranslationConfigStore(context: Context) {
    private val appCtx = context.applicationContext ?: context
    private val prefs: SharedPreferences =
        appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun load(): AiTranslationConfig = AiTranslationConfig(
        baseUrl = prefs.getString("base_url", LyricAiTranslator.DEFAULT_OPENAI_BASE_URL)
            ?.ifBlank { LyricAiTranslator.DEFAULT_OPENAI_BASE_URL }
            ?: LyricAiTranslator.DEFAULT_OPENAI_BASE_URL,
        apiKey = prefs.getString("api_key", "") ?: "",
        model = prefs.getString("model", "") ?: "",
        temperature = prefs.getFloat("temperature", 0.7f).coerceIn(0f, 2f),
        topP = prefs.getFloat("top_p", 1.0f).coerceIn(0f, 1f),
        presencePenalty = prefs.getFloat("presence_penalty", 0.3f).coerceIn(-2f, 2f),
        frequencyPenalty = prefs.getFloat("frequency_penalty", 0.3f).coerceIn(-2f, 2f),
        targetLanguage = prefs.getString("target_language", "简体中文")?.ifBlank { "简体中文" } ?: "简体中文",
        stylePrompt = prefs.getString("style_prompt", LyricAiTranslator.DEFAULT_STYLE_PROMPT)
            ?.ifBlank { LyricAiTranslator.DEFAULT_STYLE_PROMPT }
            ?: LyricAiTranslator.DEFAULT_STYLE_PROMPT,
        ignoreChinese = prefs.getBoolean("ignore_chinese", true),
        autoTranslate = prefs.getBoolean("auto_translate", false),
        googleFallback = prefs.getBoolean("google_fallback", true),
        googleBaseUrl = prefs.getString("google_url", LyricAiTranslator.DEFAULT_GOOGLE_URL)
            ?.ifBlank { LyricAiTranslator.DEFAULT_GOOGLE_URL }
            ?: LyricAiTranslator.DEFAULT_GOOGLE_URL,
        bingFallback = prefs.getBoolean("bing_fallback", true),
        bingBaseUrl = prefs.getString("bing_url", LyricAiTranslator.DEFAULT_BING_URL)
            ?.ifBlank { LyricAiTranslator.DEFAULT_BING_URL }
            ?: LyricAiTranslator.DEFAULT_BING_URL
    )

    fun save(cfg: AiTranslationConfig) {
        prefs.edit()
            .putString("base_url", cfg.baseUrl.trim())
            .putString("api_key", cfg.apiKey.trim())
            .putString("model", cfg.model.trim())
            .putFloat("temperature", cfg.temperature.coerceIn(0f, 2f))
            .putFloat("top_p", cfg.topP.coerceIn(0f, 1f))
            .putFloat("presence_penalty", cfg.presencePenalty.coerceIn(-2f, 2f))
            .putFloat("frequency_penalty", cfg.frequencyPenalty.coerceIn(-2f, 2f))
            .putString("target_language", cfg.targetLanguage.trim().ifBlank { "简体中文" })
            .putString("style_prompt", cfg.stylePrompt.ifBlank { LyricAiTranslator.DEFAULT_STYLE_PROMPT })
            .putBoolean("ignore_chinese", cfg.ignoreChinese)
            .putBoolean("auto_translate", cfg.autoTranslate)
            .putBoolean("google_fallback", cfg.googleFallback)
            .putString("google_url", cfg.googleBaseUrl.trim().ifBlank { LyricAiTranslator.DEFAULT_GOOGLE_URL })
            .putBoolean("bing_fallback", cfg.bingFallback)
            .putString("bing_url", cfg.bingBaseUrl.trim().ifBlank { LyricAiTranslator.DEFAULT_BING_URL })
            .apply()
    }

    fun resetDefaults(): AiTranslationConfig {
        prefs.edit().clear().apply()
        return AiTranslationConfig()
    }

    companion object {
        private const val PREF_NAME = "neutron_lyric_ai_prefs"
    }
}
