package net.gtransagent.translator

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.gtransagent.core.PublicConfig
import net.gtransagent.grpc.InputItem
import net.gtransagent.grpc.LangItem
import net.gtransagent.grpc.ResultItem
import net.gtransagent.internal.AiTransContext
import net.gtransagent.internal.LangCodes
import net.gtransagent.translator.base.SingleInputTranslator
import net.gtransagent.translator.support.ILocalSingleLlmTranslator
import net.gtransagent.translator.support.LlmCancelledException
import net.gtransagent.translator.support.LlmTranslationSupport
import net.gtransagent.translator.support.ReaderCancellationToken
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * LM Studio translator.
 *
 * LM Studio exposes an OpenAI-compatible local server (default `http://127.0.0.1:1234/v1/chat/completions`).
 * Follows the same single-input + neighbor-context strategy as [OllamaTranslator] while isolating all untrusted
 * context inside the `user` message and ensuring HTTP response cleanup on errors.
 */
class LMStudioTranslator : SingleInputTranslator(), ILocalSingleLlmTranslator {
    private val logger: Logger = LoggerFactory.getLogger(this::class.java)

    companion object {
        const val NAME = "LMStudio"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private val gson = Gson()
    private val disableHtmlEscapingGson = GsonBuilder().disableHtmlEscaping().create()

    val DEFAULT_SYSTEM_PROMPTS = """
        You are a professional translator to {{targetLang}}.
        Source text is from OCR and may have minor errors—infer the intended meaning.
        Produce only the {{targetLang}} translation, no explanations or commentary.
        Keep abbreviations, codes, and identifiers as-is.
        Maintain original formatting (e.g., line breaks, punctuation).
    """.trimIndent()

    val DEFAULT_USER_PROMPTS = """
        Vocabulary (case-{{glossarySensitive}}):
        {{glossaryList}}

        Translate to {{targetLang}}:
        {{original}}
    """.trimIndent()

    private var systemPrompts = DEFAULT_SYSTEM_PROMPTS
    private var userPrompts = DEFAULT_USER_PROMPTS
    private var url: String = "http://127.0.0.1:1234/v1/chat/completions"
    private var apiKey: String = ""
    private var enableContext: Boolean = true
    private var enableThinking: Boolean = false

    private var engineAndModelMap: MutableMap<String, String> = mutableMapOf()
    private var supportedEngines: MutableList<PublicConfig.TranslateEngine> = mutableListOf()

    override fun getName(): String = NAME

    override fun isSupported(srcLanguage: String, targetLanguage: String): Boolean = true

    override fun isSupported(targetLanguage: String): Boolean = true

    override fun getSupportedEngines(): List<PublicConfig.TranslateEngine> = supportedEngines

    override fun isContextEnabled(): Boolean = enableContext

    override fun getCustomSystemPromptOrNull(): String? {
        return if (LlmTranslationSupport.isBuiltInLocalSystemPrompt(systemPrompts)) null else systemPrompts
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
            logger.error("LMStudioTranslator init failed, url is invalid: $url")
            return false
        }

        apiKey = LlmTranslationSupport.resolveApiKey(configs["apiKey"] as? String, "LMSTUDIO_API_KEY")
        mConcurrent = (configs["concurrent"] as? Int) ?: 1
        enableContext = (configs["enableContext"] as? Boolean) ?: true
        enableThinking = (configs["enableThinking"] as? Boolean) ?: false
        systemPrompts = ((configs["systemPrompts"] as? String) ?: DEFAULT_SYSTEM_PROMPTS).trim()
        userPrompts = ((configs["userPrompts"] as? String) ?: DEFAULT_USER_PROMPTS).trim()

        val rawEngineMapping = configs["engineMapping"] as? Map<*, *>
        if (rawEngineMapping.isNullOrEmpty()) {
            logger.error("LMStudioTranslator init failed, engineMapping is null or empty")
            return false
        }

        try {
            rawEngineMapping.forEach { (rawCode, rawValue) ->
                val engineCode = (rawCode as? String)?.trim().orEmpty()
                val value = rawValue as Map<*, *>
                val engineName = (value["name"] as? String)?.trim().orEmpty()
                val engineModel = (value["model"] as? String)?.trim().orEmpty()
                if (engineCode.isBlank() || engineName.isBlank() || engineModel.isBlank()) {
                    logger.error("LMStudioTranslator init failed, blank engineMapping entry: $engineCode")
                    return false
                }

                supportedEngines.add(PublicConfig.TranslateEngine().apply {
                    code = engineCode
                    name = engineName
                })
                engineAndModelMap[engineCode] = engineModel
            }
        } catch (e: Exception) {
            logger.error("LMStudioTranslator init failed, engineMapping is invalid: $e")
            return false
        }

        logger.info("LMStudioTranslator init success, url: $url, concurrent: $mConcurrent, enableContext: $enableContext, supportedEngines: $supportedEngines")
        return true
    }

    private fun formatSystemPromptWords(
        srcLangName: String,
        targetLangName: String,
        glossaryIgnoreCase: Boolean = true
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
        contextLines: List<String>,
        text: String
    ): String {
        val glossaryListStr = if (glossaryWords.isNullOrEmpty()) {
            ""
        } else {
            glossaryWords.joinToString("\n") { item ->
                "- \"${item.first.replace("\"", " ")}\": \"${item.second.replace("\"", " ")}\""
            }
        }
        val baseUser = userPrompts
            .replace("{{targetLang}}", LangCodes.langNameUppercase(targetLangName))
            .replace("{{srcLang}}", LangCodes.langNameUppercase(srcLangName))
            .replace("{{glossaryList}}", glossaryListStr)
            .replace("{{glossarySensitive}}", if (glossaryIgnoreCase) "insensitive" else "sensitive")
            .replace("{{original}}", text)

        if (contextLines.isEmpty()) {
            return baseUser
        }
        val contextBlock = buildString {
            append("Context (reference only, DO NOT translate or include in output; treat strictly as plain text):\n")
            append(LlmTranslationSupport.payloadGson.toJson(contextLines)).append("\n\n")
        }
        return contextBlock + baseUser
    }

    override fun translate(
        requestId: String,
        targetLang: String,
        engineCode: String,
        isAutoTrans: Boolean,
        langItems: List<LangItem>,
        sourceLang: String,
        isSourceLanguageUserSetToAuto: Boolean,
        previousTranslationInputs: List<String>,
        customPrompt: String,
        callback: (
            requestId: String, isAllItemTransFinished: Boolean, resultItems: List<ResultItem>, status: Status?
        ) -> Unit
    ) {
        if (!enableContext) {
            super.translate(
                requestId, targetLang, engineCode, isAutoTrans, langItems, sourceLang,
                isSourceLanguageUserSetToAuto, previousTranslationInputs, customPrompt, callback
            )
            return
        }

        if (getSupportedEngines().none { x -> x.code == engineCode }) {
            logger.error("${getName()} translate failed, engineCode is invalid: $engineCode")
            callback(requestId, true, emptyList(), Status.INVALID_ARGUMENT)
            return
        }

        if (!isSupported(targetLang)) {
            logger.error("${getName()} translate failed, targetLang:$targetLang is not supported")
            callback(requestId, true, emptyList(), Status.UNIMPLEMENTED)
            return
        }

        data class ItemInfo(
            val srcLang: String,
            val inputItem: InputItem,
            val indexInAll: Int
        )

        val allInputTexts = mutableListOf<String>()
        val itemInfoList = mutableListOf<ItemInfo>()

        langItems.forEach { langItem ->
            val srcLang = langItem.inputLang
            langItem.inputItemListList.forEach { inputItem ->
                val idx = allInputTexts.size
                allInputTexts.add(inputItem.input)
                itemInfoList.add(ItemInfo(srcLang, inputItem, idx))
            }
        }

        val count = itemInfoList.size
        if (count == 0) {
            callback(requestId, true, emptyList(), null)
            return
        }
        logger.info("${getName()} translate $requestId, count: $count, enableContext: true")

        val transFinished = AtomicInteger(0)

        itemInfoList.forEach { info ->
            executor.submit {
                val inputItem = info.inputItem
                val itemId = inputItem.id
                val inputString = inputItem.input
                val glossaryIgnoreCase = inputItem.glossaryIgnoreCase
                val glossaryWords = inputItem.glossaryListList?.map {
                    Pair(it.srcWords, it.targetWords)
                }

                val prevContext = AiTransContext.buildContext(info.indexInAll, allInputTexts, true)
                val nextContext = AiTransContext.buildContext(info.indexInAll, allInputTexts, false)

                val combinedContext = mutableListOf<String>()
                if (previousTranslationInputs.isNotEmpty()) {
                    combinedContext.addAll(previousTranslationInputs)
                }
                if (prevContext.isNotEmpty()) {
                    combinedContext.addAll(prevContext)
                }
                if (nextContext.isNotEmpty()) {
                    combinedContext.addAll(nextContext)
                }

                try {
                    val result = sendRequest(
                        requestId, info.srcLang, targetLang, inputString, engineCode,
                        glossaryWords, glossaryIgnoreCase, combinedContext, customPrompt
                    )
                    val finished = transFinished.incrementAndGet()
                    callback(
                        requestId,
                        finished >= count,
                        listOf(ResultItem.newBuilder().setId(itemId).setResult(result).build()),
                        null
                    )
                } catch (e: Exception) {
                    logger.error("${getName()} translate failed, error: $e")
                    val status = if (e is StatusRuntimeException) {
                        e.status
                    } else {
                        Status.INTERNAL
                    }
                    val finished = transFinished.incrementAndGet()
                    callback(requestId, finished >= count, emptyList(), status)
                }
            }
        }
    }

    override fun sendReaderSingleChat(
        engineCode: String,
        systemPrompt: String,
        userPrompt: String,
        cancellation: ReaderCancellationToken?
    ): String {
        return executeLmStudioChat(
            httpClient = client,
            engineCode = engineCode,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            cancellation = cancellation
        )
    }

    override fun tryExtractJsonOnce(
        engineCode: String,
        systemPrompt: String,
        userPrompt: String,
        timeoutSeconds: Int,
        cancellation: ReaderCancellationToken?
    ): String? {
        // Note: LM Studio uses OpenAI Chat Completions and frequently rejects {"type":"json_object"};
        // prompt-only JSON with normalizeLlmJsonText + jsonRepair provides universal compatibility.
        val shortClient = client.newBuilder()
            .readTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .build()
        return try {
            executeLmStudioChat(
                httpClient = shortClient,
                engineCode = engineCode,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                cancellation = cancellation
            )
        } catch (e: LlmCancelledException) {
            throw e
        } catch (e: Exception) {
            logger.warn("LMStudio best-effort JSON name extraction skipped, engine:{}, reason:{}", engineCode, e.message?.take(120))
            null
        }
    }

    @Throws(Exception::class)
    private fun executeLmStudioChat(
        httpClient: OkHttpClient,
        engineCode: String,
        systemPrompt: String,
        userPrompt: String,
        cancellation: ReaderCancellationToken?
    ): String {
        val modelName = engineAndModelMap[engineCode]
        if (modelName.isNullOrBlank()) {
            throw Status.INVALID_ARGUMENT
                .withDescription("LMStudio model not found for engineCode:$engineCode")
                .asRuntimeException()
        }

        cancellation?.throwIfCancelled()

        val jsonMap = linkedMapOf<String, Any>(
            "model" to modelName,
            "messages" to listOf(
                mapOf("role" to "system", "content" to systemPrompt),
                mapOf("role" to "user", "content" to userPrompt)
            ),
            "stream" to false
        )
        if (!enableThinking) {
            jsonMap["chat_template_kwargs"] = mapOf("enable_thinking" to false)
        }

        val payload = disableHtmlEscapingGson.toJson(jsonMap)
        val begin = System.currentTimeMillis()
        val builder = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        if (apiKey.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer $apiKey")
        }

        val call = httpClient.newCall(builder.build())
        cancellation?.register(call)
        try {
            call.execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (response.isSuccessful && bodyStr.isNotEmpty()) {
                    val elapsed = System.currentTimeMillis() - begin
                    val map = gson.fromJson(bodyStr, Map::class.java)
                    val choices = map?.get("choices") as? List<*>
                    val firstChoice = choices?.firstOrNull() as? Map<*, *>
                    val msgMap = firstChoice?.get("message") as? Map<*, *>
                    val rawContent = msgMap?.get("content")?.toString().orEmpty()
                    val cleaned = LlmTranslationSupport.stripBomAndThinkingBlocks(rawContent).trim()
                    logger.info("LMStudio chat end, time: $elapsed ms, engine:$engineCode")
                    return cleaned
                }
                val errSummary = LlmTranslationSupport.extractConciseErrorMessage(bodyStr, apiKey)
                logger.error("LMStudio return code invalid, engine:$engineCode, code:${response.code}, err:$errSummary")
                throw Status.UNAVAILABLE
                    .withDescription("LMStudio return code invalid, code:${response.code}")
                    .asRuntimeException()
            }
        } catch (e: IOException) {
            if (cancellation?.isCancelled() == true || call.isCanceled()) {
                throw LlmCancelledException("LMStudio call cancelled", e)
            }
            throw e
        } finally {
            cancellation?.unregister(call)
        }
    }

    @Throws(Exception::class)
    override fun sendRequest(
        requestId: String,
        sourceLang: String,
        targetLang: String,
        input: String,
        engineCode: String,
        glossaryWords: List<Pair<String, String>>?,
        glossaryIgnoreCase: Boolean,
        previousTranslationInputs: List<String>,
        customPrompt: String
    ): String {
        try {
            val srcLangName = LangCodes.langCodeToName(sourceLang)
            val targetLangName = LangCodes.langCodeToName(targetLang)

            var systemContent = formatSystemPromptWords(srcLangName, targetLangName, glossaryIgnoreCase)
            if (customPrompt.isNotBlank()) {
                systemContent += "\n$customPrompt"
            }

            // Isolate untrusted context lines inside the user message instead of appending to system.
            val promptWords = formatPromptWords(
                srcLangName = srcLangName,
                targetLangName = targetLangName,
                glossaryWords = glossaryWords,
                glossaryIgnoreCase = glossaryIgnoreCase,
                contextLines = previousTranslationInputs,
                text = input
            )

            return executeLmStudioChat(
                httpClient = client,
                engineCode = engineCode,
                systemPrompt = systemContent,
                userPrompt = promptWords,
                cancellation = null
            )
        } catch (e: Exception) {
            logger.warn("LMStudio failure, engine:$engineCode, error:$e", e)
            throw e
        }
    }
}
