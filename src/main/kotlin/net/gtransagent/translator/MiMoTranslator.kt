package net.gtransagent.translator

import net.gtransagent.translator.support.AbstractOpenAiTranslator
import net.gtransagent.translator.support.JsonFormatMode

/**
 * Xiaomi MiMo translator (OpenAI-compatible API).
 * https://mimo.mi.com/docs/zh-CN/quick-start/summary/first-api-call
 */
class MiMoTranslator : AbstractOpenAiTranslator() {

    companion object {
        const val NAME = "MiMo"
    }

    override val defaultUrl: String = "https://api.xiaomimimo.com/v1/chat/completions"
    override val apiKeyEnvVars: List<String> = listOf("MIMO_API_KEY")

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
        if (!skipThinkingParams) {
            val thinkEnabled = enableThinking ?: false
            payload["thinking"] = mapOf("type" to if (thinkEnabled) "enabled" else "disabled")
        }
    }
}
