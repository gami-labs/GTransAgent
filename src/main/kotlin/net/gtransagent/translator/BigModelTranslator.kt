package net.gtransagent.translator

import net.gtransagent.translator.support.AbstractOpenAiTranslator
import net.gtransagent.translator.support.JsonFormatMode
import java.util.*

/**
 * Zhipu BigModel (ChatGLM) translator aligned with gaminik-server ChatGLMRepository:
 * - Negotiates json_object -> prompt-only with automatic "json" keyword safeguard;
 * - For GLM-5.3 always-on thinking models (e.g. glm-5.3-flashx, glm-5.3-flash), passes
 *   thinking = {"type": "enabled"} with reasoning_effort = "low" by default to minimize thinking latency;
 * - Sets max_tokens = 8192 so reasoning tokens do not truncate JSON translation output.
 */
class BigModelTranslator : AbstractOpenAiTranslator() {

    companion object {
        const val NAME = "BigModel"
        private const val DEFAULT_JSON_MAX_TOKENS = 8192

        internal fun isAlwaysOnThinkingGlm(modelName: String): Boolean {
            return modelName.trim().lowercase(Locale.ROOT).startsWith("glm-5.3")
        }

        internal fun isLegacyNonThinkingGlm4(modelName: String): Boolean {
            val lower = modelName.trim().lowercase(Locale.ROOT)
            return lower.startsWith("glm-4-") || lower == "glm-4"
        }
    }

    override val defaultUrl: String = "https://open.bigmodel.cn/api/paas/v4/chat/completions"
    override val apiKeyEnvVars: List<String> = listOf("BIGMODEL_API_KEY", "CHATGLM_API_KEY", "ZHIPUAI_API_KEY")

    override fun getName(): String = NAME

    override fun resolveJsonModeChain(targetUrl: String, modelName: String): List<JsonFormatMode> {
        return listOf(JsonFormatMode.JSON_OBJECT, JsonFormatMode.PROMPT_ONLY)
    }

    override fun customizePayload(
        payload: MutableMap<String, Any>,
        targetUrl: String,
        modelName: String,
        useResponsesApi: Boolean,
        activeJsonMode: JsonFormatMode,
        skipThinkingParams: Boolean
    ) {
        payload["max_tokens"] = DEFAULT_JSON_MAX_TOKENS
        if (skipThinkingParams) {
            return
        }

        if (isAlwaysOnThinkingGlm(modelName)) {
            payload["thinking"] = mapOf("type" to "enabled")
            if (enableThinking != true) {
                payload["reasoning_effort"] = "low"
            }
        } else if (!isLegacyNonThinkingGlm4(modelName)) {
            val thinkEnabled = enableThinking ?: false
            payload["thinking"] = mapOf("type" to if (thinkEnabled) "enabled" else "disabled")
        } else if (enableThinking != null) {
            payload["thinking"] = mapOf("type" to if (enableThinking!!) "enabled" else "disabled")
        }
    }
}
