package net.gtransagent.reader

import net.gtransagent.grpc.ChapterRejectReason
import net.gtransagent.grpc.ChapterResultItem
import net.gtransagent.grpc.ChapterSegmentStatus
import net.gtransagent.grpc.ChapterTranslatePayload
import net.gtransagent.grpc.ChapterTranslateRequest
import net.gtransagent.internal.LangCodes

/**
 * Deduplicated canonical chapter segment to be translated (or already resolved from cache).
 */
data class ChapterCanonicalSegment(
    val canonicalIndex: Int,
    val sid: String,
    val primaryPageIndex: Int,
    val text: String,
    val inputLang: String,
    val userGlossary: List<Pair<String, String>>,
    val glossaryIgnoreCase: Boolean,
    val glossaryHash: String,
    val cacheKey: String,
    val clientBlockIds: List<Int>,
    val owningPageIndices: Set<Int>,
    val cachedResult: CachedChapterSegment? = null
) {
    val isCachedHit: Boolean get() = cachedResult != null
}

/**
 * Single ordered line in the full-chapter reading transcript (retains duplicate occurrences as context).
 */
data class ChapterTranscriptLine(
    val transcriptIndex: Int,
    val sid: String,
    val pageIndex: Int,
    val text: String,
    val canonicalIndex: Int,
    val tokenEstimate: Int
) {
    fun formattedLine(): String = "[$sid] $text"
}

/**
 * Result of preprocessing a whole-chapter translation request.
 */
data class ChapterPreprocessOutcome(
    val chapterKey: String,
    val persistNames: Boolean,
    val pageTitle: String,
    val customPrompt: String,
    val totalBlocks: Int,
    val totalEstimatedTokens: Int,
    val immediateResults: List<ChapterResultItem>,
    val canonicalSegments: List<ChapterCanonicalSegment>,
    val transcriptLines: List<ChapterTranscriptLine>,
    val mergedUserGlossary: List<Pair<String, String>>,
    val glossaryIgnoreCase: Boolean,
    val rejectedReason: ChapterRejectReason? = null,
    val rejectedMessage: String? = null
)

/**
 * Pure preprocessing and Part-splitting pipeline for `translateChapter`:
 * 1. Enforces segment count (`<= 3,000`) and estimated source token (`<= 100,000`) budgets;
 * 2. Marks empty / symbol-only segments immediately as `CHAPTER_SEGMENT_SKIPPED` echoing original text;
 * 3. Deduplicates identical segments by `(normalizedInputLang, glossaryHash, trimmedText)` while keeping
 *    duplicate occurrences in [transcriptLines] for complete story/window context and tracking all owning
 *    pages for accurate `failedPages` fan-out;
 * 4. Queries [ReaderMemoryStore] segment cache so reconnects and failed-page retries return hits immediately.
 */
object ChapterPreprocessor {

    const val MAX_CHAPTER_SEGMENTS = 3_000
    const val MAX_CHAPTER_SOURCE_TOKENS = 100_000

    fun preprocess(
        request: ChapterTranslateRequest,
        payload: ChapterTranslatePayload,
        memoryStore: ReaderMemoryStore
    ): ChapterPreprocessOutcome {
        val scope = payload.scope
        val computedKey = ReaderMemoryStore.computeChapterKey(scope.siteHost, scope.chapterId)
        val persistNames = computedKey != null && !ReaderTextRules.isExcludedNonChapterPath(scope.chapterId)
        val effectiveChapterKey = computedKey ?: "ephemeral:${request.requestId.ifBlank { System.nanoTime().toString() }}"
        val customPrompt = payload.customPrompt.trim()

        var totalBlocks = 0
        var totalEstimatedTokens = 0
        val immediateResults = mutableListOf<ChapterResultItem>()
        val transcriptLines = mutableListOf<ChapterTranscriptLine>()

        data class MutableCanonical(
            val canonicalIndex: Int,
            val sid: String,
            val primaryPageIndex: Int,
            val text: String,
            val inputLang: String,
            val userGlossary: List<Pair<String, String>>,
            val glossaryIgnoreCase: Boolean,
            val glossaryHash: String,
            val cacheKey: String,
            val clientBlockIds: MutableList<Int> = mutableListOf(),
            val owningPages: LinkedHashSet<Int> = linkedSetOf(),
            val cachedResult: CachedChapterSegment? = null
        )

        val canonicals = mutableListOf<MutableCanonical>()
        val dedupIndexByKey = HashMap<String, Int>()
        val globalUserGlossary = LinkedHashMap<String, String>()
        var anyIgnoreCase = false

        for (page in payload.pagesList) {
            var segInPage = 0
            for (block in page.blocksList) {
                totalBlocks++
                if (totalBlocks > MAX_CHAPTER_SEGMENTS) {
                    return ChapterPreprocessOutcome(
                        chapterKey = effectiveChapterKey,
                        persistNames = false,
                        pageTitle = scope.title,
                        customPrompt = customPrompt,
                        totalBlocks = totalBlocks,
                        totalEstimatedTokens = totalEstimatedTokens,
                        immediateResults = emptyList(),
                        canonicalSegments = emptyList(),
                        transcriptLines = emptyList(),
                        mergedUserGlossary = emptyList(),
                        glossaryIgnoreCase = false,
                        rejectedReason = ChapterRejectReason.CHAPTER_REJECT_TOO_LARGE,
                        rejectedMessage = "Chapter exceeds maximum segment limit ($totalBlocks > $MAX_CHAPTER_SEGMENTS)"
                    )
                }

                if (block.glossaryIgnoreCase) {
                    anyIgnoreCase = true
                }
                val blockGlossary = mutableListOf<Pair<String, String>>()
                for (g in block.glossaryListList) {
                    if (g.srcWords.isNotBlank() && g.targetWords.isNotBlank()) {
                        val pair = g.srcWords.trim() to g.targetWords.trim()
                        blockGlossary.add(pair)
                        globalUserGlossary.putIfAbsent(pair.first, pair.second)
                    }
                }

                val trimmed = block.text.trim()
                if (!ReaderTextRules.isMeaningfulText(trimmed)) {
                    immediateResults.add(
                        ChapterResultItem.newBuilder()
                            .setItemId(block.id)
                            .setTargetString(block.text)
                            .setStatus(ChapterSegmentStatus.CHAPTER_SEGMENT_SKIPPED)
                            .build()
                    )
                    continue
                }

                segInPage++
                val sid = "p${page.index + 1}-$segInPage"
                val lineTokens = ReaderTextRules.estimateTokens("[$sid] $trimmed")
                totalEstimatedTokens += lineTokens
                if (totalEstimatedTokens > MAX_CHAPTER_SOURCE_TOKENS) {
                    return ChapterPreprocessOutcome(
                        chapterKey = effectiveChapterKey,
                        persistNames = false,
                        pageTitle = scope.title,
                        customPrompt = customPrompt,
                        totalBlocks = totalBlocks,
                        totalEstimatedTokens = totalEstimatedTokens,
                        immediateResults = emptyList(),
                        canonicalSegments = emptyList(),
                        transcriptLines = emptyList(),
                        mergedUserGlossary = emptyList(),
                        glossaryIgnoreCase = false,
                        rejectedReason = ChapterRejectReason.CHAPTER_REJECT_TOO_LARGE,
                        rejectedMessage = "Chapter exceeds maximum token budget ($totalEstimatedTokens > $MAX_CHAPTER_SOURCE_TOKENS)"
                    )
                }

                val effectiveBlockLang = block.inputLang.ifBlank { request.sourceLang }
                val normBlockLang = LangCodes.normalizeLangKey(effectiveBlockLang)
                val glossaryHash = ReaderMemoryStore.computeGlossaryHash(blockGlossary, block.glossaryIgnoreCase)
                val dedupKey = "$normBlockLang\u0001$glossaryHash\u0001$trimmed"

                val existingIdx = dedupIndexByKey[dedupKey]
                val canonicalIdx: Int
                if (existingIdx != null) {
                    canonicalIdx = existingIdx
                    val holder = canonicals[existingIdx]
                    holder.clientBlockIds.add(block.id)
                    holder.owningPages.add(page.index)
                } else {
                    canonicalIdx = canonicals.size
                    dedupIndexByKey[dedupKey] = canonicalIdx
                    val cacheKey = ReaderMemoryStore.computeSegmentCacheKey(
                        chapterKey = effectiveChapterKey,
                        engineCode = request.engineCode,
                        sourceLang = effectiveBlockLang,
                        targetLang = request.targetLang,
                        customPrompt = customPrompt,
                        glossaryHash = glossaryHash,
                        sourceText = trimmed
                    )
                    val cached = if (computedKey != null) memoryStore.getCachedSegment(cacheKey) else null
                    val created = MutableCanonical(
                        canonicalIndex = canonicalIdx,
                        sid = sid,
                        primaryPageIndex = page.index,
                        text = trimmed,
                        inputLang = effectiveBlockLang,
                        userGlossary = blockGlossary,
                        glossaryIgnoreCase = block.glossaryIgnoreCase,
                        glossaryHash = glossaryHash,
                        cacheKey = cacheKey,
                        cachedResult = cached
                    )
                    created.clientBlockIds.add(block.id)
                    created.owningPages.add(page.index)
                    canonicals.add(created)
                }

                transcriptLines.add(
                    ChapterTranscriptLine(
                        transcriptIndex = transcriptLines.size,
                        sid = sid,
                        pageIndex = page.index,
                        text = trimmed,
                        canonicalIndex = canonicalIdx,
                        tokenEstimate = lineTokens
                    )
                )
            }
        }

        // Fan out all cache-hit canonical segments across every mapped client block ID.
        val finalizedCanonicals = canonicals.map { c ->
            if (c.cachedResult != null) {
                for (clientId in c.clientBlockIds) {
                    immediateResults.add(
                        ChapterResultItem.newBuilder()
                            .setItemId(clientId)
                            .setTargetString(c.cachedResult.targetText)
                            .setStatus(c.cachedResult.status)
                            .build()
                    )
                }
            }
            ChapterCanonicalSegment(
                canonicalIndex = c.canonicalIndex,
                sid = c.sid,
                primaryPageIndex = c.primaryPageIndex,
                text = c.text,
                inputLang = c.inputLang,
                userGlossary = c.userGlossary,
                glossaryIgnoreCase = c.glossaryIgnoreCase,
                glossaryHash = c.glossaryHash,
                cacheKey = c.cacheKey,
                clientBlockIds = c.clientBlockIds.toList(),
                owningPageIndices = c.owningPages.toSet(),
                cachedResult = c.cachedResult
            )
        }

        return ChapterPreprocessOutcome(
            chapterKey = effectiveChapterKey,
            persistNames = persistNames,
            pageTitle = scope.title,
            customPrompt = customPrompt,
            totalBlocks = totalBlocks,
            totalEstimatedTokens = totalEstimatedTokens,
            immediateResults = immediateResults,
            canonicalSegments = finalizedCanonicals,
            transcriptLines = transcriptLines,
            mergedUserGlossary = globalUserGlossary.entries.map { it.key to it.value },
            glossaryIgnoreCase = anyIgnoreCase
        )
    }

    /**
     * Split ordered [transcriptLines] into token-bounded Parts, preferring page boundaries
     * and splitting inside a page only when a single page exceeds [maxPartTokens].
     */
    fun splitTranscriptIntoParts(
        transcriptLines: List<ChapterTranscriptLine>,
        maxPartTokens: Int
    ): List<List<ChapterTranscriptLine>> {
        if (transcriptLines.isEmpty()) return emptyList()
        val budget = maxPartTokens.coerceAtLeast(500)

        val pageGroups = mutableListOf<MutableList<ChapterTranscriptLine>>()
        var lastPage: Int? = null
        for (line in transcriptLines) {
            if (pageGroups.isEmpty() || line.pageIndex != lastPage) {
                pageGroups.add(mutableListOf())
                lastPage = line.pageIndex
            }
            pageGroups.last().add(line)
        }

        val parts = mutableListOf<List<ChapterTranscriptLine>>()
        var current = mutableListOf<ChapterTranscriptLine>()
        var usedTokens = 0

        for (group in pageGroups) {
            val groupTokens = group.sumOf { it.tokenEstimate }
            if (current.isNotEmpty() && usedTokens + groupTokens > budget) {
                parts.add(current)
                current = mutableListOf()
                usedTokens = 0
            }
            if (groupTokens <= budget) {
                current.addAll(group)
                usedTokens += groupTokens
            } else {
                for (line in group) {
                    if (current.isNotEmpty() && usedTokens + line.tokenEstimate > budget) {
                        parts.add(current)
                        current = mutableListOf()
                        usedTokens = 0
                    }
                    current.add(line)
                    usedTokens += line.tokenEstimate
                }
            }
        }
        if (current.isNotEmpty()) {
            parts.add(current)
        }
        return parts
    }
}
