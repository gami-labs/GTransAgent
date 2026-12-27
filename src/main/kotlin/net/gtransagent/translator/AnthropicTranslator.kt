package net.gtransagent.translator

import io.grpc.Status
import net.gtransagent.core.PublicConfig
import net.gtransagent.internal.CommonUtils
import net.gtransagent.internal.LangCodes
import net.gtransagent.translator.base.LanguageGroupedTranslator
import net.gtransagent.translator.support.JsonFormatMode
import net.gtransagent.translator.support.LlmTranslationSupport
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.URL
import java.util.*

/**
 * Anthropic Claude Messages API translator aligned with gaminik-server ClaudeRepository:
 * - Uses top-level "system" field and explicit max_tokens = 8192;
 * - Enables native output_config.format (json_schema) on Claude 4.5 / Haiku 5.5+ with automatic fallback;
 * - Disables extended thinking by default for low latency (with automatic fallback if rejected);
 * - Extracts text blocks while skipping thinking blocks and detecting refusal/content filtering.
 */
class AnthropicTranslator : LanguageGroupedTranslator() {
    private val logger: Logger = LoggerFactory.getLogger(this::class.java)

    val DEFAULT_SYSTEM_PROMPTS = """
        You are a professional translation processor. Strictly follow:
        1. Maintain strict ID-text correspondence
        2. Detect and correct OCR errors (e.g., character confusion, missing symbols)
        3. Apply vocabulary replacements during translation
        4. Preserve JSON structure with proper escaping
        5. Output only required translations
    """.trimIndent()

    val DEFAULT_USER_PROMPTS = """
        Translate JSON entries to {{targetLang}}:
        
        Input Format:
        [{"id":1,"text":"Source Text"}]
        
        Output Format:
        {"translations":[{"id":1,"text":"Translated Text"}]}
        
        Vocabulary (case-{{glossarySensitive}}):
        {{glossaryList}}
        
        Instructions:
        1. Processing sequence:
           - Phase 1: Fix OCR errors (e.g., 1↔l, 0↔O, missing punctuation)
           - Phase 2: Translate text while applying vocabulary replacements
           - Phase 3: Ensure JSON-safe escaping for all outputs
        2. Preserve numerical values and technical codes unchanged
        3. Never add explanations or non-requested content
        
        
        BEGIN INPUT:
        {{original}}
    """.trimIndent()

    companion object {
        const val NAME = "Anthropic"
        private const val ANTHROPIC_VERSION = "2023-06-01"
        private const val JSON_MAX_TOKENS = 8192
    }

    private var url: String = "https://api.anthropic.com/v1/messages"
    private var systemPrompts = DEFAULT_SYSTEM_PROMPTS
    private var userPrompts = DEFAULT_USER_PROMPTS
    private var enableThinking: Boolean? = null

    private val engineAndModelMap: MutableMap<String, String> = mutableMapOf()
    private val supportedEngines: MutableList<PublicConfig.TranslateEngine> = mutableListOf()
    private lateinit var apiKey: String

    override fun getName(): String = NAME

    override fun isSupported(srcLanguage: String, targetLanguage: String): Boolean = true

    override fun isSupported(targetLanguage: String): Boolean = true

    override fun getSupportedEngines(): List<PublicConfig.TranslateEngine> = supportedEngines

    override fun init(configs: Map<*, *>): Boolean {
        supportedEngines.clear()
        engineAndModelMap.clear()

        val configuredUrl = (configs["url"] as? String)?.trim()
        if (!configuredUrl.isNullOrBlank()) {
            url = configuredUrl
        }

        try {
            URL(url)
        } catch (_: Exception) {
            logger.error("AnthropicTranslator init failed, url is invalid: $url")
            return false
        }

        apiKey = LlmTranslationSupport.resolveApiKey(configs["apiKey"] as? String, "ANTHROPIC_API_KEY")
        if (apiKey.isBlank()) {
            logger.error("AnthropicTranslator init failed, Anthropic apiKey not found. Please set apiKey in Anthropic.yaml or ANTHROPIC_API_KEY in environment.")
            return false
        }

        mConcurrent = (configs["concurrent"] as? Int) ?: 1
        enableThinking = configs["enableThinking"] as? Boolean
        systemPrompts = ((configs["systemPrompts"] as? String) ?: DEFAULT_SYSTEM_PROMPTS).trim()
        userPrompts = ((configs["userPrompts"] as? String) ?: DEFAULT_USER_PROMPTS).trim()

        val rawEngineMapping = configs["engineMapping"] as? Map<*, *>
        if (rawEngineMapping.isNullOrEmpty()) {
            logger.error("AnthropicTranslator init failed, engineMapping is null or empty")
            return false
        }

        try {
            rawEngineMapping.forEach { (rawCode, rawValue) ->
                val engineCode = (rawCode as? String)?.trim().orEmpty()
                val value = rawValue as Map<*, *>
                val engineName = (value["name"] as? String)?.trim().orEmpty()
                val engineModel = (value["model"] as? String)?.trim().orEmpty()

                if (engineCode.isBlank() || engineName.isBlank() || engineModel.isBlank()) {
                    logger.error("AnthropicTranslator init failed, blank engineMapping entry: code='$engineCode', name='$engineName', model='$engineModel'")
                    return false
                }

                supportedEngines.add(PublicConfig.TranslateEngine().apply {
                    code = engineCode
                    name = engineName
                })
                engineAndModelMap[engineCode] = engineModel
            }
        } catch (e: Exception) {
            logger.error("AnthropicTranslator init failed, engineMapping is invalid: $e")
            return false
        }

        logger.info("AnthropicTranslator init success, url: $url, supportedEngines: $supportedEngines, engineModels: $engineAndModelMap")
        return true
    }

    private fun formatSystemPromptWords(
        srcLangName: String,
        targetLangName: String,
        glossaryIgnoreCase: Boolean
    ): String {
        return systemPrompts
            .replace("{{targetLang}}", LangCodes.langNameUppercase(targetLangName))
            .replace("{{srcLang}}", LangCodes.langNameUppercase(srcLangName))
            .replace("{{glossarySensitive}}", if (glossaryIgnoreCase) "insensitive" else "sensitive")
            .trim()
    }

    private fun formatPromptWords(
        srcLangName: String,
        targetLangName: String,
        glossaryWords: List<Pair<String, String>>?,
        glossaryIgnoreCase: Boolean,
        text: String
    ): String {
        val glossaryListStr = if (glossaryWords.isNullOrEmpty()) {
            ""
        } else {
            val map = linkedMapOf<String, String>()
            glossaryWords.forEach { (src, tgt) -> map[src] = tgt }
            LlmTranslationSupport.gson.toJson(map)
        }
        return userPrompts
            .replace("{{targetLang}}", LangCodes.langNameUppercase(targetLangName))
            .replace("{{srcLang}}", LangCodes.langNameUppercase(srcLangName))
            .replace("{{glossaryList}}", glossaryListStr)
            .replace("{{glossarySensitive}}", if (glossaryIgnoreCase) "insensitive" else "sensitive")
            .replace("{{original}}", text)
    }

    private fun supportedJsonModes(modelName: String): List<JsonFormatMode> {
        return if (modelName.lowercase(Locale.ROOT).startsWith("claude-3")) {
            listOf(JsonFormatMode.PROMPT_ONLY)
        } else {
            listOf(JsonFormatMode.JSON_SCHEMA, JsonFormatMode.PROMPT_ONLY)
        }
    }

    override fun sendRequest(
        requestId: String,
        sourceLang: String,
        targetLang: String,
        inputs: List<String>,
        engineCode: String,
        glossaryWords: List<Pair<String, String>>?,
        glossaryIgnoreCase: Boolean,
        previousTranslationInputs: List<String>,
        customPrompt: String
    ): List<String> {
        try {
            val modelName = engineAndModelMap[engineCode]
            if (modelName.isNullOrBlank()) {
                logger.error("AnthropicTranslator model not found for engineCode: $engineCode")
                throw Status.INVALID_ARGUMENT
                    .withDescription("AnthropicTranslator model not found for engineCode:$engineCode")
                    .asRuntimeException()
            }

            val srcLangName = LangCodes.langCodeToName(sourceLang)
            val targetLangName = LangCodes.langCodeToName(targetLang)

            var systemContent = formatSystemPromptWords(srcLangName, targetLangName, glossaryIgnoreCase)
            if (customPrompt.isNotBlank()) {
                systemContent += "\n$customPrompt"
            }
            if (previousTranslationInputs.isNotEmpty()) {
                systemContent += "\nPrevious translations for context (DO NOT translate, for reference only):\n${
                    previousTranslationInputs.joinToString("\n")
                }"
            }

            val inputStr = CommonUtils.textsToJson(inputs)
            val promptWords = formatPromptWords(
                srcLangName, targetLangName, glossaryWords, glossaryIgnoreCase, inputStr
            )

            val capabilityKey = "$NAME|$url|$modelName"
            val modeChain = supportedJsonModes(modelName)
            var currentJsonMode = LlmTranslationSupport.resolveActiveJsonMode(capabilityKey, modeChain)
            var skipThinking = LlmTranslationSupport.isThinkingParamRejected(capabilityKey)
            val isLegacyClaude3 = modelName.lowercase(Locale.ROOT).startsWith("claude-3")

            val headers = linkedMapOf(
                "x-api-key" to apiKey,
                "anthropic-version" to ANTHROPIC_VERSION,
                "content-type" to "application/json"
            )

            for (negotiationStep in 0..2) {
                val requestMap = linkedMapOf<String, Any>(
                    "model" to modelName,
                    "max_tokens" to JSON_MAX_TOKENS,
                    "system" to systemContent,
                    "messages" to listOf(mapOf("role" to "user", "content" to promptWords))
                )
                if (!skipThinking && !isLegacyClaude3 && enableThinking != true) {
                    requestMap["thinking"] = mapOf("type" to "disabled")
                }
                LlmTranslationSupport.buildAnthropicOutputConfig(currentJsonMode)?.let {
                    requestMap["output_config"] = it
                }

                val payloadJson = LlmTranslationSupport.payloadGson.toJson(requestMap)
                logger.info("AnthropicTranslator translateTexts begin, url: $url, model: $modelName, mode: $currentJsonMode, payload: $payloadJson, src: $sourceLang, target: $targetLang, engine: $engineCode")

                val httpResult = LlmTranslationSupport.executePostWithRetry(
                    client = client,
                    url = url,
                    headers = headers,
                    payloadJson = payloadJson,
                    logger = logger,
                    providerTag = "AnthropicTranslator",
                    secretToRedact = apiKey,
                    maxTransientRetries = 1
                )

                if (httpResult.isSuccessful) {
                    val map = LlmTranslationSupport.gson.fromJson(httpResult.body, Map::class.java)
                        ?: throw Status.UNAVAILABLE
                            .withDescription("AnthropicTranslator returned empty JSON, model:$modelName")
                            .asRuntimeException()

                    val stopReason = map["stop_reason"]?.toString()
                    if (LlmTranslationSupport.isContentFilterFinishReason(stopReason)) {
                        throw Status.UNAVAILABLE
                            .withDescription("AnthropicTranslator content filtered ($stopReason), model:$modelName")
                            .asRuntimeException()
                    }

                    val blocks = (map["content"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
                    val rawText = blocks
                        .filter { it["type"] == "text" }
                        .joinToString("") { it["text"]?.toString().orEmpty() }

                    val normalizedContent = LlmTranslationSupport.normalizeLlmJsonText(rawText)
                    if (normalizedContent.isBlank()) {
                        throw Status.UNAVAILABLE
                            .withDescription("AnthropicTranslator returned empty content (stop_reason=$stopReason), model:$modelName")
                            .asRuntimeException()
                    }

                    val results = CommonUtils.jsonStrToList(normalizedContent, inputs)
                    logger.info("AnthropicTranslator translateTexts end, time: ${httpResult.elapsedMs} ms, mode: $currentJsonMode, result: $results, input: $inputs, src: $sourceLang, target: $targetLang, engine: $engineCode, model: $modelName")
                    return results
                }

                val code = httpResult.code
                val errorSummary = LlmTranslationSupport.extractConciseErrorMessage(httpResult.body, apiKey)

                if (LlmTranslationSupport.isUnsupportedFormatError(code, httpResult.body)) {
                    val downgraded = LlmTranslationSupport.downgradeJsonMode(capabilityKey, currentJsonMode, modeChain)
                    if (downgraded != null) {
                        logger.warn("AnthropicTranslator output_config unsupported (HTTP $code) for $modelName, downgrading to $downgraded, err:$errorSummary")
                        currentJsonMode = downgraded
                        continue
                    }
                }

                if (!skipThinking && LlmTranslationSupport.isUnsupportedThinkingError(code, httpResult.body)) {
                    LlmTranslationSupport.markThinkingParamRejected(capabilityKey)
                    skipThinking = true
                    logger.warn("AnthropicTranslator thinking param rejected (HTTP $code) for $modelName, retrying without thinking, err:$errorSummary")
                    continue
                }

                logger.error("AnthropicTranslator return code invalid, engine:$engineCode, model:$modelName, code:$code, error:$errorSummary, input:$inputs")
                val description = if (errorSummary.isNotEmpty()) {
                    "AnthropicTranslator return code invalid, model:$modelName, code:$code, detail:$errorSummary"
                } else {
                    "AnthropicTranslator return code invalid, model:$modelName, code:$code"
                }
                throw Status.UNAVAILABLE.withDescription(description).asRuntimeException()
            }

            throw Status.UNAVAILABLE
                .withDescription("AnthropicTranslator capability negotiation exhausted, model:$modelName")
                .asRuntimeException()
        } catch (e: Exception) {
            logger.warn("AnthropicTranslator failure, engine:$engineCode, input:$inputs, error:$e", e)
            throw e
        }
    }
}
