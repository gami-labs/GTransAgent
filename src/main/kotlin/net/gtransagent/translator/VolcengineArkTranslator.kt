package net.gtransagent.translator

import net.gtransagent.translator.support.AbstractOpenAiTranslator
import net.gtransagent.translator.support.JsonFormatMode
import java.util.*

/**
 * Volcengine Ark (Doubao / DeepSeek) translator aligned with gaminik-server DoubaoRepository & DeepSeekRepository:
 * - Negotiates json_schema -> json_object -> assistant "{" prefill -> prompt-only for Doubao endpoints,
 *   and json_object -> prompt-only (with max_tokens = 8192) for DeepSeek endpoints;
 * - Explicitly disables deep thinking by default (thinking = {"type": "disabled"}) on Doubao-Seed / DeepSeek V3.2
 *   to avoid multi-second reasoning overhead, automatically stripping the parameter on legacy non-thinking models.
 */
class VolcengineArkTranslator : AbstractOpenAiTranslator() {

    companion object {
        const val NAME = "VolcengineArk"
        private const val DEEPSEEK_JSON_MAX_TOKENS = 8192

        internal fun isKnownNonThinkingArkModel(modelName: String): Boolean {
            val lower = modelName.trim().lowercase(Locale.ROOT)
            return lower.startsWith("doubao-1-5-") ||
                lower.startsWith("doubao-1.5-") ||
                lower.startsWith("moonshot-") ||
                lower == "deepseek-v3-250324"
        }
    }

    override val defaultUrl: String = "https://ark.cn-beijing.volces.com/api/v3/chat/completions"
    override val apiKeyEnvVars: List<String> = listOf("VOLCENGINE_ARK_API_KEY", "ARK_API_KEY", "DOUBAO_API_KEY")

    override fun getName(): String = NAME

    override fun resolveJsonModeChain(targetUrl: String, modelName: String): List<JsonFormatMode> {
        return if (modelName.lowercase(Locale.ROOT).contains("deepseek")) {
            listOf(JsonFormatMode.JSON_OBJECT, JsonFormatMode.PROMPT_ONLY)
        } else {
            listOf(
                JsonFormatMode.JSON_SCHEMA,
                JsonFormatMode.JSON_OBJECT,
                JsonFormatMode.ASSISTANT_PREFILL,
                JsonFormatMode.PROMPT_ONLY
            )
        }
    }

    override fun customizePayload(
        payload: MutableMap<String, Any>,
        targetUrl: String,
        modelName: String,
        useResponsesApi: Boolean,
        activeJsonMode: JsonFormatMode,
        skipThinkingParams: Boolean
    ) {
        if (modelName.lowercase(Locale.ROOT).contains("deepseek")) {
            payload["max_tokens"] = DEEPSEEK_JSON_MAX_TOKENS
        }
        if (!skipThinkingParams && !isKnownNonThinkingArkModel(modelName)) {
            val thinkEnabled = enableThinking ?: false
            payload["thinking"] = mapOf("type" to if (thinkEnabled) "enabled" else "disabled")
        }
    }
}
