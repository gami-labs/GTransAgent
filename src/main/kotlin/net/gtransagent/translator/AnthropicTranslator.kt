package net.gtransagent.translator

import io.grpc.Status
import net.gtransagent.core.PublicConfig
import net.gtransagent.internal.CommonUtils
import net.gtransagent.internal.LangCodes
import net.gtransagent.translator.base.LanguageGroupedTranslator
import net.gtransagent.translator.support.IBatchLlmTranslator
import net.gtransagent.translator.support.JsonFormatMode
import net.gtransagent.translator.support.LlmChatException
import net.gtransagent.translator.support.LlmContentFilteredException
import net.gtransagent.translator.support.LlmJsonChatResult
import net.gtransagent.translator.support.LlmJsonSchemaType
import net.gtransagent.translator.support.LlmTranslationSupport
import net.gtransagent.translator.support.LlmTransientException
import net.gtransagent.translator.support.ReaderCancellationToken
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Anthropic Claude Messages API translator aligned with gaminik-server ClaudeRepository:
 * - Uses top-level "system" field and explicit max_tokens = 8192;
 * - Enables native output_config.format (json_schema) across all Reader schema types with automatic fallback;
 * - Disables extended thinking by default for low latency (with automatic fallback if rejected);
 * - Supports optional ephemeral prompt caching on shared whole-chapter Part reference prefixes;
 * - Extracts text blocks while skipping thinking blocks and classifying refusal/content filtering.
 */
class AnthropicTranslator : LanguageGroupedTranslator(), IBatchLlmTranslator {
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
        private val rejectedCacheControl = ConcurrentHashMap.newKeySet<String>()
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

    override fun getCustomSystemPromptOrNull(): String? {
        return if (LlmTranslationSupport.isBuiltInBatchSystemPrompt(systemPrompts)) null else systemPrompts
    }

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

    override fun sendJsonChat(
        engineCode: String,
        systemPrompt: String,
        userPrompt: String,
        schemaType: LlmJsonSchemaType,
        cancellation: ReaderCancellationToken?,
        minMaxTokens: Int?,
        cacheableUserPrefix: String?
    ): LlmJsonChatResult {
        val modelName = engineAndModelMap[engineCode]
        if (modelName.isNullOrBlank()) {
            logger.error("AnthropicTranslator model not found for engineCode: $engineCode")
            throw Status.INVALID_ARGUMENT
                .withDescription("AnthropicTranslator model not found for engineCode:$engineCode")
                .asRuntimeException()
        }

        val jsonCapabilityKey = "$NAME|$url|$modelName|$schemaType"
        val baseCapabilityKey = "$NAME|$url|$modelName"
        val modeChain = supportedJsonModes(modelName)
        var currentJsonMode = LlmTranslationSupport.resolveActiveJsonMode(jsonCapabilityKey, modeChain)
        var skipThinking = LlmTranslationSupport.isThinkingParamRejected(baseCapabilityKey)
        var skipCacheControl = baseCapabilityKey in rejectedCacheControl
        val isLegacyClaude3 = modelName.lowercase(Locale.ROOT).startsWith("claude-3")
        val effectiveMaxTokens = maxOf(JSON_MAX_TOKENS, minMaxTokens ?: JSON_MAX_TOKENS)

        val headers = linkedMapOf(
            "x-api-key" to apiKey,
            "anthropic-version" to ANTHROPIC_VERSION,
            "content-type" to "application/json"
        )

        try {
            for (negotiationStep in 0..3) {
                cancellation?.throwIfCancelled()

                val userMessageContent: Any = if (!cacheableUserPrefix.isNullOrBlank()) {
                    if (!skipCacheControl) {
                        listOf(
                            linkedMapOf(
                                "type" to "text",
                                "text" to cacheableUserPrefix,
                                "cache_control" to mapOf("type" to "ephemeral")
                            ),
                            linkedMapOf(
                                "type" to "text",
                                "text" to userPrompt
                            )
                        )
                    } else {
                        "$cacheableUserPrefix\n\n$userPrompt"
                    }
                } else {
                    userPrompt
                }

                val requestMap = linkedMapOf<String, Any>(
                    "model" to modelName,
                    "max_tokens" to effectiveMaxTokens,
                    "system" to systemPrompt,
                    "messages" to listOf(mapOf("role" to "user", "content" to userMessageContent))
                )
                if (!skipThinking && !isLegacyClaude3 && enableThinking != true) {
                    requestMap["thinking"] = mapOf("type" to "disabled")
                }
                LlmTranslationSupport.buildAnthropicOutputConfig(currentJsonMode, schemaType)?.let {
                    requestMap["output_config"] = it
                }

                val payloadJson = LlmTranslationSupport.payloadGson.toJson(requestMap)
                logger.info(
                    "AnthropicTranslator sendJsonChat begin, url: $url, model: $modelName, schema: $schemaType, mode: $currentJsonMode, engine: $engineCode"
                )
                logger.debug("AnthropicTranslator payload: $payloadJson")

                val httpResult = LlmTranslationSupport.executePostWithRetry(
                    client = client,
                    url = url,
                    headers = headers,
                    payloadJson = payloadJson,
                    logger = logger,
                    providerTag = "AnthropicTranslator",
                    secretToRedact = apiKey,
                    maxTransientRetries = 1,
                    cancellation = cancellation
                )

                if (httpResult.isSuccessful) {
                    val map = try {
                        LlmTranslationSupport.gson.fromJson(httpResult.body, Map::class.java)
                    } catch (_: Exception) {
                        throw LlmTransientException("AnthropicTranslator returned non-JSON payload, model:$modelName")
                    } ?: throw LlmTransientException("AnthropicTranslator returned empty JSON, model:$modelName")

                    val stopReason = map["stop_reason"]?.toString()
                    if (LlmTranslationSupport.isContentFilterFinishReason(stopReason)) {
                        throw LlmContentFilteredException(
                            "AnthropicTranslator content filtered ($stopReason), model:$modelName",
                            "AnthropicTranslator"
                        )
                    }
                    val truncated = stopReason == "max_tokens" || stopReason == "length"
                    if (truncated) {
                        logger.warn("AnthropicTranslator response truncated by stop_reason:$stopReason, model:$modelName")
                    }

                    val blocks = (map["content"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
                    val rawText = blocks
                        .filter { it["type"] == "text" }
                        .joinToString("") { it["text"]?.toString().orEmpty() }

                    val normalizedContent = LlmTranslationSupport.normalizeLlmJsonText(rawText, schemaType.expectedArrayKey)
                    if (normalizedContent.isBlank()) {
                        throw LlmTransientException(
                            "AnthropicTranslator returned empty content (stop_reason=$stopReason), model:$modelName"
                        )
                    }

                    logger.info(
                        "AnthropicTranslator sendJsonChat end, time: ${httpResult.elapsedMs} ms, schema: $schemaType, mode: $currentJsonMode, truncated: $truncated, engine: $engineCode, model: $modelName"
                    )
                    return LlmJsonChatResult(normalizedContent, truncated)
                }

                val code = httpResult.code
                val errorSummary = LlmTranslationSupport.extractConciseErrorMessage(httpResult.body, apiKey)

                if (LlmTranslationSupport.isContentFilterError(code, httpResult.body)) {
                    logger.warn("AnthropicTranslator content filtered, model:$modelName, code:$code, error:$errorSummary")
                    throw LlmTranslationSupport.classifyHttpFailure(code, httpResult.body, "AnthropicTranslator", modelName, apiKey)
                }

                if (!cacheableUserPrefix.isNullOrBlank() && !skipCacheControl && code in setOf(400, 422) &&
                    httpResult.body.contains("cache_control", ignoreCase = true)
                ) {
                    rejectedCacheControl.add(baseCapabilityKey)
                    skipCacheControl = true
                    logger.warn("AnthropicTranslator cache_control rejected (HTTP $code) for $modelName, retrying without cache_control")
                    continue
                }

                if (LlmTranslationSupport.isUnsupportedFormatError(code, httpResult.body)) {
                    val downgraded = LlmTranslationSupport.downgradeJsonMode(jsonCapabilityKey, currentJsonMode, modeChain)
                    if (downgraded != null) {
                        logger.warn("AnthropicTranslator output_config unsupported (HTTP $code) for $modelName, downgrading to $downgraded, err:$errorSummary")
                        currentJsonMode = downgraded
                        continue
                    }
                }

                if (!skipThinking && LlmTranslationSupport.isUnsupportedThinkingError(code, httpResult.body)) {
                    LlmTranslationSupport.markThinkingParamRejected(baseCapabilityKey)
                    skipThinking = true
                    logger.warn("AnthropicTranslator thinking param rejected (HTTP $code) for $modelName, retrying without thinking, err:$errorSummary")
                    continue
                }

                logger.error("AnthropicTranslator return code invalid, engine:$engineCode, model:$modelName, code:$code, error:$errorSummary")
                throw LlmTranslationSupport.classifyHttpFailure(code, httpResult.body, "AnthropicTranslator", modelName, apiKey)
            }

            val exhaustedDesc = "AnthropicTranslator capability negotiation exhausted, model:$modelName"
            throw LlmTransientException(exhaustedDesc, grpcStatusDescription = exhaustedDesc)
        } catch (e: LlmChatException) {
            throw e
        } catch (e: IOException) {
            val desc = "AnthropicTranslator IO failure, model:$modelName, detail:${e.message?.take(120)}"
            throw LlmTransientException(desc, grpcStatusDescription = desc, cause = e)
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

            val chatRes = sendJsonChat(
                engineCode = engineCode,
                systemPrompt = systemContent,
                userPrompt = promptWords,
                schemaType = LlmJsonSchemaType.TRANSLATIONS
            )
            return CommonUtils.jsonStrToList(chatRes.normalizedJson, inputs)
        } catch (e: LlmChatException) {
            logger.warn("AnthropicTranslator failure, engine:$engineCode, error:${e.message}")
            throw e.toStatusRuntimeException()
        } catch (e: Exception) {
            logger.warn("AnthropicTranslator failure, engine:$engineCode, error:$e", e)
            throw e
        }
    }
}
