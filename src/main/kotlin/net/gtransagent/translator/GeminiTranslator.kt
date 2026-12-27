package net.gtransagent.translator

import io.grpc.Status
import net.gtransagent.core.PublicConfig
import net.gtransagent.internal.CommonUtils
import net.gtransagent.internal.LangCodes
import net.gtransagent.translator.base.LanguageGroupedTranslator
import net.gtransagent.translator.support.IBatchLlmTranslator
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

/**
 * Google Gemini API translator aligned with gaminik-server GeminiV2Repository:
 * - Structured Outputs (`responseMimeType = "application/json"` + per-schema `responseSchema` with `propertyOrdering`,
 *   auto-downgrading if a third-party proxy does not support `responseSchema`);
 * - Model-aware thinking control (`thinkingLevel = "minimal"/"low"` for Gemini 3 / Gemini 4 / Helium,
 *   `thinkingBudget` for Gemini 2.5, with automatic fallback if rejected);
 * - Validated 4-category `safetySettings` (excluding deprecated `HARM_CATEGORY_CIVIC_INTEGRITY`);
 * - API key passed via `x-goog-api-key` header (never exposed in logged URLs);
 * - Typed content-filter, fatal, and transient exception classification across both HTTP 4xx and HTTP 200 blocks.
 */
class GeminiTranslator : LanguageGroupedTranslator(), IBatchLlmTranslator {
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
        const val NAME = "Gemini"

        // Supported adjustable safety categories in Gemini GenerateContent API.
        // Note: HARM_CATEGORY_CIVIC_INTEGRITY is deprecated by Google and triggers HTTP 400.
        private val DEFAULT_SAFETY_SETTINGS = listOf(
            mapOf("category" to "HARM_CATEGORY_SEXUALLY_EXPLICIT", "threshold" to "BLOCK_NONE"),
            mapOf("category" to "HARM_CATEGORY_HATE_SPEECH", "threshold" to "BLOCK_NONE"),
            mapOf("category" to "HARM_CATEGORY_HARASSMENT", "threshold" to "BLOCK_NONE"),
            mapOf("category" to "HARM_CATEGORY_DANGEROUS_CONTENT", "threshold" to "BLOCK_NONE")
        )

        /**
         * Build a normalized GenerateContent endpoint URL from baseUrl and rawModel.
         * Handles missing trailing slashes, base URLs ending at /v1beta (without /models),
         * and model strings prefixed with "models/" or "tunedModels/".
         */
        internal fun buildRequestUrl(baseUrl: String, rawModel: String): String {
            val normalizedBase = baseUrl.trim().trimEnd('/')
            val cleanedModel = rawModel.trim().removeSuffix(":generateContent").trim('/')

            if (cleanedModel.startsWith("tunedModels/")) {
                val rootBase = normalizedBase.removeSuffix("/models")
                return "$rootBase/$cleanedModel:generateContent"
            }

            val modelId = cleanedModel.removePrefix("models/")
            return when {
                normalizedBase.endsWith("/models") -> "$normalizedBase/$modelId:generateContent"
                normalizedBase.endsWith("/v1beta") || normalizedBase.endsWith("/v1") ->
                    "$normalizedBase/models/$modelId:generateContent"
                else -> "$normalizedBase/$modelId:generateContent"
            }
        }

        /**
         * Check whether a Gemini 3+ / Gemini 4 model supports the "minimal" thinkingLevel.
         * Models such as gemini-3.8-flash and gemini-4-carbon/neon/hydrogen only support "low" and above.
         */
        internal fun supportsMinimalThinkingLevel(normalizedModelId: String): Boolean {
            return normalizedModelId.startsWith("gemini-helium") ||
                normalizedModelId.startsWith("gemini-4-helium") ||
                normalizedModelId.startsWith("gemini-3.6-flash") ||
                normalizedModelId.startsWith("gemini-3.5-flash-lite") ||
                normalizedModelId.startsWith("gemini-3.1-flash-lite") ||
                normalizedModelId.startsWith("gemini-3-flash")
        }

        /**
         * Resolve the model-appropriate thinkingConfig map for GenerateContent.
         */
        internal fun resolveThinkingConfig(
            rawModel: String,
            enableThinking: Boolean?,
            thinkingLevel: String?
        ): Map<String, Any>? {
            val modelId = rawModel.trim()
                .removeSuffix(":generateContent")
                .removePrefix("models/")
                .lowercase(Locale.ROOT)

            if (modelId.isBlank() ||
                modelId.startsWith("gemini-1.") ||
                modelId.startsWith("gemini-2.0") ||
                modelId.startsWith("gemma-")
            ) {
                return null
            }

            if (modelId.startsWith("gemini-2.5")) {
                val isPro = modelId.contains("-pro")
                if (!thinkingLevel.isNullOrBlank()) {
                    val normalized = thinkingLevel.trim().lowercase(Locale.ROOT)
                    return if (normalized == "minimal") {
                        if (isPro) null else mapOf("thinkingBudget" to 0)
                    } else {
                        mapOf("thinkingBudget" to -1)
                    }
                }
                return when (enableThinking) {
                    true -> mapOf("thinkingBudget" to -1)
                    false -> if (isPro) null else mapOf("thinkingBudget" to 0)
                    null -> null
                }
            }

            // Gemini 3, Gemini 4, Gemini Helium, and newer thinking models use thinkingLevel.
            if (!thinkingLevel.isNullOrBlank()) {
                val normalized = thinkingLevel.trim().lowercase(Locale.ROOT)
                val effectiveLevel = if (normalized == "minimal" && !supportsMinimalThinkingLevel(modelId)) {
                    "low"
                } else {
                    normalized
                }
                return mapOf("thinkingLevel" to effectiveLevel)
            }

            return when (enableThinking) {
                false -> mapOf("thinkingLevel" to if (supportsMinimalThinkingLevel(modelId)) "minimal" else "low")
                true -> mapOf("thinkingLevel" to "high")
                null -> null
            }
        }
    }

    private var url: String = "https://generativelanguage.googleapis.com/v1beta/models/"
    private var systemPrompts = DEFAULT_SYSTEM_PROMPTS
    private var userPrompts = DEFAULT_USER_PROMPTS

    private val engineAndModelMap: MutableMap<String, String> = mutableMapOf()
    private val supportedEngines: MutableList<PublicConfig.TranslateEngine> = mutableListOf()

    private lateinit var apiKey: String
    private var enableThinking: Boolean? = null
    private var thinkingLevel: String? = null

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
            logger.error("GeminiTranslator init failed, url is invalid: $url")
            return false
        }

        apiKey = LlmTranslationSupport.resolveApiKey(
            configs["apiKey"] as? String,
            "GEMINI_API_KEY",
            "GOOGLE_API_KEY"
        )
        if (apiKey.isBlank()) {
            logger.error("GeminiTranslator init failed, Gemini apiKey not found. Please set apiKey in Gemini.yaml or GEMINI_API_KEY in environment.")
            return false
        }

        mConcurrent = (configs["concurrent"] as? Int) ?: 1
        enableThinking = configs["enableThinking"] as? Boolean
        thinkingLevel = (configs["thinkingLevel"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        systemPrompts = ((configs["systemPrompts"] as? String) ?: DEFAULT_SYSTEM_PROMPTS).trim()
        userPrompts = ((configs["userPrompts"] as? String) ?: DEFAULT_USER_PROMPTS).trim()

        val rawEngineMapping = configs["engineMapping"] as? Map<*, *>
        if (rawEngineMapping.isNullOrEmpty()) {
            logger.error("GeminiTranslator init failed, engineMapping is null or empty")
            return false
        }

        try {
            rawEngineMapping.forEach { (rawCode, rawValue) ->
                val engineCode = (rawCode as? String)?.trim().orEmpty()
                val value = rawValue as Map<*, *>
                val engineName = (value["name"] as? String)?.trim().orEmpty()
                val engineModel = (value["model"] as? String)?.trim().orEmpty()

                if (engineCode.isBlank() || engineName.isBlank() || engineModel.isBlank()) {
                    logger.error("GeminiTranslator init failed, engineMapping entry has blank code/name/model: code='$engineCode', name='$engineName', model='$engineModel'")
                    return false
                }

                supportedEngines.add(PublicConfig.TranslateEngine().apply {
                    code = engineCode
                    name = engineName
                })
                engineAndModelMap[engineCode] = engineModel
            }
        } catch (e: Exception) {
            logger.error("GeminiTranslator init failed, engineMapping is invalid: $e")
            return false
        }

        logger.info("GeminiTranslator init success, url: $url, supportedEngines: $supportedEngines, engineModels: $engineAndModelMap")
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

    /**
     * Extract non-thought text content and truncation status from a Gemini GenerateContent response map,
     * surfacing prompt/candidate safety blocks as [LlmContentFilteredException].
     */
    internal fun extractCandidateOutcome(responseMap: Map<*, *>, modelName: String): Pair<String, Boolean> {
        val promptFeedback = responseMap["promptFeedback"] as? Map<*, *>
        val blockReason = promptFeedback?.get("blockReason")?.toString()
        if (!blockReason.isNullOrBlank() && !blockReason.equals("BLOCKED_REASON_UNSPECIFIED", ignoreCase = true)) {
            throw LlmContentFilteredException(
                "GeminiTranslator prompt blocked ($blockReason), model:$modelName",
                "GeminiTranslator"
            )
        }

        val candidates = responseMap["candidates"] as? List<*>
        if (candidates.isNullOrEmpty()) {
            throw LlmTransientException("GeminiTranslator returned empty candidates, model:$modelName")
        }

        val firstCandidate = candidates[0] as? Map<*, *>
        val finishReason = firstCandidate?.get("finishReason")?.toString()
        if (LlmTranslationSupport.isContentFilterFinishReason(finishReason)) {
            throw LlmContentFilteredException(
                "GeminiTranslator content filtered ($finishReason), model:$modelName",
                "GeminiTranslator"
            )
        }
        val truncated = finishReason == "MAX_TOKENS"
        if (truncated) {
            logger.warn("GeminiTranslator response truncated by MAX_TOKENS, model:$modelName")
        }

        val contentObj = firstCandidate?.get("content") as? Map<*, *>
        val parts = contentObj?.get("parts") as? List<*>
        if (parts.isNullOrEmpty()) {
            throw LlmTransientException(
                "GeminiTranslator returned empty parts (finishReason=${finishReason ?: "UNKNOWN"}), model:$modelName"
            )
        }

        val partMaps = parts.mapNotNull { it as? Map<*, *> }
        val nonThoughtText = partMaps
            .filter { it["thought"] != true && it["text"] != null }
            .joinToString("") { it["text"].toString() }

        val text = if (nonThoughtText.isNotBlank()) {
            nonThoughtText
        } else {
            partMaps.lastOrNull { it["text"] != null }?.get("text")?.toString().orEmpty()
        }
        return text to truncated
    }

    internal fun extractCandidateText(responseMap: Map<*, *>, modelName: String): String {
        return try {
            extractCandidateOutcome(responseMap, modelName).first
        } catch (e: LlmChatException) {
            throw e.toStatusRuntimeException()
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
            logger.error("GeminiTranslator model not found for engineCode: $engineCode")
            throw Status.INVALID_ARGUMENT
                .withDescription("GeminiTranslator model not found for engineCode:$engineCode")
                .asRuntimeException()
        }

        val combinedUserPrompt = if (!cacheableUserPrefix.isNullOrBlank()) {
            "$cacheableUserPrefix\n\n$userPrompt"
        } else {
            userPrompt
        }

        val systemMap = mapOf("parts" to listOf(mapOf("text" to systemPrompt)))
        val contentsList = listOf(
            mapOf(
                "role" to "user",
                "parts" to listOf(mapOf("text" to combinedUserPrompt))
            )
        )

        val requestUrl = buildRequestUrl(url, modelName)
        val schemaCapabilityKey = "$NAME|$requestUrl|$modelName|$schemaType"
        val thinkingCapabilityKey = "$NAME|$requestUrl|$modelName"
        var skipSchema = LlmTranslationSupport.isGeminiSchemaRejected(schemaCapabilityKey)
        var skipThinking = LlmTranslationSupport.isThinkingParamRejected(thinkingCapabilityKey)
        val headers = linkedMapOf(
            "content-type" to "application/json",
            "x-goog-api-key" to apiKey
        )

        try {
            for (negotiationStep in 0..2) {
                cancellation?.throwIfCancelled()

                val generationConfig = linkedMapOf<String, Any>(
                    "responseMimeType" to "application/json",
                    "candidateCount" to 1
                )
                if (minMaxTokens != null) {
                    generationConfig["maxOutputTokens"] = minMaxTokens
                }
                if (!skipSchema) {
                    generationConfig["responseSchema"] = LlmTranslationSupport.geminiSchemaMapFor(schemaType)
                }
                if (!skipThinking) {
                    resolveThinkingConfig(modelName, enableThinking, thinkingLevel)?.let { thinkingCfg ->
                        generationConfig["thinkingConfig"] = thinkingCfg
                    }
                }

                val jsonMap = linkedMapOf<String, Any>(
                    "system_instruction" to systemMap,
                    "contents" to contentsList,
                    "generationConfig" to generationConfig,
                    "safetySettings" to DEFAULT_SAFETY_SETTINGS
                )

                val payloadJson = LlmTranslationSupport.payloadGson.toJson(jsonMap)
                logger.info(
                    "GeminiTranslator sendJsonChat begin, url: $requestUrl, model: $modelName, schema: $schemaType, engine: $engineCode"
                )
                logger.debug("GeminiTranslator payload: $payloadJson")

                val httpResult = LlmTranslationSupport.executePostWithRetry(
                    client = client,
                    url = requestUrl,
                    headers = headers,
                    payloadJson = payloadJson,
                    logger = logger,
                    providerTag = "GeminiTranslator",
                    secretToRedact = apiKey,
                    maxTransientRetries = 1,
                    cancellation = cancellation
                )

                if (httpResult.isSuccessful) {
                    val map = try {
                        LlmTranslationSupport.gson.fromJson(httpResult.body, Map::class.java)
                    } catch (_: Exception) {
                        throw LlmTransientException("GeminiTranslator returned non-JSON payload, model:$modelName")
                    } ?: throw LlmTransientException("GeminiTranslator returned empty JSON, model:$modelName")

                    val (candidateText, truncated) = extractCandidateOutcome(map, modelName)
                    val normalizedContent = LlmTranslationSupport.normalizeLlmJsonText(
                        candidateText,
                        schemaType.expectedArrayKey
                    )
                    if (normalizedContent.isBlank()) {
                        throw LlmTransientException("GeminiTranslator returned blank text, model:$modelName")
                    }
                    logger.info(
                        "GeminiTranslator sendJsonChat end, time: ${httpResult.elapsedMs} ms, schema: $schemaType, truncated: $truncated, engine: $engineCode, model: $modelName"
                    )
                    return LlmJsonChatResult(normalizedContent, truncated)
                }

                val code = httpResult.code
                val errorSummary = LlmTranslationSupport.extractConciseErrorMessage(httpResult.body, apiKey)

                if (LlmTranslationSupport.isContentFilterError(code, httpResult.body)) {
                    logger.warn("GeminiTranslator content filtered, model:$modelName, code:$code, error:$errorSummary")
                    throw LlmTranslationSupport.classifyHttpFailure(code, httpResult.body, "GeminiTranslator", modelName, apiKey)
                }

                if (!skipSchema && LlmTranslationSupport.isUnsupportedFormatError(code, httpResult.body)) {
                    LlmTranslationSupport.markGeminiSchemaRejected(schemaCapabilityKey)
                    skipSchema = true
                    logger.warn("GeminiTranslator responseSchema rejected (HTTP $code) for $modelName, retrying with responseMimeType only, err:$errorSummary")
                    continue
                }

                if (!skipThinking && LlmTranslationSupport.isUnsupportedThinkingError(code, httpResult.body)) {
                    LlmTranslationSupport.markThinkingParamRejected(thinkingCapabilityKey)
                    skipThinking = true
                    logger.warn("GeminiTranslator thinkingConfig rejected (HTTP $code) for $modelName, retrying without thinkingConfig, err:$errorSummary")
                    continue
                }

                logger.error("GeminiTranslator return code invalid, engine:$engineCode, model:$modelName, url:$requestUrl, code:$code, error:$errorSummary")
                throw LlmTranslationSupport.classifyHttpFailure(code, httpResult.body, "GeminiTranslator", modelName, apiKey)
            }

            val exhaustedDesc = "GeminiTranslator capability negotiation exhausted, model:$modelName"
            throw LlmTransientException(exhaustedDesc, grpcStatusDescription = exhaustedDesc)
        } catch (e: LlmChatException) {
            throw e
        } catch (e: IOException) {
            val desc = "GeminiTranslator IO failure, model:$modelName, detail:${e.message?.take(120)}"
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
            logger.warn("GeminiTranslator failure, engine:$engineCode, error:${e.message}")
            throw e.toStatusRuntimeException()
        } catch (e: Exception) {
            logger.warn("GeminiTranslator failure, engine:$engineCode, error:$e", e)
            throw e
        }
    }
}
