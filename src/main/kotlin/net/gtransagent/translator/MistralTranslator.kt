package net.gtransagent.translator

import net.gtransagent.translator.support.AbstractOpenAiTranslator
import net.gtransagent.translator.support.JsonFormatMode

/**
 * Mistral AI translator aligned with gaminik-server MistralRepository:
 * - Prioritizes strict json_schema (response_format) to eliminate malformed "id" keys occasionally
 *   emitted under plain json_object mode, automatically falling back to json_object / prompt-only if unsupported.
 */
class MistralTranslator : AbstractOpenAiTranslator() {

    companion object {
        const val NAME = "Mistral"
    }

    override val defaultUrl: String = "https://api.mistral.ai/v1/chat/completions"
    override val apiKeyEnvVars: List<String> = listOf("MISTRAL_API_KEY")

    override fun getName(): String = NAME

    override fun buildHeaders(targetUrl: String, modelName: String): Map<String, String> {
        return linkedMapOf(
            "Authorization" to "Bearer $apiKey",
            "Content-Type" to "application/json",
            "Accept" to "application/json"
        )
    }

    override fun resolveJsonModeChain(targetUrl: String, modelName: String): List<JsonFormatMode> {
        return listOf(JsonFormatMode.JSON_SCHEMA, JsonFormatMode.JSON_OBJECT, JsonFormatMode.PROMPT_ONLY)
    }
}
