package net.gtransagent.translator

import net.gtransagent.translator.support.AbstractOpenAiTranslator
import net.gtransagent.translator.support.JsonFormatMode

/**
 * xAI Grok translator aligned with gaminik-server GrokRepository (e.g. grok-4-1-fast-non-reasoning):
 * - Prioritizes strict json_schema Structured Outputs with automatic fallback to json_object / prompt-only;
 * - Sends reasoning_effort = "low" only for reasoning models when thinking is explicitly disabled.
 */
class XAITranslator : AbstractOpenAiTranslator() {

    companion object {
        const val NAME = "xAI"
    }

    override val defaultUrl: String = "https://api.x.ai/v1/chat/completions"
    override val apiKeyEnvVars: List<String> = listOf("XAI_API_KEY")

    override fun getName(): String = NAME

    override fun resolveJsonModeChain(targetUrl: String, modelName: String): List<JsonFormatMode> {
        return listOf(JsonFormatMode.JSON_SCHEMA, JsonFormatMode.JSON_OBJECT, JsonFormatMode.PROMPT_ONLY)
    }

    override fun customizePayload(
        payload: MutableMap<String, Any>,
        targetUrl: String,
        modelName: String,
        useResponsesApi: Boolean,
        activeJsonMode: JsonFormatMode,
        skipThinkingParams: Boolean
    ) {
        if (!skipThinkingParams &&
            enableThinking == false &&
            !modelName.contains("non-reasoning", ignoreCase = true)
        ) {
            payload["reasoning_effort"] = "low"
        }
    }
}
