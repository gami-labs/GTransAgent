package net.gtransagent.reader

import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.gtransagent.core.PublicConfig
import net.gtransagent.grpc.Glossary
import net.gtransagent.grpc.InputItem
import net.gtransagent.grpc.LangItem
import net.gtransagent.grpc.ReaderChapterScope
import net.gtransagent.grpc.ResultItem
import net.gtransagent.grpc.SegmentSource
import net.gtransagent.internal.AiTransContext
import net.gtransagent.internal.CommonUtils
import net.gtransagent.translator.MistralTranslator
import net.gtransagent.translator.NiutransTranslator
import net.gtransagent.translator.YandexTranslator
import net.gtransagent.translator.base.ITranslator
import net.gtransagent.translator.support.IBatchLlmTranslator
import net.gtransagent.translator.support.ILocalSingleLlmTranslator
import net.gtransagent.translator.support.LlmChatException
import net.gtransagent.translator.support.LlmJsonSchemaType
import net.gtransagent.translator.support.LlmTranslationSupport
import net.gtransagent.translator.support.ReaderCancellationToken
import org.slf4j.LoggerFactory
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orchestrates Reader "Browse & Translate" (`translate` RPC when `encryptedReaderScope` is present):
 * - Category A ([IBatchLlmTranslator]): flattens mixed-language segments by reading order, switches to web-text
 *   or OCR prompt, injects matched chapter names + read-only preceding context, validates inline reported character
 *   names, and falls back to plain `TRANSLATIONS` on any count/ID/truncation/parse mismatch;
 * - Category B ([ILocalSingleLlmTranslator]): injects matched chapter names and isolates cross-batch + intra-batch
 *   neighbor context inside the `user` message without extra GPU analysis calls;
 * - Category C (Traditional NMT / Experimental): zero-overhead pass-through, injecting matched chapter names only
 *   for glossary-capable NMTs (`Niutrans` and `Yandex`).
 */
class ReaderLiveCoordinator(
    private val memoryStore: ReaderMemoryStore = ReaderMemoryStore.shared
) {
    private val logger = LoggerFactory.getLogger(ReaderLiveCoordinator::class.java)

    companion object {
        private const val MISTRAL_INLINE_NAMES_MAX_BATCH = 20
        private const val LOCAL_LLM_MAX_PRECEDING_TOKENS = 100
        private const val YANDEX_MAX_GLOSSARY_PAIRS = 50
        private val THREAD_COUNTER = AtomicInteger(0)

        /** Shared singleton coordinator used by [net.gtransagent.GTransAgentGrpc]. */
        val shared = ReaderLiveCoordinator()
    }

    private data class FlattenedItem(
        val originalOrderIdx: Int,
        val inputLang: String,
        val item: InputItem
    ) {
        val hasValidOrder: Boolean
            get() = item.hasPosition() && item.position.order.isFinite() && item.position.order > 0.0
    }

    data class ParsedLiveBatchResponse(
        val translations: List<String>,
        val reportedNames: List<ReportedNamePair>
    )

    private val workerPool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "reader-live-worker-${THREAD_COUNTER.incrementAndGet()}").apply { isDaemon = true }
    }

    private val translatorSemaphores = ConcurrentHashMap<String, Pair<Int, Semaphore>>()

    private fun semaphoreFor(translator: ITranslator): Semaphore {
        val limit = translator.getConcurrent().coerceAtLeast(1)
        val key = translator.getName()
        return translatorSemaphores.compute(key) { _, existing ->
            if (existing != null && existing.first == limit) {
                existing
            } else {
                limit to Semaphore(limit)
            }
        }!!.second
    }

    /**
     * Execute a Reader Browse & Translate request, or fall back to standard `translator.translate(...)`
     * when `scope` lacks a valid `siteHost`/`chapterId` or contains zero items.
     */
    fun translateLive(
        translator: ITranslator,
        readerConfig: PublicConfig.ReaderConfig,
        requestId: String,
        targetLang: String,
        engineCode: String,
        isAutoTrans: Boolean,
        langItems: List<LangItem>,
        sourceLang: String,
        isSourceLanguageUserSetToAuto: Boolean,
        customPrompt: String,
        scope: ReaderChapterScope,
        cancellation: ReaderCancellationToken? = null,
        callback: (
            requestId: String,
            isAllItemTransFinished: Boolean,
            resultItems: List<ResultItem>,
            status: Status?
        ) -> Unit
    ) {
        val chapterKey = ReaderMemoryStore.computeChapterKey(scope.siteHost, scope.chapterId)
        val totalItems = langItems.sumOf { it.inputItemListList.size }
        if (chapterKey == null || totalItems == 0) {
            translator.translate(
                requestId = requestId,
                targetLang = targetLang,
                engineCode = engineCode,
                isAutoTrans = isAutoTrans,
                langItems = langItems,
                sourceLang = sourceLang,
                isSourceLanguageUserSetToAuto = isSourceLanguageUserSetToAuto,
                previousTranslationInputs = emptyList(),
                customPrompt = customPrompt,
                callback = callback
            )
            return
        }

        if (translator.getSupportedEngines().none { it.code == engineCode }) {
            callback(requestId, true, emptyList(), Status.INVALID_ARGUMENT)
            return
        }
        if (!translator.isSupported(targetLang)) {
            callback(requestId, true, emptyList(), Status.UNIMPLEMENTED)
            return
        }

        val flattened = mutableListOf<FlattenedItem>()
        langItems.forEach { langItem ->
            val grpLang = langItem.inputLang.ifBlank { sourceLang }
            langItem.inputItemListList.forEach { item ->
                flattened.add(FlattenedItem(flattened.size, grpLang, item))
            }
        }

        val isExcludedPage = ReaderTextRules.isExcludedNonChapterPath(scope.chapterId)
        val snapshot = if (!isExcludedPage) {
            val positionedSegments = flattened.map { fi ->
                PositionedSourceSegment(
                    order = if (fi.item.hasPosition()) fi.item.position.order else 0.0,
                    sub = if (fi.item.hasPosition()) fi.item.position.sub else 0,
                    text = fi.item.input,
                    srcLang = fi.inputLang
                )
            }
            memoryStore.prepareLiveBatch(
                chapterKey = chapterKey,
                incomingOrderSession = scope.orderSession,
                targetLang = targetLang,
                segments = positionedSegments,
                maxContextTokens = readerConfig.liveContextTokens
            )
        } else {
            LiveChapterSnapshot(
                chapterKey = chapterKey,
                knownNames = emptyList(),
                precedingContext = emptyList(),
                isStaleSession = false
            )
        }

        val shortChapter = chapterKey.take(8)
        logger.info(
            "ReaderLive request:{}, chapter:{}, engine:{}, items:{}, knownNames:{}, contextLines:{}",
            requestId, shortChapter, engineCode, flattened.size, snapshot.knownNames.size, snapshot.precedingContext.size
        )

        when (translator) {
            is IBatchLlmTranslator -> {
                workerPool.submit {
                    executeBatchLlmLive(
                        translator = translator,
                        readerConfig = readerConfig,
                        requestId = requestId,
                        chapterKey = chapterKey,
                        isExcludedPage = isExcludedPage,
                        scope = scope,
                        snapshot = snapshot,
                        flattened = flattened,
                        sourceLang = sourceLang,
                        targetLang = targetLang,
                        engineCode = engineCode,
                        customPrompt = customPrompt,
                        cancellation = cancellation,
                        callback = callback
                    )
                }
            }
            is ILocalSingleLlmTranslator -> {
                workerPool.submit {
                    executeLocalSingleLlmLive(
                        translator = translator,
                        requestId = requestId,
                        scope = scope,
                        snapshot = snapshot,
                        flattened = flattened,
                        sourceLang = sourceLang,
                        targetLang = targetLang,
                        engineCode = engineCode,
                        customPrompt = customPrompt,
                        cancellation = cancellation,
                        callback = callback
                    )
                }
            }
            else -> {
                executeNmtLive(
                    translator = translator,
                    requestId = requestId,
                    targetLang = targetLang,
                    engineCode = engineCode,
                    isAutoTrans = isAutoTrans,
                    langItems = langItems,
                    sourceLang = sourceLang,
                    isSourceLanguageUserSetToAuto = isSourceLanguageUserSetToAuto,
                    customPrompt = customPrompt,
                    knownNames = snapshot.knownNames,
                    callback = callback
                )
            }
        }
    }

    private fun executeBatchLlmLive(
        translator: IBatchLlmTranslator,
        readerConfig: PublicConfig.ReaderConfig,
        requestId: String,
        chapterKey: String,
        isExcludedPage: Boolean,
        scope: ReaderChapterScope,
        snapshot: LiveChapterSnapshot,
        flattened: List<FlattenedItem>,
        sourceLang: String,
        targetLang: String,
        engineCode: String,
        customPrompt: String,
        cancellation: ReaderCancellationToken?,
        callback: (String, Boolean, List<ResultItem>, Status?) -> Unit
    ) {
        val semaphore = semaphoreFor(translator)
        var acquired = false
        try {
            cancellation?.throwIfCancelled()
            semaphore.acquire()
            acquired = true
            cancellation?.throwIfCancelled()

            // Sort items with valid reading order (> 0) first in ascending (order, sub), preserving relative order otherwise.
            val ordered = if (flattened.any { it.hasValidOrder }) {
                val withOrder = flattened.filter { it.hasValidOrder }
                    .sortedWith(compareBy<FlattenedItem> { it.item.position.order }.thenBy { it.item.position.sub }.thenBy { it.originalOrderIdx })
                val withoutOrder = flattened.filter { !it.hasValidOrder }
                withOrder + withoutOrder
            } else {
                flattened
            }

            val isAllWebText = ordered.isNotEmpty() && ordered.all {
                it.item.hasPosition() && it.item.position.source == SegmentSource.SEGMENT_TEXT
            }
            val effectiveSrcLang = sourceLang.ifBlank {
                ordered.groupingBy { it.inputLang }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
            }
            val glossaryIgnoreCase = ordered.any { it.item.glossaryIgnoreCase }

            val allUserGlossaries = mutableListOf<Pair<String, String>>()
            val allMergedGlossaries = mutableListOf<Pair<String, String>>()
            for (fi in ordered) {
                val userPairs = fi.item.glossaryListList.map { it.srcWords to it.targetWords }
                allUserGlossaries.addAll(userPairs)
                val segMerged = ReaderTextRules.buildSegmentGlossary(
                    segmentText = fi.item.input,
                    userGlossary = userPairs,
                    glossaryIgnoreCase = glossaryIgnoreCase,
                    chapterNames = snapshot.knownNames
                )
                allMergedGlossaries.addAll(segMerged)
            }
            val batchGlossary = ReaderTextRules.deduplicateBatchGlossary(allMergedGlossaries, glossaryIgnoreCase)

            val shouldRequestNames = !isExcludedPage &&
                readerConfig.liveReportNamesEnabled &&
                snapshot.knownNames.size < ReaderMemoryStore.DEFAULT_MAX_NAMES_PER_LANG &&
                !(translator is MistralTranslator && ordered.size > MISTRAL_INLINE_NAMES_MAX_BATCH)

            val inputs = ordered.map { it.item.input }
            val customYamlSystemPrompt = translator.getCustomSystemPromptOrNull()

            val translations: List<String> = if (shouldRequestNames) {
                val sysWithNames = ReaderPromptBuilder.buildLiveBatchSystemPrompt(
                    srcLangCode = effectiveSrcLang,
                    targetLangCode = targetLang,
                    glossaryIgnoreCase = glossaryIgnoreCase,
                    isAllWebText = isAllWebText,
                    rawPageTitle = scope.title,
                    requestNames = true,
                    customYamlSystemPrompt = customYamlSystemPrompt,
                    userCustomPrompt = customPrompt
                )
                val usrWithNames = ReaderPromptBuilder.buildLiveBatchUserPrompt(
                    targetLangCode = targetLang,
                    isAllWebText = isAllWebText,
                    glossaryWords = batchGlossary,
                    glossaryIgnoreCase = glossaryIgnoreCase,
                    precedingContext = snapshot.precedingContext,
                    inputs = inputs,
                    requestNames = true
                )
                val chatRes = translator.sendJsonChat(
                    engineCode = engineCode,
                    systemPrompt = sysWithNames,
                    userPrompt = usrWithNames,
                    schemaType = LlmJsonSchemaType.TRANSLATIONS_WITH_NAMES,
                    cancellation = cancellation
                )
                val parsed = if (!chatRes.truncated) {
                    tryParseStrictLiveBatchResponse(chatRes.normalizedJson, inputs.size)
                } else {
                    null
                }

                if (parsed != null) {
                    if (parsed.reportedNames.isNotEmpty()) {
                        val userSourcesLower = allUserGlossaries.map { it.first.trim().lowercase(Locale.ROOT) }.toSet()
                        val knownFormsLower = snapshot.knownNames
                            .flatMap { it.formsLongestFirst() }
                            .map { it.lowercase(Locale.ROOT) }
                            .toSet()
                        val accepted = ReaderTextRules.checkReportedNames(
                            reported = parsed.reportedNames,
                            sourceAndTranslations = inputs.zip(parsed.translations),
                            userGlossarySourcesLower = userSourcesLower,
                            knownNameFormsLower = knownFormsLower
                        )
                        if (accepted.isNotEmpty()) {
                            val addedCount = memoryStore.putChapterNamesIfAbsent(chapterKey, targetLang, accepted)
                            if (addedCount > 0) {
                                logger.info(
                                    "ReaderLive request:{}, chapter:{}, added {} character name(s)",
                                    requestId, chapterKey.take(8), addedCount
                                )
                            }
                        }
                    }
                    parsed.translations
                } else {
                    logger.warn(
                        "ReaderLive request:{}, chapter:{}, engine:{} inline-names JSON misaligned or truncated, retrying plain TRANSLATIONS",
                        requestId, chapterKey.take(8), engineCode
                    )
                    callPlainLiveBatch(
                        translator = translator,
                        effectiveSrcLang = effectiveSrcLang,
                        targetLang = targetLang,
                        engineCode = engineCode,
                        glossaryIgnoreCase = glossaryIgnoreCase,
                        isAllWebText = isAllWebText,
                        rawTitle = scope.title,
                        customYamlSystemPrompt = customYamlSystemPrompt,
                        customPrompt = customPrompt,
                        batchGlossary = batchGlossary,
                        precedingContext = snapshot.precedingContext,
                        inputs = inputs,
                        cancellation = cancellation
                    )
                }
            } else {
                callPlainLiveBatch(
                    translator = translator,
                    effectiveSrcLang = effectiveSrcLang,
                    targetLang = targetLang,
                    engineCode = engineCode,
                    glossaryIgnoreCase = glossaryIgnoreCase,
                    isAllWebText = isAllWebText,
                    rawTitle = scope.title,
                    customYamlSystemPrompt = customYamlSystemPrompt,
                    customPrompt = customPrompt,
                    batchGlossary = batchGlossary,
                    precedingContext = snapshot.precedingContext,
                    inputs = inputs,
                    cancellation = cancellation
                )
            }

            val resultItems = ordered.mapIndexed { idx, fi ->
                val cleaned = ReaderTextRules.cleanTranslationOutput(translations[idx], fi.item.input)
                ResultItem.newBuilder()
                    .setId(fi.item.id)
                    .setResult(cleaned)
                    .build()
            }
            callback(requestId, true, resultItems, null)
        } catch (e: LlmChatException) {
            callback(requestId, true, emptyList(), e.toStatusRuntimeException().status)
        } catch (e: StatusRuntimeException) {
            callback(requestId, true, emptyList(), e.status)
        } catch (e: Exception) {
            logger.warn("ReaderLive batch failure, request:{}, engine:{}, err:{}", requestId, engineCode, e.message)
            callback(requestId, true, emptyList(), Status.INTERNAL.withDescription(e.message?.take(200)))
        } finally {
            if (acquired) {
                semaphore.release()
            }
        }
    }

    private fun callPlainLiveBatch(
        translator: IBatchLlmTranslator,
        effectiveSrcLang: String,
        targetLang: String,
        engineCode: String,
        glossaryIgnoreCase: Boolean,
        isAllWebText: Boolean,
        rawTitle: String?,
        customYamlSystemPrompt: String?,
        customPrompt: String,
        batchGlossary: List<Pair<String, String>>,
        precedingContext: List<String>,
        inputs: List<String>,
        cancellation: ReaderCancellationToken?
    ): List<String> {
        val sys = ReaderPromptBuilder.buildLiveBatchSystemPrompt(
            srcLangCode = effectiveSrcLang,
            targetLangCode = targetLang,
            glossaryIgnoreCase = glossaryIgnoreCase,
            isAllWebText = isAllWebText,
            rawPageTitle = rawTitle,
            requestNames = false,
            customYamlSystemPrompt = customYamlSystemPrompt,
            userCustomPrompt = customPrompt
        )
        val usr = ReaderPromptBuilder.buildLiveBatchUserPrompt(
            targetLangCode = targetLang,
            isAllWebText = isAllWebText,
            glossaryWords = batchGlossary,
            glossaryIgnoreCase = glossaryIgnoreCase,
            precedingContext = precedingContext,
            inputs = inputs,
            requestNames = false
        )
        val chatRes = translator.sendJsonChat(
            engineCode = engineCode,
            systemPrompt = sys,
            userPrompt = usr,
            schemaType = LlmJsonSchemaType.TRANSLATIONS,
            cancellation = cancellation
        )
        val strict = tryParseStrictLiveBatchResponse(chatRes.normalizedJson, inputs.size)
        return strict?.translations ?: CommonUtils.jsonStrToList(chatRes.normalizedJson, inputs)
    }

    /**
     * Strictly validate a batch JSON response:
     * - Rejects when `translations.size != expectedSize` (catches both split-segment inflation and dropped items);
     * - Requires full `1..expectedSize` ID coverage with zero duplicates (allowing positional fallback ONLY when all items lack valid IDs);
     * - Extracts optional `names` pairs when present.
     */
    internal fun tryParseStrictLiveBatchResponse(
        rawJson: String,
        expectedSize: Int
    ): ParsedLiveBatchResponse? {
        val normalized = LlmTranslationSupport.normalizeLlmJsonText(rawJson, expectedArrayKey = "translations")
        val rootMap: Map<*, *> = try {
            parseRootMapStrictOrLenient(normalized)
        } catch (_: Exception) {
            val repaired = runCatching { CommonUtils.jsonRepair(normalized) }.getOrNull() ?: return null
            if (!LlmTranslationSupport.isValidRepairedJsonContainer(repaired)) return null
            runCatching { parseRootMapStrictOrLenient(repaired) }.getOrNull() ?: return null
        }

        val list = LlmTranslationSupport.extractTranslationsList(rootMap) ?: return null
        if (list.size != expectedSize) return null

        val idToText = HashMap<Int, String>(expectedSize)
        val positionalTexts = ArrayList<String>(expectedSize)
        var anyValidId = false

        for (elem in list) {
            val itemMap = elem as? Map<*, *> ?: return null
            val textVal = itemMap["text"]?.toString() ?: return null
            positionalTexts.add(textVal)

            val rawId = itemMap["id"]
            if (rawId != null) {
                val parsedId = when (rawId) {
                    is Number -> rawId.toInt()
                    else -> rawId.toString().trim().toIntOrNull()
                } ?: return null
                anyValidId = true
                if (parsedId < 1 || parsedId > expectedSize) return null
                if (idToText.put(parsedId, textVal) != null) {
                    // Duplicate ID detected
                    return null
                }
            }
        }

        val orderedTranslations = if (anyValidId) {
            if (idToText.size != expectedSize) return null
            (1..expectedSize).map { id -> idToText[id] ?: return null }
        } else {
            positionalTexts
        }

        val reportedNames = mutableListOf<ReportedNamePair>()
        val rawNames = rootMap["names"] as? List<*>
        rawNames?.forEach { entry ->
            val m = entry as? Map<*, *> ?: return@forEach
            val src = m["src"]?.toString()?.trim().orEmpty()
            val target = m["target"]?.toString()?.trim().orEmpty()
            if (src.isNotEmpty() && target.isNotEmpty()) {
                reportedNames.add(ReportedNamePair(src, target))
            }
        }

        return ParsedLiveBatchResponse(orderedTranslations, reportedNames)
    }

    private fun parseRootMapStrictOrLenient(json: String): Map<*, *> {
        return try {
            LlmTranslationSupport.strictMapper.readValue(json, Map::class.java)
        } catch (_: Exception) {
            LlmTranslationSupport.lenientMapper.readValue(json, Map::class.java)
        }
    }

    private fun executeLocalSingleLlmLive(
        translator: ILocalSingleLlmTranslator,
        requestId: String,
        scope: ReaderChapterScope,
        snapshot: LiveChapterSnapshot,
        flattened: List<FlattenedItem>,
        sourceLang: String,
        targetLang: String,
        engineCode: String,
        customPrompt: String,
        cancellation: ReaderCancellationToken?,
        callback: (String, Boolean, List<ResultItem>, Status?) -> Unit
    ) {
        val ordered = if (flattened.any { it.hasValidOrder }) {
            val withOrder = flattened.filter { it.hasValidOrder }
                .sortedWith(compareBy<FlattenedItem> { it.item.position.order }.thenBy { it.item.position.sub }.thenBy { it.originalOrderIdx })
            val withoutOrder = flattened.filter { !it.hasValidOrder }
            withOrder + withoutOrder
        } else {
            flattened
        }

        val allOrderedTexts = ordered.map { it.item.input }
        val contextEnabled = translator.isContextEnabled()
        val boundedPreceding = if (contextEnabled) {
            ReaderTextRules.selectPrecedingContext(
                precedingOrderedTexts = snapshot.precedingContext,
                currentBatchTexts = allOrderedTexts,
                maxTokens = LOCAL_LLM_MAX_PRECEDING_TOKENS
            ).takeLast(3)
        } else {
            emptyList()
        }

        val customYamlSystemPrompt = translator.getCustomSystemPromptOrNull()
        val total = ordered.size
        val finishedCount = AtomicInteger(0)
        val semaphore = semaphoreFor(translator)

        ordered.forEachIndexed { idxInBatch, fi ->
            workerPool.submit {
                var acquired = false
                try {
                    cancellation?.throwIfCancelled()
                    semaphore.acquire()
                    acquired = true
                    cancellation?.throwIfCancelled()

                    val inputItem = fi.item
                    val isWebText = inputItem.hasPosition() && inputItem.position.source == SegmentSource.SEGMENT_TEXT
                    val userGlossary = inputItem.glossaryListList.map { it.srcWords to it.targetWords }
                    val mergedGlossary = ReaderTextRules.buildSegmentGlossary(
                        segmentText = inputItem.input,
                        userGlossary = userGlossary,
                        glossaryIgnoreCase = inputItem.glossaryIgnoreCase,
                        chapterNames = snapshot.knownNames
                    )
                    val prevNeighbors = if (contextEnabled) AiTransContext.buildContext(idxInBatch, allOrderedTexts, true) else emptyList()
                    val nextNeighbors = if (contextEnabled) AiTransContext.buildContext(idxInBatch, allOrderedTexts, false) else emptyList()

                    val sysPrompt = ReaderPromptBuilder.buildLocalSingleSystemPrompt(
                        srcLangCode = fi.inputLang.ifBlank { sourceLang },
                        targetLangCode = targetLang,
                        glossaryIgnoreCase = inputItem.glossaryIgnoreCase,
                        isWebText = isWebText,
                        rawPageTitle = scope.title,
                        customYamlSystemPrompt = customYamlSystemPrompt,
                        userCustomPrompt = customPrompt
                    )
                    val usrPrompt = ReaderPromptBuilder.buildLocalSingleUserPrompt(
                        targetLangCode = targetLang,
                        glossaryWords = mergedGlossary,
                        glossaryIgnoreCase = inputItem.glossaryIgnoreCase,
                        precedingContext = boundedPreceding,
                        prevNeighbors = prevNeighbors,
                        nextNeighbors = nextNeighbors,
                        originalText = inputItem.input
                    )

                    val rawOut = translator.sendReaderSingleChat(
                        engineCode = engineCode,
                        systemPrompt = sysPrompt,
                        userPrompt = usrPrompt,
                        cancellation = cancellation
                    )
                    val cleaned = ReaderTextRules.cleanTranslationOutput(rawOut, inputItem.input)
                    val done = finishedCount.incrementAndGet()
                    callback(
                        requestId,
                        done >= total,
                        listOf(ResultItem.newBuilder().setId(inputItem.id).setResult(cleaned).build()),
                        null
                    )
                } catch (e: LlmChatException) {
                    val done = finishedCount.incrementAndGet()
                    callback(requestId, done >= total, emptyList(), e.toStatusRuntimeException().status)
                } catch (e: StatusRuntimeException) {
                    val done = finishedCount.incrementAndGet()
                    callback(requestId, done >= total, emptyList(), e.status)
                } catch (e: Exception) {
                    val done = finishedCount.incrementAndGet()
                    callback(requestId, done >= total, emptyList(), Status.INTERNAL.withDescription(e.message?.take(200)))
                } finally {
                    if (acquired) {
                        semaphore.release()
                    }
                }
            }
        }
    }

    private fun executeNmtLive(
        translator: ITranslator,
        requestId: String,
        targetLang: String,
        engineCode: String,
        isAutoTrans: Boolean,
        langItems: List<LangItem>,
        sourceLang: String,
        isSourceLanguageUserSetToAuto: Boolean,
        customPrompt: String,
        knownNames: List<ReaderNameEntry>,
        callback: (String, Boolean, List<ResultItem>, Status?) -> Unit
    ) {
        val enrichedLangItems = if (
            knownNames.isNotEmpty() &&
            (translator is NiutransTranslator || translator is YandexTranslator)
        ) {
            var remainingBudget = if (translator is YandexTranslator) YANDEX_MAX_GLOSSARY_PAIRS else Int.MAX_VALUE
            langItems.map { langItem ->
                val lb = langItem.toBuilder().clearInputItemList()
                langItem.inputItemListList.forEach { item ->
                    val userGlossary = item.glossaryListList.map { it.srcWords to it.targetWords }
                    val merged = ReaderTextRules.buildSegmentGlossary(
                        segmentText = item.input,
                        userGlossary = userGlossary,
                        glossaryIgnoreCase = item.glossaryIgnoreCase,
                        chapterNames = knownNames
                    )
                    val capped = if (merged.size > remainingBudget) merged.take(remainingBudget.coerceAtLeast(0)) else merged
                    remainingBudget = (remainingBudget - capped.size).coerceAtLeast(0)
                    val ib = item.toBuilder().clearGlossaryList()
                    capped.forEach { (src, tgt) ->
                        ib.addGlossaryList(Glossary.newBuilder().setSrcWords(src).setTargetWords(tgt).build())
                    }
                    lb.addInputItemList(ib.build())
                }
                lb.build()
            }
        } else {
            langItems
        }

        translator.translate(
            requestId = requestId,
            targetLang = targetLang,
            engineCode = engineCode,
            isAutoTrans = isAutoTrans,
            langItems = enrichedLangItems,
            sourceLang = sourceLang,
            isSourceLanguageUserSetToAuto = isSourceLanguageUserSetToAuto,
            previousTranslationInputs = emptyList(),
            customPrompt = customPrompt,
            callback = callback
        )
    }

    fun shutdown() {
        workerPool.shutdownNow()
    }
}
