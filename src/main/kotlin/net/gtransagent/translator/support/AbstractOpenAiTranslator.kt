package net.gtransagent.translator.support

import io.grpc.Status
import net.gtransagent.core.PublicConfig
import net.gtransagent.internal.CommonUtils
import net.gtransagent.internal.LangCodes
import net.gtransagent.translator.base.LanguageGroupedTranslator
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URL

/**
 * Base class for OpenAI-protocol LLM translators (Chat Completions and Responses API),
 * providing unified config loading, multi-schema structured-output negotiation
 * (`json_schema -> json_object -> prefill -> prompt`), automatic thinking-parameter fallback on HTTP 400/422,
 * typed error classification, active cancellation, and defensive JSON response parsing.
 */
abstract class AbstractOpenAiTranslator : LanguageGroupedTranslator(), IBatchLlmTranslator {
    protected val logger: Logger = LoggerFactory.getLogger(this::class.java)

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

    protected abstract val defaultUrl: String
    protected abstract val apiKeyEnvVars: List<String>

    protected var url: String = ""
    protected var systemPrompts: String = DEFAULT_SYSTEM_PROMPTS
    protected var userPrompts: String = DEFAULT_USER_PROMPTS
    protected var enableThinking: Boolean? = null

    protected val engineAndModelMap: MutableMap<String, String> = mutableMapOf()
    private val supportedEngineList: MutableList<PublicConfig.TranslateEngine> = mutableListOf()
    protected lateinit var apiKey: String

    override fun isSupported(srcLanguage: String, targetLanguage: String): Boolean = true

    override fun isSupported(targetLanguage: String): Boolean = true

    override fun getSupportedEngines(): List<PublicConfig.TranslateEngine> = supportedEngineList

    override fun getCustomSystemPromptOrNull(): String? {
        return if (LlmTranslationSupport.isBuiltInBatchSystemPrompt(systemPrompts)) null else systemPrompts
    }

    override fun init(configs: Map<*, *>): Boolean {
        supportedEngineList.clear()
        engineAndModelMap.clear()

        val configuredUrl = (configs["url"] as? String)?.trim()
        url = if (!configuredUrl.isNullOrBlank()) configuredUrl else defaultUrl

        try {
            URL(url)
        } catch (_: Exception) {
            logger.error("${this::class.java.simpleName} init failed, url is invalid: $url")
            return false
        }

        apiKey = LlmTranslationSupport.resolveApiKey(configs["apiKey"] as? String, *apiKeyEnvVars.toTypedArray())
        if (apiKey.isBlank()) {
            logger.error(
                "${this::class.java.simpleName} init failed, apiKey not found. Please set apiKey in ${getName()}.yaml or ${apiKeyEnvVars.first()} in environment."
            )
            return false
        }

        mConcurrent = (configs["concurrent"] as? Int) ?: 1
        enableThinking = configs["enableThinking"] as? Boolean
        systemPrompts = ((configs["systemPrompts"] as? String) ?: DEFAULT_SYSTEM_PROMPTS).trim()
        userPrompts = ((configs["userPrompts"] as? String) ?: DEFAULT_USER_PROMPTS).trim()
        readExtraConfigs(configs)

        val rawEngineMapping = configs["engineMapping"] as? Map<*, *>
        if (rawEngineMapping.isNullOrEmpty()) {
            logger.error("${this::class.java.simpleName} init failed, engineMapping is null or empty")
            return false
        }

        try {
            rawEngineMapping.forEach { (rawCode, rawValue) ->
                val engineCode = (rawCode as? String)?.trim().orEmpty()
                val value = rawValue as Map<*, *>
                val engineName = (value["name"] as? String)?.trim().orEmpty()
                val engineModel = (value["model"] as? String)?.trim().orEmpty()

                if (engineCode.isBlank() || engineName.isBlank() || engineModel.isBlank()) {
                    logger.error("${this::class.java.simpleName} init failed, blank engineMapping entry: code='$engineCode', name='$engineName', model='$engineModel'")
                    return false
                }

                supportedEngineList.add(PublicConfig.TranslateEngine().apply {
                    code = engineCode
                    name = engineName
                })
                engineAndModelMap[engineCode] = engineModel
            }
        } catch (e: Exception) {
            logger.error("${this::class.java.simpleName} init failed, engineMapping is invalid: $e")
            return false
        }

        logger.info("${this::class.java.simpleName} init success, url: $url, supportedEngines: $supportedEngineList, engineModels: $engineAndModelMap")
        return true
    }

    /**
     * Hook for subclasses to read provider-specific configuration fields during init().
     */
    protected open fun readExtraConfigs(configs: Map<*, *>) {}

    /**
     * Whether the active URL targets OpenAI's Responses API (/v1/responses) rather than Chat Completions.
     */
    protected open fun isResponsesApiEndpoint(targetUrl: String, modelName: String): Boolean = false

    /**
     * Ordered JSON format negotiation chain for the given model and URL.
     */
    protected open fun resolveJsonModeChain(targetUrl: String, modelName: String): List<JsonFormatMode> {
        return listOf(JsonFormatMode.JSON_SCHEMA, JsonFormatMode.JSON_OBJECT, JsonFormatMode.PROMPT_ONLY)
    }

    /**
     * Build HTTP request headers for the provider endpoint.
     */
    protected open fun buildHeaders(targetUrl: String, modelName: String): Map<String, String> {
        return linkedMapOf(
            "Authorization" to "Bearer $apiKey",
            "Content-Type" to "application/json"
        )
    }

    /**
     * Whether the model field should be included in the request JSON body (e.g., omitted for Azure deployment URLs).
     */
    protected open fun shouldIncludeModelField(targetUrl: String): Boolean = true

    /**
     * Customize request payload with provider-specific parameters (thinking, reasoning, max_tokens, etc.).
     */
    protected open fun customizePayload(
        payload: MutableMap<String, Any>,
        targetUrl: String,
        modelName: String,
        useResponsesApi: Boolean,
        activeJsonMode: JsonFormatMode,
        skipThinkingParams: Boolean
    ) {
    }

    /**
     * Apply a minimum output-token floor when explicitly requested by whole-chapter translation or name analysis.
     */
    protected open fun applyMinMaxTokens(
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
        } else {
            val existing = (payload["max_tokens"] as? Number)?.toInt() ?: 0
            if (existing < minMaxTokens) {
                payload["max_tokens"] = minMaxTokens
            }
        }
    }

    protected fun formatSystemPromptWords(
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

    protected fun formatPromptWords(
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

    override fun sendJsonChat(
        engineCode: String,
        systemPrompt: String,
        userPrompt: String,
        schemaType: LlmJsonSchemaType,
        cancellation: ReaderCancellationToken?,
        minMaxTokens: Int?,
        cacheableUserPrefix: String?
    ): LlmJsonChatResult {
        val translatorTag = this::class.java.simpleName
        val modelName = engineAndModelMap[engineCode]
        if (modelName.isNullOrBlank()) {
            logger.error("$translatorTag model not found for engineCode: $engineCode")
            throw Status.INVALID_ARGUMENT
                .withDescription("$translatorTag model not found for engineCode:$engineCode")
                .asRuntimeException()
        }

        val combinedUserPrompt = if (!cacheableUserPrefix.isNullOrBlank()) {
            "$cacheableUserPrefix\n\n$userPrompt"
        } else {
            userPrompt
        }

        val useResponsesApi = isResponsesApiEndpoint(url, modelName)
        val modeChain = resolveJsonModeChain(url, modelName)
        val jsonCapabilityKey = "${getName()}|$url|$modelName|$schemaType"
        val thinkingCapabilityKey = "${getName()}|$url|$modelName"
        var currentJsonMode = LlmTranslationSupport.resolveActiveJsonMode(jsonCapabilityKey, modeChain)
        var skipThinking = LlmTranslationSupport.isThinkingParamRejected(thinkingCapabilityKey)
        val headers = buildHeaders(url, modelName)

        try {
            for (negotiationStep in 0..3) {
                cancellation?.throwIfCancelled()

                val effectiveSystemPrompt = if (currentJsonMode == JsonFormatMode.JSON_OBJECT) {
                    LlmTranslationSupport.ensureJsonKeywordInSystemPrompt(systemPrompt, combinedUserPrompt)
                } else {
                    systemPrompt
                }

                val usedBracePrefill = !useResponsesApi && currentJsonMode == JsonFormatMode.ASSISTANT_PREFILL
                val messages = mutableListOf<Map<String, String>>(
                    mapOf("role" to "system", "content" to effectiveSystemPrompt),
                    mapOf("role" to "user", "content" to combinedUserPrompt)
                )
                if (usedBracePrefill) {
                    messages.add(mapOf("role" to "assistant", "content" to "{"))
                }

                val jsonMap = linkedMapOf<String, Any>()
                if (shouldIncludeModelField(url)) {
                    jsonMap["model"] = modelName
                }
                if (useResponsesApi) {
                    jsonMap["input"] = messages
                    LlmTranslationSupport.buildOpenAiResponsesTextConfig(currentJsonMode, schemaType)?.let {
                        jsonMap["text"] = it
                    }
                } else {
                    jsonMap["messages"] = messages
                    LlmTranslationSupport.buildChatCompletionsResponseFormat(currentJsonMode, schemaType)?.let {
                        jsonMap["response_format"] = it
                    }
                }

                customizePayload(
                    payload = jsonMap,
                    targetUrl = url,
                    modelName = modelName,
                    useResponsesApi = useResponsesApi,
                    activeJsonMode = currentJsonMode,
                    skipThinkingParams = skipThinking
                )
                if (minMaxTokens != null) {
                    applyMinMaxTokens(jsonMap, modelName, useResponsesApi, minMaxTokens)
                }

                val payloadJson = LlmTranslationSupport.payloadGson.toJson(jsonMap)
                if (schemaType == LlmJsonSchemaType.TRANSLATIONS && cacheableUserPrefix.isNullOrBlank() && combinedUserPrompt.length <= 1500) {
                    logger.info("$translatorTag sendJsonChat begin, url: $url, model: $modelName, mode: $currentJsonMode, engine: $engineCode")
                    logger.debug("$translatorTag payload: $payloadJson")
                } else {
                    logger.info(
                        "$translatorTag sendJsonChat begin, url: $url, model: $modelName, schema: $schemaType, mode: $currentJsonMode, promptChars: ${combinedUserPrompt.length}, engine: $engineCode"
                    )
                    logger.debug("$translatorTag reader payload: $payloadJson")
                }

                val httpResult = LlmTranslationSupport.executePostWithRetry(
                    client = client,
                    url = url,
                    headers = headers,
                    payloadJson = payloadJson,
                    logger = logger,
                    providerTag = translatorTag,
                    secretToRedact = apiKey,
                    maxTransientRetries = 1,
                    cancellation = cancellation
                )

                if (httpResult.isSuccessful) {
                    val parsed = if (useResponsesApi) {
                        LlmTranslationSupport.parseOpenAiResponsesResult(
                            rawBody = httpResult.body,
                            providerName = translatorTag,
                            modelName = modelName,
                            logger = logger,
                            expectedArrayKey = schemaType.expectedArrayKey
                        )
                    } else {
                        LlmTranslationSupport.parseChatCompletionsResult(
                            rawBody = httpResult.body,
                            providerName = translatorTag,
                            modelName = modelName,
                            logger = logger,
                            usedAssistantBracePrefill = usedBracePrefill,
                            expectedArrayKey = schemaType.expectedArrayKey
                        )
                    }
                    logger.info(
                        "$translatorTag sendJsonChat end, time: ${httpResult.elapsedMs} ms, schema: $schemaType, mode: $currentJsonMode, truncated: ${parsed.truncated}, engine: $engineCode, model: $modelName"
                    )
                    return parsed
                }

                val code = httpResult.code
                val errorSummary = LlmTranslationSupport.extractConciseErrorMessage(httpResult.body, apiKey)

                if (LlmTranslationSupport.isContentFilterError(code, httpResult.body)) {
                    logger.warn("$translatorTag content filtered, model:$modelName, code:$code, error:$errorSummary")
                    throw LlmTranslationSupport.classifyHttpFailure(code, httpResult.body, translatorTag, modelName, apiKey)
                }

                if (LlmTranslationSupport.isUnsupportedFormatError(code, httpResult.body)) {
                    val downgraded = LlmTranslationSupport.downgradeJsonMode(jsonCapabilityKey, currentJsonMode, modeChain)
                    if (downgraded != null) {
                        logger.warn("$translatorTag format mode $currentJsonMode unsupported (HTTP $code) for $modelName, downgrading to $downgraded, err:$errorSummary")
                        currentJsonMode = downgraded
                        continue
                    }
                }

                if (!skipThinking && LlmTranslationSupport.isUnsupportedThinkingError(code, httpResult.body)) {
                    LlmTranslationSupport.markThinkingParamRejected(thinkingCapabilityKey)
                    skipThinking = true
                    logger.warn("$translatorTag thinking param rejected (HTTP $code) for $modelName, retrying without thinking param, err:$errorSummary")
                    continue
                }

                logger.error("$translatorTag return code invalid, engine:$engineCode, model:$modelName, code:$code, error:$errorSummary")
                throw LlmTranslationSupport.classifyHttpFailure(code, httpResult.body, translatorTag, modelName, apiKey)
            }

            val exhaustedDesc = "$translatorTag capability negotiation exhausted, model:$modelName"
            throw LlmTransientException(exhaustedDesc, grpcStatusDescription = exhaustedDesc)
        } catch (e: LlmChatException) {
            throw e
        } catch (e: IOException) {
            val desc = "$translatorTag IO failure, model:$modelName, detail:${e.message?.take(120)}"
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
        val translatorTag = this::class.java.simpleName
        try {
            val srcLangName = LangCodes.langCodeToName(sourceLang)
            val targetLangName = LangCodes.langCodeToName(targetLang)

            var baseSystemContent = formatSystemPromptWords(srcLangName, targetLangName, glossaryIgnoreCase)
            if (customPrompt.isNotBlank()) {
                baseSystemContent += "\n$customPrompt"
            }
            if (previousTranslationInputs.isNotEmpty()) {
                baseSystemContent += "\nPrevious translations for context (DO NOT translate, for reference only):\n${
                    previousTranslationInputs.joinToString("\n")
                }"
            }

            val inputStr = CommonUtils.textsToJson(inputs)
            val promptWords = formatPromptWords(
                srcLangName, targetLangName, glossaryWords, glossaryIgnoreCase, inputStr
            )

            val chatRes = sendJsonChat(
                engineCode = engineCode,
                systemPrompt = baseSystemContent,
                userPrompt = promptWords,
                schemaType = LlmJsonSchemaType.TRANSLATIONS
            )
            return CommonUtils.jsonStrToList(chatRes.normalizedJson, inputs)
        } catch (e: LlmChatException) {
            logger.warn("$translatorTag failure, engine:$engineCode, error:${e.message}")
            throw e.toStatusRuntimeException()
        } catch (e: Exception) {
            logger.warn("$translatorTag failure, engine:$engineCode, error:$e", e)
            throw e
        }
    }
}
