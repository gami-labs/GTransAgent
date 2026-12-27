package net.gtransagent.translator

import net.gtransagent.translator.support.AbstractOpenAiTranslator
import net.gtransagent.translator.support.JsonFormatMode
import java.util.*

/**
 * Aliyun Bailian (DashScope OpenAI-compatible) translator aligned with gaminik-server QwenRepository & DeepSeekRepository:
 * - Explicitly disables hybrid thinking by default (enable_thinking = false) for low latency and non-streaming compatibility;
 * - Negotiates strict json_schema -> json_object -> prompt-only for Qwen 3.x models (and json_object -> prompt-only for DeepSeek models).
 */
class AliyunBailianTranslator : AbstractOpenAiTranslator() {

    companion object {
        const val NAME = "AliyunBailian"
        private const val DEEPSEEK_JSON_MAX_TOKENS = 8192
    }

    override val defaultUrl: String = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
    override val apiKeyEnvVars: List<String> = listOf("ALIYUN_BAILIAN_API_KEY", "DASHSCOPE_API_KEY", "QWEN_API_KEY")

    override fun getName(): String = NAME

    override fun resolveJsonModeChain(targetUrl: String, modelName: String): List<JsonFormatMode> {
        return if (modelName.lowercase(Locale.ROOT).contains("deepseek")) {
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
        if (modelName.lowercase(Locale.ROOT).contains("deepseek")) {
            payload["max_tokens"] = DEEPSEEK_JSON_MAX_TOKENS
        }
        if (!skipThinkingParams) {
            payload["enable_thinking"] = enableThinking ?: false
        }
    }
}
