package net.gtransagent.translator

import net.gtransagent.translator.support.AbstractOpenAiTranslator
import net.gtransagent.translator.support.JsonFormatMode
import java.util.*

/**
 * OpenAI / Azure OpenAI translator aligned with gaminik-server ChatGPTRepository:
 * - Supports OpenAI Responses API (/v1/responses, e.g. gpt-6-luna, gpt-5.4-nano) with strict text.format JSON Schema
 *   and reasoning.effort = "none" when thinking is disabled;
 * - Supports OpenAI Chat Completions (/v1/chat/completions, e.g. gpt-4o-mini) and Azure OpenAI deployments
 *   with strict response_format JSON Schema and automatic fallback to json_object / prompt-only.
 */
class OpenAITranslator : AbstractOpenAiTranslator() {

    companion object {
        const val NAME = "OpenAI"

        internal fun isNonReasoningOpenAiModel(modelName: String): Boolean {
            val lower = modelName.trim().lowercase(Locale.ROOT)
            return lower.startsWith("gpt-3.5") ||
                lower.startsWith("gpt-4o") ||
                lower.startsWith("gpt-4.1") ||
                lower.startsWith("gpt-4-") ||
                lower == "gpt-4" ||
                lower.startsWith("chatgpt-4o")
        }

        internal fun isAzureOpenAiUrl(targetUrl: String): Boolean {
            return targetUrl.contains(".openai.azure.com", ignoreCase = true)
        }
    }

    override val defaultUrl: String = "https://api.openai.com/v1/responses"
    override val apiKeyEnvVars: List<String> = listOf("OPENAI_API_KEY", "AZURE_OPENAI_API_KEY")

    override fun getName(): String = NAME

    override fun isResponsesApiEndpoint(targetUrl: String, modelName: String): Boolean {
        return !isAzureOpenAiUrl(targetUrl) && targetUrl.trimEnd('/').endsWith("/responses", ignoreCase = true)
    }

    override fun shouldIncludeModelField(targetUrl: String): Boolean {
        return !isAzureOpenAiUrl(targetUrl) || !targetUrl.contains("/deployments/", ignoreCase = true)
    }

    override fun buildHeaders(targetUrl: String, modelName: String): Map<String, String> {
        return if (isAzureOpenAiUrl(targetUrl)) {
            linkedMapOf("api-key" to apiKey, "Content-Type" to "application/json")
        } else {
            super.buildHeaders(targetUrl, modelName)
        }
    }

    override fun resolveJsonModeChain(targetUrl: String, modelName: String): List<JsonFormatMode> {
        return if (modelName.trim().lowercase(Locale.ROOT).startsWith("gpt-3.5")) {
            listOf(JsonFormatMode.JSON_OBJECT, JsonFormatMode.PROMPT_ONLY)
        } else {
            listOf(JsonFormatMode.JSON_SCHEMA, JsonFormatMode.JSON_OBJECT, JsonFormatMode.PROMPT_ONLY)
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
        if (skipThinkingParams || isNonReasoningOpenAiModel(modelName)) {
            return
        }
        val thinkEnabled = enableThinking
        if (useResponsesApi) {
            if (thinkEnabled != true) {
                payload["reasoning"] = mapOf("effort" to "none")
            }
        } else if (thinkEnabled == false) {
            payload["reasoning_effort"] = "minimal"
        }
    }

    override fun applyMinMaxTokens(
        payload: MutableMap<String, Any>,
        modelName: String,
        useResponsesApi: Boolean,
        minMaxTokens: Int
    ) {
        if (useResponsesApi) {
            val existing = (payload["max_output_tokens"] as? Number)?.toInt() ?: 0
            if (existing < minMaxTokens) {
                payload["max_output_tokens"] = minMaxTokens
            }
        } else if (isNonReasoningOpenAiModel(modelName)) {
            val existing = (payload["max_tokens"] as? Number)?.toInt() ?: 0
            if (existing < minMaxTokens) {
                payload["max_tokens"] = minMaxTokens
            }
        } else {
            val existing = (payload["max_completion_tokens"] as? Number)?.toInt() ?: 0
            if (existing < minMaxTokens) {
                payload["max_completion_tokens"] = minMaxTokens
            }
        }
    }
}
