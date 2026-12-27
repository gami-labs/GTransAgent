package net.gtransagent.translator

import net.gtransagent.translator.support.AbstractOpenAiTranslator
import net.gtransagent.translator.support.JsonFormatMode

/**
 * DeepSeek translator aligned with gaminik-server DeepSeekRepository:
 * - Official DeepSeek / Volcengine Ark / Aliyun Bailian negotiate json_object -> prompt-only
 *   (SiliconFlow directly uses prompt-only because SiliconFlow returns code 20024 for json_object);
 * - Dispatches channel-appropriate thinking toggle (enable_thinking on Bailian/SiliconFlow vs
 *   thinking = {"type": "disabled"|"enabled"} on official DeepSeek/Ark);
 * - Sets max_tokens = 8192 to prevent long JSON batch truncation.
 */
class DeepSeekTranslator : AbstractOpenAiTranslator() {

    companion object {
        const val NAME = "DeepSeek"
        private const val DEFAULT_JSON_MAX_TOKENS = 8192
    }

    override val defaultUrl: String = "https://api.deepseek.com/chat/completions"
    override val apiKeyEnvVars: List<String> = listOf("DEEPSEEK_API_KEY")

    private var reasoningEffort: String? = null

    override fun getName(): String = NAME

    override fun readExtraConfigs(configs: Map<*, *>) {
        reasoningEffort = (configs["reasoningEffort"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun resolveJsonModeChain(targetUrl: String, modelName: String): List<JsonFormatMode> {
        return if (targetUrl.contains("siliconflow", ignoreCase = true)) {
            listOf(JsonFormatMode.PROMPT_ONLY)
        } else {
            listOf(JsonFormatMode.JSON_OBJECT, JsonFormatMode.PROMPT_ONLY)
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
        payload["max_tokens"] = DEFAULT_JSON_MAX_TOKENS
        if (!skipThinkingParams) {
            val thinkEnabled = enableThinking ?: false
            if (targetUrl.contains("siliconflow", ignoreCase = true) ||
                targetUrl.contains("aliyuncs.com", ignoreCase = true)
            ) {
                payload["enable_thinking"] = thinkEnabled
            } else {
                payload["thinking"] = mapOf("type" to if (thinkEnabled) "enabled" else "disabled")
                if (thinkEnabled && !reasoningEffort.isNullOrBlank()) {
                    payload["reasoning_effort"] = reasoningEffort!!
                }
            }
        }
    }
}
