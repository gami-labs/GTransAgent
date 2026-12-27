package net.gtransagent.translator.support

import com.fasterxml.jackson.core.json.JsonReadFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import io.grpc.Status
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.Logger
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom

/**
 * JSON output constraint tiers ordered from strongest to most permissive,
 * used for automatic provider/model capability negotiation and fallback.
 */
enum class JsonFormatMode {
    /** Native strict JSON Schema constrained decoding (OpenAI / Mistral / xAI / Qwen / Ark / Claude). */
    JSON_SCHEMA,

    /** Standard JSON object mode (response_format = {"type":"json_object"} or Responses API text.format). */
    JSON_OBJECT,

    /** Assistant message opening-brace ("{") prefill for endpoints lacking response_format. */
    ASSISTANT_PREFILL,

    /** Prompt-only JSON instruction without request-level format parameters. */
    PROMPT_ONLY
}

/**
 * Shared HTTP execution, structured-output schema negotiation, thinking-parameter fallback,
 * content-filter classification, and defensive JSON normalization utilities for LLM translators.
 */
object LlmTranslationSupport {

    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    val gson: Gson = Gson()
    val payloadGson: Gson = GsonBuilder().disableHtmlEscaping().create()

    /** Thread-safe strict Jackson mapper. */
    val strictMapper: ObjectMapper = jacksonObjectMapper()

    /** Lenient Jackson mapper tolerating single quotes, trailing commas, and unescaped control characters. */
    val lenientMapper: ObjectMapper = JsonMapper.builder()
        .findAndAddModules()
        .enable(JsonReadFeature.ALLOW_BACKSLASH_ESCAPING_ANY_CHARACTER)
        .enable(JsonReadFeature.ALLOW_SINGLE_QUOTES)
        .enable(JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES)
        .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
        .enable(JsonReadFeature.ALLOW_MISSING_VALUES)
        .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
        .build()

    // Cap gRPC status error detail length to stay safely within HTTP/2 trailer 4KB/8KB wire-size budgets.
    const val MAX_ERROR_DESC_CHARS = 200

    private val jsonModeCapabilities = ConcurrentHashMap<String, JsonFormatMode>()
    private val rejectedThinkingParams = ConcurrentHashMap.newKeySet<String>()
    private val rejectedGeminiSchemas = ConcurrentHashMap.newKeySet<String>()

    private val JSON_WORD_REGEX = Regex("json", RegexOption.IGNORE_CASE)
    private val OPENING_FENCE_LINE_REGEX = Regex("^```[a-zA-Z0-9_-]*$")
    private val INLINE_FENCE_LANG_PREFIX_REGEX = Regex("^[a-zA-Z0-9_-]+\\s+")
    private val LEADING_THINK_BLOCK_REGEX = Regex("^(?:\\s*<think>[\\s\\S]*?</think>\\s*)+", RegexOption.IGNORE_CASE)
    private val EMBEDDED_FENCE_REGEX = Regex("```(?:json|JSON)?\\s*([\\[{][\\s\\S]*?[\\]}])\\s*```")
    private val DOUBLE_WRAPPED_OBJECT_ARRAY_REGEX = Regex("^\\[\\s*(\\{\\s*\"translations\"\\s*:[\\s\\S]*\\})\\s*\\]$")

    private val TRANSLATIONS_LIST_KEYS = listOf("translations", "items", "data", "results", "result")

    private val RETRYABLE_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504, 529)

    private val CONTENT_FILTER_BODY_REGEX = Regex(
        "(?:content_filter|content_policy_violation|DataInspectionFailed|inappropriate content|" +
            "Content Exists Risk|SensitiveContentDetected|\"code\"\\s*:\\s*\"?1301\"?|moderation_blocked|" +
            "safety_system|prohibited_content|model_armor|output_moderation|input_moderation)",
        RegexOption.IGNORE_CASE
    )

    private val CONTENT_FILTER_FINISH_REASONS = setOf(
        "content_filter",
        "sensitive",
        "safety",
        "refusal",
        "moderation",
        "prohibited_content",
        "blocklist",
        "spii",
        "recitation",
        "model_armor",
        "image_safety",
        "image_prohibited_content",
        "image_recitation"
    )

    private val UNSUPPORTED_FORMAT_BODY_REGEX = Regex(
        "(?:response_format|responseSchema|response_schema|json_schema|json_object|output_config|" +
            "structured_outputs|text\\.format|\"code\"\\s*:\\s*20024|Json mode is not supported|" +
            "schema.*not supported|not support.*schema|not support.*json|Unrecognized request argument|" +
            "Unknown name|Extra inputs are not permitted|allowedPartnerModelFeatures|" +
            "assistant message prefill|does not support prefill)",
        RegexOption.IGNORE_CASE
    )

    private val UNSUPPORTED_THINKING_BODY_REGEX = Regex(
        "(?:enable_thinking|\\bthinking\\b|thinkingConfig|thinking_config|thinkingLevel|thinking_level|" +
            "thinkingBudget|thinking_budget|reasoning_effort|\\breasoning\\b)",
        RegexOption.IGNORE_CASE
    )

    /** Strict JSON Schema for batch translation items: {"translations": [{"id": 1, "text": "..."}]}. */
    val TRANSLATIONS_SCHEMA_MAP: Map<String, Any> = linkedMapOf(
        "type" to "object",
        "properties" to linkedMapOf(
            "translations" to linkedMapOf(
                "type" to "array",
                "items" to linkedMapOf(
                    "type" to "object",
                    "properties" to linkedMapOf(
                        "id" to mapOf("type" to "integer"),
                        "text" to mapOf("type" to "string")
                    ),
                    "required" to listOf("id", "text"),
                    "additionalProperties" to false
                )
            )
        ),
        "required" to listOf("translations"),
        "additionalProperties" to false
    )

    /** Gemini GenerateContent responseSchema with explicit propertyOrdering. */
    val GEMINI_TRANSLATIONS_RESPONSE_SCHEMA: Map<String, Any> = linkedMapOf(
        "type" to "OBJECT",
        "properties" to linkedMapOf(
            "translations" to linkedMapOf(
                "type" to "ARRAY",
                "items" to linkedMapOf(
                    "type" to "OBJECT",
                    "properties" to linkedMapOf(
                        "id" to mapOf("type" to "INTEGER"),
                        "text" to mapOf("type" to "STRING")
                    ),
                    "required" to listOf("id", "text"),
                    "propertyOrdering" to listOf("id", "text")
                )
            )
        ),
        "required" to listOf("translations"),
        "propertyOrdering" to listOf("translations")
    )

    data class RawHttpResult(
        val code: Int,
        val isSuccessful: Boolean,
        val body: String,
        val headers: Headers,
        val elapsedMs: Long
    )

    /**
     * Resolve an API key from YAML config first, falling back to environment variables in order.
     */
    fun resolveApiKey(fileApiKey: String?, vararg envNames: String): String {
        if (!fileApiKey.isNullOrBlank()) {
            return fileApiKey.trim()
        }
        for (envName in envNames) {
            val envVal = System.getenv(envName)?.trim()
            if (!envVal.isNullOrEmpty()) {
                return envVal
            }
        }
        return ""
    }

    /**
     * Build the Chat Completions response_format object for the active JsonFormatMode.
     */
    fun buildChatCompletionsResponseFormat(mode: JsonFormatMode): Map<String, Any>? {
        return when (mode) {
            JsonFormatMode.JSON_SCHEMA -> linkedMapOf(
                "type" to "json_schema",
                "json_schema" to linkedMapOf(
                    "name" to "translations_response",
                    "strict" to true,
                    "schema" to TRANSLATIONS_SCHEMA_MAP
                )
            )
            JsonFormatMode.JSON_OBJECT -> mapOf("type" to "json_object")
            JsonFormatMode.ASSISTANT_PREFILL, JsonFormatMode.PROMPT_ONLY -> null
        }
    }

    /**
     * Build the OpenAI Responses API (/v1/responses) text.format object for the active JsonFormatMode.
     */
    fun buildOpenAiResponsesTextConfig(mode: JsonFormatMode): Map<String, Any>? {
        return when (mode) {
            JsonFormatMode.JSON_SCHEMA -> mapOf(
                "format" to linkedMapOf(
                    "type" to "json_schema",
                    "name" to "translations_response",
                    "strict" to true,
                    "schema" to TRANSLATIONS_SCHEMA_MAP
                )
            )
            JsonFormatMode.JSON_OBJECT -> mapOf("format" to mapOf("type" to "json_object"))
            JsonFormatMode.ASSISTANT_PREFILL, JsonFormatMode.PROMPT_ONLY -> null
        }
    }

    /**
     * Build the Anthropic Messages API output_config parameter for strict JSON Schema output.
     */
    fun buildAnthropicOutputConfig(mode: JsonFormatMode): Map<String, Any>? {
        if (mode != JsonFormatMode.JSON_SCHEMA) return null
        return mapOf(
            "format" to linkedMapOf(
                "type" to "json_schema",
                "schema" to TRANSLATIONS_SCHEMA_MAP
            )
        )
    }

    /**
     * Ensure the system prompt contains the keyword "json" when json_object mode is active,
     * preventing HTTP 400 validation errors on OpenAI, DashScope, DeepSeek, Ark, and BigModel.
     */
    fun ensureJsonKeywordInSystemPrompt(systemPrompt: String, userPrompt: String): String {
        if (JSON_WORD_REGEX.containsMatchIn(systemPrompt) || JSON_WORD_REGEX.containsMatchIn(userPrompt)) {
            return systemPrompt
        }
        return if (systemPrompt.isBlank()) {
            "Respond with a valid JSON object only."
        } else {
            "$systemPrompt\nRespond with a valid JSON object only."
        }
    }

    /**
     * Return the highest negotiated JsonFormatMode still supported for capabilityKey.
     */
    fun resolveActiveJsonMode(capabilityKey: String, supportedChain: List<JsonFormatMode>): JsonFormatMode {
        require(supportedChain.isNotEmpty()) { "supportedChain must not be empty" }
        val cached = jsonModeCapabilities[capabilityKey]
        val idx = if (cached != null) supportedChain.indexOf(cached).takeIf { it >= 0 } ?: 0 else 0
        return supportedChain[idx]
    }

    /**
     * Downgrade capabilityKey to the next JsonFormatMode in supportedChain and cache the result.
     */
    fun downgradeJsonMode(
        capabilityKey: String,
        currentMode: JsonFormatMode,
        supportedChain: List<JsonFormatMode>
    ): JsonFormatMode? {
        val idx = supportedChain.indexOf(currentMode)
        if (idx < 0 || idx + 1 >= supportedChain.size) {
            return null
        }
        val next = supportedChain[idx + 1]
        jsonModeCapabilities[capabilityKey] = next
        return next
    }

    fun isThinkingParamRejected(capabilityKey: String): Boolean = capabilityKey in rejectedThinkingParams

    fun markThinkingParamRejected(capabilityKey: String) {
        rejectedThinkingParams.add(capabilityKey)
    }

    fun isGeminiSchemaRejected(capabilityKey: String): Boolean = capabilityKey in rejectedGeminiSchemas

    fun markGeminiSchemaRejected(capabilityKey: String) {
        rejectedGeminiSchemas.add(capabilityKey)
    }

    /**
     * Clear in-memory capability negotiation caches (intended for unit test isolation).
     */
    internal fun resetCapabilityCacheForTest() {
        jsonModeCapabilities.clear()
        rejectedThinkingParams.clear()
        rejectedGeminiSchemas.clear()
    }

    fun isContentFilterError(httpCode: Int, responseBody: String?): Boolean {
        if (httpCode !in setOf(400, 403, 422, 451) || responseBody.isNullOrBlank()) {
            return false
        }
        return CONTENT_FILTER_BODY_REGEX.containsMatchIn(responseBody)
    }

    fun isContentFilterFinishReason(reason: String?): Boolean {
        if (reason.isNullOrBlank()) return false
        return reason.trim().lowercase() in CONTENT_FILTER_FINISH_REASONS
    }

    fun isUnsupportedFormatError(httpCode: Int, responseBody: String?): Boolean {
        if (httpCode !in setOf(400, 422) || responseBody.isNullOrBlank()) {
            return false
        }
        if (isContentFilterError(httpCode, responseBody)) {
            return false
        }
        return UNSUPPORTED_FORMAT_BODY_REGEX.containsMatchIn(responseBody)
    }

    fun isUnsupportedThinkingError(httpCode: Int, responseBody: String?): Boolean {
        if (httpCode !in setOf(400, 422) || responseBody.isNullOrBlank()) {
            return false
        }
        if (isContentFilterError(httpCode, responseBody)) {
            return false
        }
        return UNSUPPORTED_THINKING_BODY_REGEX.containsMatchIn(responseBody)
    }

    /**
     * Sanitize and cap an upstream error body so secrets are redacted and gRPC HTTP/2 headers remain bounded.
     */
    fun extractConciseErrorMessage(
        rawBody: String?,
        secretToRedact: String? = null,
        maxChars: Int = MAX_ERROR_DESC_CHARS
    ): String {
        if (rawBody.isNullOrBlank()) return ""
        val sanitized = if (!secretToRedact.isNullOrBlank()) {
            rawBody.replace(secretToRedact, "***")
        } else {
            rawBody
        }
        val extracted = try {
            val root = gson.fromJson(sanitized, Map::class.java)
            val errVal = root?.get("error")
            when (errVal) {
                is Map<*, *> -> {
                    val msg = errVal["message"]?.toString()
                    val status = (errVal["status"] ?: errVal["type"] ?: errVal["code"])?.toString()
                    when {
                        !msg.isNullOrBlank() && !status.isNullOrBlank() -> "$status: $msg"
                        !msg.isNullOrBlank() -> msg
                        else -> sanitized
                    }
                }
                is String -> errVal
                else -> root?.get("message")?.toString() ?: sanitized
            }
        } catch (_: Exception) {
            sanitized
        }
        val singleLine = extracted.replace(Regex("\\s+"), " ").trim()
        return if (singleLine.length > maxChars) {
            singleLine.substring(0, maxChars) + "..."
        } else {
            singleLine
        }
    }

    /**
     * Execute a synchronous JSON POST request with automatic Response cleanup and single fast retry
     * on transient network/5xx/429/529 failures (never retrying timeouts or thread interrupts).
     */
    fun executePostWithRetry(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        payloadJson: String,
        logger: Logger,
        providerTag: String,
        secretToRedact: String? = null,
        maxTransientRetries: Int = 1
    ): RawHttpResult {
        var attempt = 0
        val maxAttempts = maxTransientRetries.coerceAtLeast(0) + 1
        while (true) {
            attempt++
            val begin = System.currentTimeMillis()
            val requestBuilder = Request.Builder()
                .url(url)
                .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
            headers.forEach { (k, v) -> requestBuilder.header(k, v) }

            try {
                client.newCall(requestBuilder.build()).execute().use { response ->
                    val elapsed = System.currentTimeMillis() - begin
                    val bodyStr = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        return RawHttpResult(response.code, true, bodyStr, response.headers, elapsed)
                    }
                    val code = response.code
                    if (attempt < maxAttempts && code in RETRYABLE_HTTP_CODES) {
                        val backoffMs = computeRetryDelayMs(response.headers)
                        if (backoffMs != null) {
                            logger.warn(
                                "$providerTag transient HTTP $code on attempt $attempt/$maxAttempts, retrying in ${backoffMs}ms, err:${
                                    extractConciseErrorMessage(bodyStr, secretToRedact)
                                }"
                            )
                            sleepQuietly(backoffMs)
                            return@use
                        }
                    }
                    return RawHttpResult(code, false, bodyStr, response.headers, elapsed)
                }
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                if (attempt < maxAttempts) {
                    val backoffMs = 200L + ThreadLocalRandom.current().nextLong(150L)
                    logger.warn(
                        "$providerTag transient IO error (${e.message}) on attempt $attempt/$maxAttempts, retrying in ${backoffMs}ms"
                    )
                    sleepQuietly(backoffMs)
                } else {
                    throw e
                }
            }
        }
    }

    private fun computeRetryDelayMs(headers: Headers): Long? {
        val retryAfter = headers["Retry-After"]?.trim()?.toLongOrNull()
        if (retryAfter != null) {
            return if (retryAfter > 2L) null else (retryAfter * 1000L).coerceAtLeast(200L)
        }
        return 250L + ThreadLocalRandom.current().nextLong(200L)
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted during retry backoff").apply { initCause(ie) }
        }
    }

    /**
     * Strip leading UTF-8 BOM, non-breaking spaces, and leaked <think>...</think> blocks.
     */
    fun stripBomAndThinkingBlocks(raw: String): String {
        var text = raw.removePrefix("\uFEFF").replace("\u00A0", " ")
        if (text.trimStart().startsWith("<think>", ignoreCase = true)) {
            text = text.replaceFirst(LEADING_THINK_BLOCK_REGEX, "")
        }
        return text
    }

    /**
     * Strip outer Markdown code fences (e.g. ```json ... ```) without touching backticks inside JSON strings.
     */
    fun stripMarkdownCodeFence(raw: String): String {
        val trimmed = stripBomAndThinkingBlocks(raw).trim()
        if (!trimmed.startsWith("```")) {
            return trimmed
        }
        val firstLineEnd = trimmed.indexOf('\n')
        val afterOpening = if (firstLineEnd >= 0) {
            val openingLine = trimmed.substring(0, firstLineEnd).trim()
            if (!OPENING_FENCE_LINE_REGEX.matches(openingLine)) {
                return trimmed
            }
            trimmed.substring(firstLineEnd + 1)
        } else {
            trimmed.removePrefix("```").replaceFirst(INLINE_FENCE_LANG_PREFIX_REGEX, "")
        }
        var body = afterOpening.trim()
        if (body.endsWith("```")) {
            body = body.removeSuffix("```").trim()
        }
        return body
    }

    /**
     * Extract an embedded valid JSON object/array when the model adds prose around the JSON output.
     */
    fun extractValidEmbeddedJsonOrSelf(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return trimmed
        }

        val fenceMatch = EMBEDDED_FENCE_REGEX.find(trimmed)
        if (fenceMatch != null) {
            val candidate = fenceMatch.groupValues[1].trim()
            if (isSyntacticallyValidNonEmptyContainer(candidate)) {
                return candidate
            }
        }

        val firstObj = trimmed.indexOf('{')
        val firstArr = trimmed.indexOf('[')
        val startIdx = when {
            firstObj < 0 -> firstArr
            firstArr < 0 -> firstObj
            else -> minOf(firstObj, firstArr)
        }
        if (startIdx > 0) {
            val expectedClose = if (trimmed[startIdx] == '{') '}' else ']'
            val endIdx = trimmed.lastIndexOf(expectedClose)
            if (endIdx > startIdx) {
                val candidate = trimmed.substring(startIdx, endIdx + 1).trim()
                if (isSyntacticallyValidNonEmptyContainer(candidate)) {
                    return candidate
                }
            }
        }
        return trimmed
    }

    private fun isSyntacticallyValidNonEmptyContainer(candidate: String): Boolean {
        if (!isValidRepairedJsonContainer(candidate)) return false
        return try {
            val node = strictMapper.readTree(candidate)
            (node.isObject && node.size() > 0) || (node.isArray && node.size() > 0)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Verify whether a repaired JSON string is a non-empty JSON object or array.
     */
    fun isValidRepairedJsonContainer(repaired: String): Boolean {
        val trimmed = repaired.trim()
        if (trimmed.length < 3) return false
        val isNonEmptyObject = trimmed.startsWith("{") && trimmed.endsWith("}") &&
            trimmed.substring(1, trimmed.length - 1).isNotBlank()
        val isNonEmptyArray = trimmed.startsWith("[") && trimmed.endsWith("]") &&
            trimmed.substring(1, trimmed.length - 1).isNotBlank()
        return isNonEmptyObject || isNonEmptyArray
    }

    /**
     * Normalize raw LLM JSON output:
     * 1. Strip BOM, <think> blocks, and Markdown fences (or extract embedded JSON);
     * 2. Unwrap double-wrapped [{"translations":[...]}] safely without corrupting items containing the word "translations";
     * 3. Wrap top-level item arrays [{"id":1,"text":"..."}] into {"translations":[...]}.
     */
    fun normalizeLlmJsonText(raw: String): String {
        val stripped = extractValidEmbeddedJsonOrSelf(stripMarkdownCodeFence(raw))
        if (!stripped.startsWith("[") || !stripped.endsWith("]")) {
            return stripped
        }
        val inner = stripped.substring(1, stripped.length - 1)
        if (inner.isBlank()) {
            return stripped
        }

        try {
            val parsedList = lenientMapper.readValue(stripped, List::class.java)
            if (parsedList.size == 1) {
                val first = parsedList[0]
                if (first is Map<*, *> && first.containsKey("translations")) {
                    return strictMapper.writeValueAsString(first)
                }
            }
        } catch (_: Exception) {
            val match = DOUBLE_WRAPPED_OBJECT_ARRAY_REGEX.matchEntire(stripped)
            if (match != null) {
                return match.groupValues[1].trim()
            }
        }

        return "{\"translations\":$stripped}"
    }

    /**
     * Extract the translation item list from a parsed root JSON map, preferring standard keys.
     */
    fun extractTranslationsList(root: Map<*, *>): List<*>? {
        for (key in TRANSLATIONS_LIST_KEYS) {
            val candidate = root[key]
            if (candidate is List<*>) {
                return candidate
            }
        }
        return root.entries.firstOrNull { (k, v) -> k != "names" && v is List<*> }?.value as? List<*>
    }

    /**
     * Parse an OpenAI Chat Completions compatible JSON payload into normalized JSON text.
     */
    fun parseChatCompletionsContent(
        rawBody: String,
        providerName: String,
        modelName: String,
        logger: Logger,
        usedAssistantBracePrefill: Boolean = false
    ): String {
        val map = try {
            gson.fromJson(rawBody, Map::class.java)
        } catch (_: Exception) {
            throw Status.UNAVAILABLE
                .withDescription("$providerName returned non-JSON payload, model:$modelName")
                .asRuntimeException()
        } ?: throw Status.UNAVAILABLE
            .withDescription("$providerName returned empty payload, model:$modelName")
            .asRuntimeException()

        val choices = map["choices"] as? List<*>
        if (choices.isNullOrEmpty()) {
            val errDetail = extractConciseErrorMessage(rawBody)
            throw Status.UNAVAILABLE
                .withDescription("$providerName returned empty choices, model:$modelName, detail:$errDetail")
                .asRuntimeException()
        }

        val firstChoice = choices.firstOrNull() as? Map<*, *>
            ?: throw Status.UNAVAILABLE
                .withDescription("$providerName returned invalid choice, model:$modelName")
                .asRuntimeException()

        val finishReason = firstChoice["finish_reason"]?.toString()
        if (isContentFilterFinishReason(finishReason)) {
            logger.warn("$providerName response blocked by finish_reason:$finishReason, model:$modelName")
            throw Status.UNAVAILABLE
                .withDescription("$providerName content filtered ($finishReason), model:$modelName")
                .asRuntimeException()
        }
        if (finishReason == "length" || finishReason == "max_tokens") {
            logger.warn("$providerName response truncated by finish_reason:$finishReason, model:$modelName")
        }

        val message = firstChoice["message"] as? Map<*, *>
        val refusal = message?.get("refusal")?.toString()?.takeIf { it.isNotBlank() }
        if (refusal != null) {
            logger.warn("$providerName response refused: $refusal, model:$modelName")
            throw Status.UNAVAILABLE
                .withDescription("$providerName response refused, model:$modelName")
                .asRuntimeException()
        }

        val rawContent = extractMessageContentText(message?.get("content"))
        var content = stripMarkdownCodeFence(rawContent)
        if (usedAssistantBracePrefill && content.isNotBlank() && !content.startsWith("{") && !content.startsWith("[")) {
            content = "{$content"
        }
        if (content.isBlank()) {
            throw Status.UNAVAILABLE
                .withDescription("$providerName returned empty content (finish_reason=$finishReason), model:$modelName")
                .asRuntimeException()
        }
        return normalizeLlmJsonText(content)
    }

    /**
     * Parse an OpenAI Responses API (/v1/responses) JSON payload into normalized JSON text.
     */
    fun parseOpenAiResponsesContent(
        rawBody: String,
        providerName: String,
        modelName: String,
        logger: Logger
    ): String {
        val map = try {
            gson.fromJson(rawBody, Map::class.java)
        } catch (_: Exception) {
            throw Status.UNAVAILABLE
                .withDescription("$providerName Responses API returned non-JSON payload, model:$modelName")
                .asRuntimeException()
        } ?: throw Status.UNAVAILABLE
            .withDescription("$providerName Responses API returned empty payload, model:$modelName")
            .asRuntimeException()

        if (map["error"] != null) {
            val errDetail = extractConciseErrorMessage(rawBody)
            throw Status.UNAVAILABLE
                .withDescription("$providerName Responses API error, model:$modelName, detail:$errDetail")
                .asRuntimeException()
        }

        val status = map["status"]?.toString()
        val incompleteDetails = map["incomplete_details"] as? Map<*, *>
        val incompleteReason = incompleteDetails?.get("reason")?.toString()
        if (status == "incomplete") {
            if (isContentFilterFinishReason(incompleteReason)) {
                logger.warn("$providerName Responses API blocked by content filter: $incompleteReason, model:$modelName")
                throw Status.UNAVAILABLE
                    .withDescription("$providerName content filtered ($incompleteReason), model:$modelName")
                    .asRuntimeException()
            }
            logger.warn("$providerName Responses API incomplete, reason:$incompleteReason, model:$modelName")
        }

        val outputList = (map["output"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
        val messageItems = outputList.filter { it["type"] == "message" }
        val parts = messageItems.flatMap { (it["content"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>() }

        val refusalPart = parts.firstOrNull { it["type"] == "refusal" }
        if (refusalPart != null) {
            val reason = refusalPart["refusal"]?.toString() ?: "refusal"
            logger.warn("$providerName Responses API refused: $reason, model:$modelName")
            throw Status.UNAVAILABLE
                .withDescription("$providerName response refused, model:$modelName")
                .asRuntimeException()
        }

        val rawText = parts
            .filter { it["type"] == "output_text" || it["type"] == "text" }
            .joinToString("") { it["text"]?.toString().orEmpty() }

        val content = stripMarkdownCodeFence(rawText)
        if (content.isBlank()) {
            throw Status.UNAVAILABLE
                .withDescription("$providerName Responses API returned empty content (status=$status), model:$modelName")
                .asRuntimeException()
        }
        return normalizeLlmJsonText(content)
    }

    /**
     * Extract text from Chat Completions message.content (supports plain string and content-block arrays,
     * skipping thinking/reasoning blocks emitted by reasoning models).
     */
    private fun extractMessageContentText(rawContent: Any?): String {
        return when (rawContent) {
            null -> ""
            is String -> rawContent
            is List<*> -> rawContent.mapNotNull { part ->
                when (part) {
                    is String -> part
                    is Map<*, *> -> {
                        val type = part["type"]?.toString()
                        if (type == "thinking" || type == "reasoning") null else part["text"]?.toString()
                    }
                    else -> null
                }
            }.joinToString("")
            else -> rawContent.toString()
        }
    }
}
