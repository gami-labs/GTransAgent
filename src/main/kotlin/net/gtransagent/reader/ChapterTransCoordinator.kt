package net.gtransagent.reader

import io.grpc.Status
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.StreamObserver
import net.gtransagent.AgentFactory
import net.gtransagent.core.PayloadDecryptionException
import net.gtransagent.core.PayloadParseException
import net.gtransagent.core.PublicConfig
import net.gtransagent.core.TransDataConverter
import net.gtransagent.grpc.ChapterFinished
import net.gtransagent.grpc.ChapterPhase
import net.gtransagent.grpc.ChapterProgress
import net.gtransagent.grpc.ChapterRejectReason
import net.gtransagent.grpc.ChapterRejected
import net.gtransagent.grpc.ChapterResultBatch
import net.gtransagent.grpc.ChapterResultItem
import net.gtransagent.grpc.ChapterSegmentStatus
import net.gtransagent.grpc.ChapterTranslateRequest
import net.gtransagent.grpc.ChapterTranslateResponse
import net.gtransagent.grpc.Glossary
import net.gtransagent.grpc.InputItem
import net.gtransagent.grpc.LangItem
import net.gtransagent.grpc.ResultItem
import net.gtransagent.translator.BaiduTranslator
import net.gtransagent.translator.NiutransTranslator
import net.gtransagent.translator.YandexTranslator
import net.gtransagent.translator.base.ITranslator
import net.gtransagent.translator.base.SingleInputTranslator
import net.gtransagent.translator.experimental.YandexExperimentalTranslator
import net.gtransagent.translator.support.IBatchLlmTranslator
import net.gtransagent.translator.support.ILocalSingleLlmTranslator
import net.gtransagent.translator.support.LlmCancelledException
import net.gtransagent.translator.support.LlmChatException
import net.gtransagent.translator.support.LlmContentFilteredException
import net.gtransagent.translator.support.LlmFatalException
import net.gtransagent.translator.support.LlmJsonSchemaType
import net.gtransagent.translator.support.LlmTranslationSupport
import net.gtransagent.translator.support.LlmTransientException
import net.gtransagent.translator.support.ReaderCancellationToken
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Orchestrates whole-chapter streaming translation (`translateChapter` RPC) for Reader "Translate Before Reading":
 * - Single-machine bounded chapter concurrency slots with 60s queue timeout, 15s keepalive heartbeats,
 *   same-`requestId` preemption, and immediate OkHttp [okhttp3.Call] cancellation on client disconnect;
 * - Strategy A ([IBatchLlmTranslator]): lightweight 10K-token part character-name extraction, sequential Parts
 *   with `Story so far`, cold-cache warmup via serial Batch 1 + controlled concurrent JSON batch translation,
 *   4-tier typed error recovery (`CONTENT_FILTERED` prefix strip & binary split, format/truncation/`LazyEcho`
 *   binary split, transient retry + 3-batch circuit breaker, fatal auth/model immediate abort), and Part-end
 *   holdback `NeighborCheck`;
 * - Strategy B ([ILocalSingleLlmTranslator]): 30s best-effort head (~2,500 token) character-name pre-extraction
 *   followed by cross-page sliding window (`prev 3 + next 2`) concurrent streaming translation;
 * - Strategy C (Traditional NMT & Experimental): dual-budget batching (segment count + character/URL bytes),
 *   single-item serial jitter throttling for `SingleInputTranslator`-based experimental engines, and single-language
 *   grouped glossary injection for `Niutrans`/`Yandex`.
 */
class ChapterTransCoordinator(
    private val memoryStore: ReaderMemoryStore = ReaderMemoryStore.shared,
    private val translatorLookup: (String) -> ITranslator? = AgentFactory::getTranslatorByEngineKey,
    private val readerConfigProvider: () -> PublicConfig.ReaderConfig = { AgentFactory.publicConfig.effectiveReaderConfig() },
    private val queueTimeoutMs: Long = DEFAULT_QUEUE_TIMEOUT_MS,
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val netRetryBackoffMs: Long = DEFAULT_NET_RETRY_BACKOFF_MS,
    private val experimentalMinDelayMs: Long = DEFAULT_EXPERIMENTAL_MIN_DELAY_MS,
    private val experimentalMaxDelayMs: Long = DEFAULT_EXPERIMENTAL_MAX_DELAY_MS
) {
    private val logger = LoggerFactory.getLogger(ChapterTransCoordinator::class.java)

    companion object {
        const val DEFAULT_QUEUE_TIMEOUT_MS = 60_000L
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 15_000L
        const val DEFAULT_NET_RETRY_BACKOFF_MS = 1_500L
        const val DEFAULT_EXPERIMENTAL_MIN_DELAY_MS = 120L
        const val DEFAULT_EXPERIMENTAL_MAX_DELAY_MS = 180L

        private const val IMMEDIATE_PUSH_CHUNK_SIZE = 50
        private const val STREAM_FLUSH_SEGMENT_COUNT = 10
        private const val STREAM_FLUSH_INTERVAL_MS = 300L
        private const val LOCAL_HEAD_EXTRACT_MAX_TOKENS = 2_500
        private const val LOCAL_HEAD_EXTRACT_TIMEOUT_SEC = 30
        private const val MAX_CONSECUTIVE_TRANSIENT_FAILURES = 3
        private const val STORY_SO_FAR_MAX_LINES = 8

        private const val NMT_DEFAULT_MAX_CHARS = 3_000
        private const val NMT_BAIDU_MAX_CHARS = 1_500
        private const val NMT_YANDEX_EXP_MAX_ITEMS = 8
        private const val NMT_YANDEX_EXP_MAX_URL_CHARS = 1_500
        private const val YANDEX_MAX_GLOSSARY_PAIRS = 50

        private val THREAD_COUNTER = AtomicInteger(0)

        /** Shared singleton coordinator used by [net.gtransagent.GTransAgentGrpc]. */
        val shared = ChapterTransCoordinator()
    }

    private data class CanonicalOutcome(
        val canonical: ChapterCanonicalSegment,
        val output: String,
        val status: ChapterSegmentStatus
    )

    private class ChapterStreamWriter(
        private val requestId: String,
        private val observer: StreamObserver<ChapterTranslateResponse>,
        private val cancellation: ReaderCancellationToken
    ) {
        private val lock = Any()
        private val closed = AtomicBoolean(false)
        private val serverObserver = observer as? ServerCallStreamObserver<ChapterTranslateResponse>
        val lastWriteAtMs = AtomicLong(System.currentTimeMillis())

        fun isTerminated(): Boolean {
            return closed.get() || cancellation.isCancelled() || (serverObserver?.isCancelled == true)
        }

        fun sendProgress(phase: ChapterPhase, done: Int, total: Int) {
            synchronized(lock) {
                if (isTerminated()) return
                val msg = ChapterTranslateResponse.newBuilder()
                    .setRequestId(requestId)
                    .setProgress(
                        ChapterProgress.newBuilder()
                            .setPhase(phase)
                            .setDone(done.coerceAtLeast(0))
                            .setTotal(total.coerceAtLeast(0))
                            .build()
                    )
                    .build()
                runCatching {
                    observer.onNext(msg)
                    lastWriteAtMs.set(System.currentTimeMillis())
                }
            }
        }

        fun sendResultItems(items: List<ChapterResultItem>) {
            if (items.isEmpty()) return
            synchronized(lock) {
                if (isTerminated()) return
                for (chunk in items.chunked(IMMEDIATE_PUSH_CHUNK_SIZE)) {
                    if (isTerminated()) return
                    val batch = ChapterResultBatch.newBuilder().addAllItems(chunk).build()
                    val encrypted = TransDataConverter.encryptChapterResultBatch(batch)
                    val msg = ChapterTranslateResponse.newBuilder()
                        .setRequestId(requestId)
                        .setEncryptedResults(encrypted)
                        .build()
                    runCatching {
                        observer.onNext(msg)
                        lastWriteAtMs.set(System.currentTimeMillis())
                    }
                }
            }
        }

        fun sendRejectedAndComplete(reason: ChapterRejectReason, diagnosticMessage: String) {
            val boundedMsg = diagnosticMessage.replace(Regex("\\s+"), " ").trim().take(LlmTranslationSupport.MAX_ERROR_DESC_CHARS)
            synchronized(lock) {
                if (closed.get() || (serverObserver?.isCancelled == true)) return
                closed.set(true)
                val msg = ChapterTranslateResponse.newBuilder()
                    .setRequestId(requestId)
                    .setRejected(
                        ChapterRejected.newBuilder()
                            .setReason(reason)
                            .setMessage(boundedMsg)
                            .build()
                    )
                    .build()
                runCatching {
                    observer.onNext(msg)
                    observer.onCompleted()
                }
            }
        }

        fun sendFinishedAndComplete(failedPages: List<Int>) {
            synchronized(lock) {
                if (isTerminated()) {
                    closed.set(true)
                    return
                }
                closed.set(true)
                val msg = ChapterTranslateResponse.newBuilder()
                    .setRequestId(requestId)
                    .setFinished(
                        ChapterFinished.newBuilder()
                            .addAllFailedPages(failedPages.distinct().sorted())
                            .build()
                    )
                    .build()
                runCatching {
                    observer.onNext(msg)
                    observer.onCompleted()
                }
            }
        }

        fun sendGrpcError(status: Status) {
            synchronized(lock) {
                if (closed.get() || (serverObserver?.isCancelled == true)) return
                closed.set(true)
                runCatching {
                    observer.onError(status.asRuntimeException())
                }
            }
        }
    }

    private val chapterExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "reader-chapter-worker-${THREAD_COUNTER.incrementAndGet()}").apply { isDaemon = true }
    }

    private val heartbeatScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "reader-chapter-heartbeat").apply { isDaemon = true }
    }

    private val activeTasks = ConcurrentHashMap<String, ReaderCancellationToken>()

    // Fair FIFO slot gate supporting dynamic maxConcurrentChapters and cancellable queue heartbeats.
    private val slotLock = Object()
    private var runningChapterCount = 0
    private val slotWaitQueue = ArrayDeque<ReaderCancellationToken>()

    /**
     * Entry point invoked by [net.gtransagent.GTransAgentGrpc.translateChapter].
     */
    fun translateChapter(
        request: ChapterTranslateRequest,
        responseObserver: StreamObserver<ChapterTranslateResponse>
    ) {
        val token = ReaderCancellationToken()
        val serverObserver = responseObserver as? ServerCallStreamObserver<ChapterTranslateResponse>
        serverObserver?.setOnCancelHandler {
            logger.info("Chapter translation cancelled by client, requestId:{}", request.requestId)
            token.cancel()
            synchronized(slotLock) {
                slotLock.notifyAll()
            }
        }

        val writer = ChapterStreamWriter(request.requestId, responseObserver, token)
        val readerCfg = readerConfigProvider()

        if (!readerCfg.chapterTransEnabled) {
            writer.sendRejectedAndComplete(
                ChapterRejectReason.CHAPTER_REJECT_ENGINE_UNSUPPORTED,
                "Whole-chapter translation is disabled in GTransAgent config"
            )
            return
        }

        if (request.encryptedPayload.length > TransDataConverter.MAX_ENCRYPTED_CHAPTER_PAYLOAD_CHARS) {
            writer.sendRejectedAndComplete(
                ChapterRejectReason.CHAPTER_REJECT_TOO_LARGE,
                "Encrypted chapter payload exceeds 2MB wire limit"
            )
            return
        }

        val payload = try {
            if (request.encryptedPayload.isBlank()) {
                writer.sendGrpcError(Status.INVALID_ARGUMENT.withDescription("Empty encryptedPayload"))
                return
            }
            TransDataConverter.decryptChapterPayload(request.encryptedPayload)
        } catch (e: PayloadDecryptionException) {
            logger.warn("Chapter payload decryption failed for requestId:{}", request.requestId)
            writer.sendGrpcError(Status.PERMISSION_DENIED.withDescription("Failed to decrypt chapter payload"))
            return
        } catch (e: PayloadParseException) {
            logger.warn("Chapter payload protobuf parse failed for requestId:{}", request.requestId)
            writer.sendGrpcError(Status.INVALID_ARGUMENT.withDescription("Malformed chapter payload"))
            return
        }

        val translator = translatorLookup(request.engineCode)
        if (translator == null || translator.getSupportedEngines().none { it.code == request.engineCode }) {
            writer.sendRejectedAndComplete(
                ChapterRejectReason.CHAPTER_REJECT_ENGINE_UNSUPPORTED,
                "Engine '${request.engineCode}' is not enabled on this GTransAgent"
            )
            return
        }

        if (!translator.isSupported(request.targetLang)) {
            writer.sendRejectedAndComplete(
                ChapterRejectReason.CHAPTER_REJECT_ENGINE_UNSUPPORTED,
                "Engine '${request.engineCode}' does not support target language '${request.targetLang}'"
            )
            return
        }

        // Preempt any older task carrying the same requestId (aborting its in-flight HTTP calls immediately).
        if (request.requestId.isNotBlank()) {
            val previous = activeTasks.put(request.requestId, token)
            if (previous != null) {
                logger.info("Preempting previous chapter task for reconnected requestId:{}", request.requestId)
                previous.cancel()
                synchronized(slotLock) {
                    slotLock.notifyAll()
                }
            }
        }

        val roughTotalBlocks = payload.pagesList.sumOf { it.blocksCount }

        chapterExecutor.submit {
            var slotAcquired = false
            var heartbeatFuture: ScheduledFuture<*>? = null
            try {
                slotAcquired = acquireChapterSlot(
                    maxConcurrent = readerCfg.maxConcurrentChapters,
                    token = token,
                    writer = writer,
                    roughTotalBlocks = roughTotalBlocks
                )
                if (!slotAcquired) {
                    if (!token.isCancelled()) {
                        writer.sendRejectedAndComplete(
                            ChapterRejectReason.CHAPTER_REJECT_BUSY,
                            "Another chapter translation is currently running; queue timed out"
                        )
                    }
                    return@submit
                }
                if (token.isCancelled() || writer.isTerminated()) {
                    return@submit
                }

                val beginMs = System.currentTimeMillis()
                val outcome = ChapterPreprocessor.preprocess(request, payload, memoryStore)
                if (outcome.rejectedReason != null) {
                    writer.sendRejectedAndComplete(outcome.rejectedReason, outcome.rejectedMessage ?: "Rejected")
                    return@submit
                }

                val totalBlocks = outcome.totalBlocks
                if (totalBlocks == 0) {
                    writer.sendFinishedAndComplete(emptyList())
                    return@submit
                }

                val doneBlocks = AtomicInteger(0)
                val currentPhase = AtomicReference(ChapterPhase.CHAPTER_PHASE_TRANSLATING)

                if (outcome.immediateResults.isNotEmpty()) {
                    writer.sendResultItems(outcome.immediateResults)
                    doneBlocks.addAndGet(outcome.immediateResults.size)
                }

                val todoCanonicals = outcome.canonicalSegments.filter { !it.isCachedHit }
                logger.info(
                    "ChapterTrans start request:{}, chapter:{}, engine:{}, totalBlocks:{}, immediateHitOrSkip:{}, todoUnique:{}, tokens:{}",
                    request.requestId,
                    outcome.chapterKey.take(8),
                    request.engineCode,
                    totalBlocks,
                    outcome.immediateResults.size,
                    todoCanonicals.size,
                    outcome.totalEstimatedTokens
                )

                if (todoCanonicals.isEmpty()) {
                    writer.sendProgress(ChapterPhase.CHAPTER_PHASE_TRANSLATING, doneBlocks.get(), totalBlocks)
                    writer.sendFinishedAndComplete(emptyList())
                    return@submit
                }

                // Periodic keepalive heartbeat while active phase runs
                heartbeatFuture = heartbeatScheduler.scheduleAtFixedRate({
                    if (!writer.isTerminated()) {
                        val idleMs = System.currentTimeMillis() - writer.lastWriteAtMs.get()
                        if (idleMs >= heartbeatIntervalMs - 250L) {
                            writer.sendProgress(currentPhase.get(), doneBlocks.get(), totalBlocks)
                        }
                    }
                }, heartbeatIntervalMs, heartbeatIntervalMs, TimeUnit.MILLISECONDS)

                val failedPages = ConcurrentHashMap.newKeySet<Int>()

                when (translator) {
                    is IBatchLlmTranslator -> executeStrategyABatchLlm(
                        translator = translator,
                        readerCfg = readerCfg,
                        request = request,
                        outcome = outcome,
                        todoCanonicals = todoCanonicals,
                        currentPhase = currentPhase,
                        doneBlocks = doneBlocks,
                        failedPages = failedPages,
                        writer = writer,
                        token = token
                    )
                    is ILocalSingleLlmTranslator -> executeStrategyBLocalSingleLlm(
                        translator = translator,
                        readerCfg = readerCfg,
                        request = request,
                        outcome = outcome,
                        todoCanonicals = todoCanonicals,
                        currentPhase = currentPhase,
                        doneBlocks = doneBlocks,
                        failedPages = failedPages,
                        writer = writer,
                        token = token
                    )
                    else -> executeStrategyCNmt(
                        translator = translator,
                        readerCfg = readerCfg,
                        request = request,
                        outcome = outcome,
                        todoCanonicals = todoCanonicals,
                        currentPhase = currentPhase,
                        doneBlocks = doneBlocks,
                        failedPages = failedPages,
                        writer = writer,
                        token = token
                    )
                }

                if (!token.isCancelled() && !writer.isTerminated()) {
                    val sortedFailedPages = failedPages.sorted()
                    logger.info(
                        "ChapterTrans finished request:{}, chapter:{}, engine:{}, done:{}/{}, failedPages:{}, elapsed:{}ms",
                        request.requestId,
                        outcome.chapterKey.take(8),
                        request.engineCode,
                        doneBlocks.get(),
                        totalBlocks,
                        sortedFailedPages,
                        System.currentTimeMillis() - beginMs
                    )
                    writer.sendFinishedAndComplete(sortedFailedPages)
                }
            } catch (_: LlmCancelledException) {
                logger.info("ChapterTrans stopped on cancellation, requestId:{}", request.requestId)
            } catch (e: Exception) {
                logger.error("ChapterTrans unexpected error, requestId:{}, err:{}", request.requestId, e.message, e)
                writer.sendGrpcError(Status.INTERNAL.withDescription(e.message?.take(200) ?: "Internal error"))
            } finally {
                heartbeatFuture?.cancel(false)
                if (slotAcquired) {
                    releaseChapterSlot()
                }
                if (request.requestId.isNotBlank()) {
                    activeTasks.remove(request.requestId, token)
                }
            }
        }
    }

    private fun acquireChapterSlot(
        maxConcurrent: Int,
        token: ReaderCancellationToken,
        writer: ChapterStreamWriter,
        roughTotalBlocks: Int
    ): Boolean {
        val safeLimit = maxConcurrent.coerceAtLeast(1)
        val deadline = System.currentTimeMillis() + queueTimeoutMs
        var queuedProgressSent = false
        var lastQueuedBeatMs = 0L

        synchronized(slotLock) {
            if (token.isCancelled()) return false
            if (runningChapterCount < safeLimit && slotWaitQueue.isEmpty()) {
                runningChapterCount++
                return true
            }
            slotWaitQueue.addLast(token)
        }

        try {
            while (true) {
                if (token.isCancelled() || writer.isTerminated()) return false
                val now = System.currentTimeMillis()
                if (!queuedProgressSent || now - lastQueuedBeatMs >= heartbeatIntervalMs) {
                    writer.sendProgress(ChapterPhase.CHAPTER_PHASE_QUEUED, 0, roughTotalBlocks)
                    queuedProgressSent = true
                    lastQueuedBeatMs = now
                }

                val remaining = deadline - now
                if (remaining <= 0L) {
                    return false
                }
                val waitStep = minOf(remaining, heartbeatIntervalMs)
                synchronized(slotLock) {
                    if (token.isCancelled()) return false
                    if (runningChapterCount < safeLimit && slotWaitQueue.peekFirst() === token) {
                        slotWaitQueue.removeFirst()
                        runningChapterCount++
                        return true
                    }
                    try {
                        slotLock.wait(waitStep)
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                    if (!token.isCancelled() && runningChapterCount < safeLimit && slotWaitQueue.peekFirst() === token) {
                        slotWaitQueue.removeFirst()
                        runningChapterCount++
                        return true
                    }
                }
            }
        } finally {
            synchronized(slotLock) {
                slotWaitQueue.remove(token)
            }
        }
    }

    private fun releaseChapterSlot() {
        synchronized(slotLock) {
            if (runningChapterCount > 0) {
                runningChapterCount--
            }
            slotLock.notifyAll()
        }
    }

    // ==================== Shared Result Emission & Fan-Out ====================

    private fun commitAndEmitCanonicalOutcomes(
        outcomes: List<CanonicalOutcome>,
        persistCache: Boolean,
        doneBlocks: AtomicInteger,
        totalBlocks: Int,
        failedPages: MutableSet<Int>,
        writer: ChapterStreamWriter
    ) {
        if (outcomes.isEmpty()) return
        val clientItems = mutableListOf<ChapterResultItem>()
        for (o in outcomes) {
            val seg = o.canonical
            if (o.status == ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED) {
                failedPages.addAll(seg.owningPageIndices)
            } else if (persistCache &&
                (o.status == ChapterSegmentStatus.CHAPTER_SEGMENT_OK || o.status == ChapterSegmentStatus.CHAPTER_SEGMENT_SKIPPED)
            ) {
                memoryStore.putCachedSegment(seg.cacheKey, seg.text, o.output, o.status)
            }
            val wireText = if (o.status == ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED) "" else o.output
            for (clientId in seg.clientBlockIds) {
                clientItems.add(
                    ChapterResultItem.newBuilder()
                        .setItemId(clientId)
                        .setTargetString(wireText)
                        .setStatus(o.status)
                        .build()
                )
            }
        }
        writer.sendResultItems(clientItems)
        val updatedDone = doneBlocks.addAndGet(clientItems.size)
        writer.sendProgress(ChapterPhase.CHAPTER_PHASE_TRANSLATING, updatedDone, totalBlocks)
    }

    private fun classifyLlmSegmentOutput(
        canonical: ChapterCanonicalSegment,
        rawOutput: String
    ): CanonicalOutcome {
        val cleaned = ReaderTextRules.cleanTranslationOutput(rawOutput, canonical.text)
        if (cleaned.isEmpty()) {
            return CanonicalOutcome(canonical, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED)
        }
        val keptUnchanged = cleaned == canonical.text
        if (keptUnchanged) {
            return CanonicalOutcome(canonical, canonical.text, ChapterSegmentStatus.CHAPTER_SEGMENT_SKIPPED)
        }
        val isCommentary = ReaderTextRules.looksLikeCommentary(cleaned, canonical.text)
        val isLeak = ReaderTextRules.looksLikeContextLeak(cleaned, canonical.text)
        if (isLeak) {
            // Do not render leaked reference blocks onto speech bubbles; degrade without caching.
            return CanonicalOutcome(canonical, canonical.text, ChapterSegmentStatus.CHAPTER_SEGMENT_DEGRADED)
        }
        if (isCommentary) {
            return CanonicalOutcome(canonical, cleaned, ChapterSegmentStatus.CHAPTER_SEGMENT_DEGRADED)
        }
        return CanonicalOutcome(canonical, cleaned, ChapterSegmentStatus.CHAPTER_SEGMENT_OK)
    }

    private fun resolveDeferredSuspects(
        deferredMap: Map<Int, CanonicalOutcome>,
        partLines: List<ChapterTranscriptLine>,
        outcomesByCanonicalIdx: Map<Int, CanonicalOutcome>,
        allCanonicals: List<ChapterCanonicalSegment>
    ): List<CanonicalOutcome> {
        if (deferredMap.isEmpty()) return emptyList()

        fun outputForCanonical(idx: Int): String {
            outcomesByCanonicalIdx[idx]?.let { return it.output }
            allCanonicals.getOrNull(idx)?.cachedResult?.let { return it.targetText }
            return ""
        }

        val resolved = mutableListOf<CanonicalOutcome>()
        for ((canonicalIdx, suspectOutcome) in deferredMap) {
            // Find positions in partLines where this canonical segment appears
            val positions = partLines.indices.filter { partLines[it].canonicalIndex == canonicalIdx }
            var copied = false
            outer@ for (pos in positions) {
                val from = (pos - 2).coerceAtLeast(0)
                val to = (pos + 2).coerceAtMost(partLines.lastIndex)
                for (nPos in from..to) {
                    if (nPos == pos) continue
                    val nLine = partLines[nPos]
                    if (nLine.canonicalIndex == canonicalIdx) continue
                    val nOut = outputForCanonical(nLine.canonicalIndex)
                    if (ReaderTextRules.copiesNeighbor(
                            source = suspectOutcome.canonical.text,
                            output = suspectOutcome.output,
                            neighborSource = nLine.text,
                            neighborOutput = nOut
                        )
                    ) {
                        copied = true
                        break@outer
                    }
                }
            }
            if (copied) {
                resolved.add(
                    CanonicalOutcome(
                        canonical = suspectOutcome.canonical,
                        output = suspectOutcome.canonical.text,
                        status = ChapterSegmentStatus.CHAPTER_SEGMENT_SKIPPED
                    )
                )
            } else {
                resolved.add(suspectOutcome)
            }
        }
        return resolved
    }

    // ==================== Strategy A: 10 Cloud Batch LLMs ====================

    private fun executeStrategyABatchLlm(
        translator: IBatchLlmTranslator,
        readerCfg: PublicConfig.ReaderConfig,
        request: ChapterTranslateRequest,
        outcome: ChapterPreprocessOutcome,
        todoCanonicals: List<ChapterCanonicalSegment>,
        currentPhase: AtomicReference<ChapterPhase>,
        doneBlocks: AtomicInteger,
        failedPages: MutableSet<Int>,
        writer: ChapterStreamWriter,
        token: ReaderCancellationToken
    ) {
        val parts = ChapterPreprocessor.splitTranscriptIntoParts(
            outcome.transcriptLines,
            readerCfg.llmChapterPartTokens
        )
        val nameTable = LinkedHashMap<String, ReaderNameEntry>()
        if (outcome.persistNames) {
            memoryStore.getChapterNames(outcome.chapterKey, request.targetLang).forEach { entry ->
                nameTable[entry.key] = entry
            }
        }

        var fatalAborted = false

        // Stage 1: Whole-chapter lightweight character-name extraction
        if (readerCfg.llmChapterAnalyzeNames && parts.isNotEmpty()) {
            currentPhase.set(ChapterPhase.CHAPTER_PHASE_ANALYZING)
            writer.sendProgress(ChapterPhase.CHAPTER_PHASE_ANALYZING, doneBlocks.get(), outcome.totalBlocks)

            for ((partIdx, partLines) in parts.withIndex()) {
                token.throwIfCancelled()
                val partLabel = if (parts.size > 1) " (part ${partIdx + 1} of ${parts.size})" else ""
                val analysisUserPrompt = ReaderPromptBuilder.buildChapterAnalysisUserPrompt(
                    partLines = partLines.map { it.formattedLine() },
                    srcLangCode = request.sourceLang,
                    targetLangCode = request.targetLang,
                    knownNames = nameTable.values,
                    partLabel = partLabel
                )
                try {
                    val res = translator.sendJsonChat(
                        engineCode = request.engineCode,
                        systemPrompt = ReaderPromptBuilder.CHAPTER_ANALYSIS_SYSTEM_PROMPT,
                        userPrompt = analysisUserPrompt,
                        schemaType = LlmJsonSchemaType.CHAPTER_NAMES,
                        cancellation = token,
                        minMaxTokens = 4096
                    )
                    val rawNames = ReaderTextRules.parseChapterNamesJson(res.normalizedJson)
                    val validated = ReaderTextRules.validateAndExpandChapterNames(
                        rawItems = rawNames,
                        segmentTexts = partLines.map { it.text },
                        srcLang = request.sourceLang,
                        targetLang = request.targetLang,
                        knownEntries = nameTable.values
                    )
                    for (entry in validated) {
                        val existing = nameTable[entry.key]
                        if (existing == null) {
                            if (nameTable.size < ReaderMemoryStore.DEFAULT_MAX_NAMES_PER_LANG) {
                                nameTable[entry.key] = entry
                            }
                        } else if (entry.surfaces.isNotEmpty()) {
                            nameTable[entry.key] = existing.copy(
                                surfaces = (existing.surfaces + entry.surfaces).distinct()
                            )
                        }
                    }
                    if (outcome.persistNames && validated.isNotEmpty()) {
                        memoryStore.putChapterNamesIfAbsent(outcome.chapterKey, request.targetLang, validated)
                    }
                } catch (e: LlmCancelledException) {
                    throw e
                } catch (e: LlmFatalException) {
                    logger.error(
                        "ChapterTrans request:{} fatal auth/model error during analysis: {}",
                        request.requestId, e.message
                    )
                    fatalAborted = true
                    break
                } catch (e: Exception) {
                    logger.warn(
                        "ChapterTrans request:{} name analysis{} failed, degrading to translation: {}",
                        request.requestId, partLabel, e.message?.take(160)
                    )
                }
            }
        }

        // Stage 2: Sequential Parts + Serial Batch 1 Cache Warmup + Concurrent JSON Batch Translation
        currentPhase.set(ChapterPhase.CHAPTER_PHASE_TRANSLATING)
        writer.sendProgress(ChapterPhase.CHAPTER_PHASE_TRANSLATING, doneBlocks.get(), outcome.totalBlocks)

        if (fatalAborted) {
            val allFailed = todoCanonicals.map {
                CanonicalOutcome(it, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED)
            }
            commitAndEmitCanonicalOutcomes(allFailed, false, doneBlocks, outcome.totalBlocks, failedPages, writer)
            return
        }

        val batchSystemPrompt = ReaderPromptBuilder.buildChapterBatchSystemPrompt(
            srcLangCode = request.sourceLang,
            targetLangCode = request.targetLang,
            rawPageTitle = outcome.pageTitle,
            characters = nameTable.values,
            glossary = outcome.mergedUserGlossary,
            glossaryIgnoreCase = outcome.glossaryIgnoreCase,
            customPrompt = outcome.customPrompt
        )

        val effectiveConcurrency = minOf(translator.getConcurrent(), 3).coerceAtLeast(1)
        val batchSize = readerCfg.llmChapterBatchSize.coerceAtLeast(1)
        val batchPool = Executors.newFixedThreadPool(effectiveConcurrency) { r ->
            Thread(r, "chapter-llm-batch-${THREAD_COUNTER.incrementAndGet()}").apply { isDaemon = true }
        }

        val translatedCanonicalIds = HashSet<Int>()
        val allOutcomesByCanonical = ConcurrentHashMap<Int, CanonicalOutcome>()
        val consecutiveTransientFailures = AtomicInteger(0)
        val fatalCircuitOpen = AtomicBoolean(false)
        var storySoFar: List<String>? = null

        try {
            for ((partIdx, partLines) in parts.withIndex()) {
                token.throwIfCancelled()

                val todoInPart = mutableListOf<ChapterCanonicalSegment>()
                for (line in partLines) {
                    val seg = outcome.canonicalSegments[line.canonicalIndex]
                    if (!seg.isCachedHit && translatedCanonicalIds.add(seg.canonicalIndex)) {
                        todoInPart.add(seg)
                    }
                }
                if (todoInPart.isEmpty()) continue

                val partLabel = if (parts.size > 1) " (part ${partIdx + 1} of ${parts.size})" else ""
                val partReferencePrefix = ReaderPromptBuilder.buildChapterPartReferencePrefix(
                    partLines = partLines.map { it.formattedLine() },
                    storySoFar = storySoFar,
                    partLabel = partLabel
                )
                val batches = todoInPart.chunked(batchSize)
                val deferredSuspects = ConcurrentHashMap<Int, CanonicalOutcome>()

                val handleBatchCompleted: (List<CanonicalOutcome>) -> Unit = { batchOutcomes ->
                    val immediateCommit = mutableListOf<CanonicalOutcome>()
                    for (bo in batchOutcomes) {
                        allOutcomesByCanonical[bo.canonical.canonicalIndex] = bo
                        if (bo.status == ChapterSegmentStatus.CHAPTER_SEGMENT_OK &&
                            ReaderTextRules.isNeighborCopySuspect(bo.canonical.text, bo.output)
                        ) {
                            deferredSuspects[bo.canonical.canonicalIndex] = bo
                        } else {
                            immediateCommit.add(bo)
                        }
                    }
                    if (immediateCommit.isNotEmpty()) {
                        commitAndEmitCanonicalOutcomes(
                            outcomes = immediateCommit,
                            persistCache = outcome.persistNames,
                            doneBlocks = doneBlocks,
                            totalBlocks = outcome.totalBlocks,
                            failedPages = failedPages,
                            writer = writer
                        )
                    }
                }

                // Batch 0 runs serially first to warm cloud implicit prefix cache and fail-fast on fatal auth errors.
                val firstBatchOutcomes = translateLlmBatchWithFallback(
                    translator = translator,
                    request = request,
                    batchSystemPrompt = batchSystemPrompt,
                    partReferencePrefix = partReferencePrefix,
                    batch = batches[0],
                    includeChapterPrefix = true,
                    consecutiveTransientFailures = consecutiveTransientFailures,
                    fatalCircuitOpen = fatalCircuitOpen,
                    token = token
                )
                handleBatchCompleted(firstBatchOutcomes)

                if (batches.size > 1 && !token.isCancelled()) {
                    val remainingTasks = batches.drop(1).map { batch ->
                        Callable {
                            val res = translateLlmBatchWithFallback(
                                translator = translator,
                                request = request,
                                batchSystemPrompt = batchSystemPrompt,
                                partReferencePrefix = partReferencePrefix,
                                batch = batch,
                                includeChapterPrefix = true,
                                consecutiveTransientFailures = consecutiveTransientFailures,
                                fatalCircuitOpen = fatalCircuitOpen,
                                token = token
                            )
                            handleBatchCompleted(res)
                            res
                        }
                    }
                    val futures = remainingTasks.map { batchPool.submit(it) }
                    for (f in futures) {
                        try {
                            f.get()
                        } catch (ee: ExecutionException) {
                            val cause = ee.cause ?: ee
                            if (cause is LlmCancelledException) throw cause
                            throw cause
                        }
                    }
                }

                token.throwIfCancelled()

                // Part-end NeighborCheck for held-back suspect short segments
                if (deferredSuspects.isNotEmpty()) {
                    val resolvedDeferred = resolveDeferredSuspects(
                        deferredMap = deferredSuspects,
                        partLines = partLines,
                        outcomesByCanonicalIdx = allOutcomesByCanonical,
                        allCanonicals = outcome.canonicalSegments
                    )
                    resolvedDeferred.forEach { allOutcomesByCanonical[it.canonical.canonicalIndex] = it }
                    commitAndEmitCanonicalOutcomes(
                        outcomes = resolvedDeferred,
                        persistCache = outcome.persistNames,
                        doneBlocks = doneBlocks,
                        totalBlocks = outcome.totalBlocks,
                        failedPages = failedPages,
                        writer = writer
                    )
                }

                // Prepare Story so far (last 8 non-failed lines) for the next Part
                storySoFar = partLines.mapNotNull { line ->
                    val seg = outcome.canonicalSegments[line.canonicalIndex]
                    val resolved = allOutcomesByCanonical[line.canonicalIndex]
                    when {
                        resolved != null && resolved.status != ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED ->
                            "[${line.sid}] ${line.text} -> ${resolved.output}"
                        seg.cachedResult != null ->
                            "[${line.sid}] ${line.text} -> ${seg.cachedResult.targetText}"
                        else -> null
                    }
                }.takeLast(STORY_SO_FAR_MAX_LINES)
            }
        } finally {
            batchPool.shutdownNow()
        }
    }

    private fun translateLlmBatchWithFallback(
        translator: IBatchLlmTranslator,
        request: ChapterTranslateRequest,
        batchSystemPrompt: String,
        partReferencePrefix: String,
        batch: List<ChapterCanonicalSegment>,
        includeChapterPrefix: Boolean,
        consecutiveTransientFailures: AtomicInteger,
        fatalCircuitOpen: AtomicBoolean,
        token: ReaderCancellationToken
    ): List<CanonicalOutcome> {
        if (batch.isEmpty()) return emptyList()
        token.throwIfCancelled()

        if (fatalCircuitOpen.get() || consecutiveTransientFailures.get() >= MAX_CONSECUTIVE_TRANSIENT_FAILURES) {
            return batch.map { CanonicalOutcome(it, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED) }
        }

        val batchTexts = batch.map { it.text }
        val taskPrompt = ReaderPromptBuilder.buildChapterBatchTaskPrompt(
            srcLangCode = request.sourceLang,
            targetLangCode = request.targetLang,
            batchTexts = batchTexts
        )

        var attempt = 0
        var lastWasFormatError = false

        while (attempt < 2) {
            token.throwIfCancelled()
            attempt++
            try {
                val chatRes = translator.sendJsonChat(
                    engineCode = request.engineCode,
                    systemPrompt = batchSystemPrompt,
                    userPrompt = taskPrompt,
                    schemaType = LlmJsonSchemaType.TRANSLATIONS,
                    cancellation = token,
                    minMaxTokens = 8192,
                    cacheableUserPrefix = if (includeChapterPrefix) partReferencePrefix else null
                )
                consecutiveTransientFailures.set(0)

                if (chatRes.truncated) {
                    lastWasFormatError = true
                    logger.warn(
                        "ChapterTrans request:{} batch {}..{} (size={}) truncated on attempt {}",
                        request.requestId, batch.first().sid, batch.last().sid, batch.size, attempt
                    )
                    continue
                }

                val parsed = ReaderLiveCoordinator.shared.tryParseStrictLiveBatchResponse(
                    rawJson = chatRes.normalizedJson,
                    expectedSize = batch.size
                )
                if (parsed == null) {
                    lastWasFormatError = true
                    logger.warn(
                        "ChapterTrans request:{} batch {}..{} (size={}) JSON misaligned on attempt {}",
                        request.requestId, batch.first().sid, batch.last().sid, batch.size, attempt
                    )
                    continue
                }

                if (ReaderTextRules.isLazyEchoBatch(
                        sources = batchTexts,
                        outputs = parsed.translations,
                        srcLang = request.sourceLang,
                        targetLang = request.targetLang
                    )
                ) {
                    lastWasFormatError = true
                    logger.warn(
                        "ChapterTrans request:{} batch {}..{} (size={}) hit LazyEcho on attempt {}",
                        request.requestId, batch.first().sid, batch.last().sid, batch.size, attempt
                    )
                    continue
                }

                return batch.mapIndexed { idx, seg ->
                    classifyLlmSegmentOutput(seg, parsed.translations[idx])
                }
            } catch (e: LlmCancelledException) {
                throw e
            } catch (e: LlmContentFilteredException) {
                consecutiveTransientFailures.set(0)
                if (includeChapterPrefix) {
                    logger.warn(
                        "ChapterTrans request:{} batch {}..{} (size={}) hit CONTENT_FILTERED with prefix, retrying without prefix",
                        request.requestId, batch.first().sid, batch.last().sid, batch.size
                    )
                    return translateLlmBatchWithFallback(
                        translator = translator,
                        request = request,
                        batchSystemPrompt = batchSystemPrompt,
                        partReferencePrefix = partReferencePrefix,
                        batch = batch,
                        includeChapterPrefix = false,
                        consecutiveTransientFailures = consecutiveTransientFailures,
                        fatalCircuitOpen = fatalCircuitOpen,
                        token = token
                    )
                }
                if (batch.size > 1) {
                    val half = batch.size / 2
                    logger.warn(
                        "ChapterTrans request:{} batch {}..{} (size={}) hit CONTENT_FILTERED without prefix, splitting in half",
                        request.requestId, batch.first().sid, batch.last().sid, batch.size
                    )
                    val left = translateLlmBatchWithFallback(
                        translator, request, batchSystemPrompt, partReferencePrefix,
                        batch.subList(0, half), false, consecutiveTransientFailures, fatalCircuitOpen, token
                    )
                    val right = translateLlmBatchWithFallback(
                        translator, request, batchSystemPrompt, partReferencePrefix,
                        batch.subList(half, batch.size), false, consecutiveTransientFailures, fatalCircuitOpen, token
                    )
                    return left + right
                }
                logger.warn("ChapterTrans request:{} single segment {} blocked by content filter", request.requestId, batch.first().sid)
                return listOf(CanonicalOutcome(batch.first(), "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED))
            } catch (e: LlmFatalException) {
                fatalCircuitOpen.set(true)
                logger.error("ChapterTrans request:{} fatal LLM error, opening circuit: {}", request.requestId, e.message)
                return batch.map { CanonicalOutcome(it, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED) }
            } catch (e: LlmChatException) {
                lastWasFormatError = false
                logger.warn(
                    "ChapterTrans request:{} transient LLM error on batch {}..{} (attempt {}): {}",
                    request.requestId, batch.first().sid, batch.last().sid, attempt, e.message?.take(160)
                )
                if (attempt < 2) {
                    token.sleepCancellable(netRetryBackoffMs)
                }
            }
        }

        token.throwIfCancelled()

        if (lastWasFormatError && batch.size > 1) {
            val half = batch.size / 2
            logger.info(
                "ChapterTrans request:{} splitting format-failed batch {}..{} (size={}) in half without prefix",
                request.requestId, batch.first().sid, batch.last().sid, batch.size
            )
            val left = translateLlmBatchWithFallback(
                translator, request, batchSystemPrompt, partReferencePrefix,
                batch.subList(0, half), false, consecutiveTransientFailures, fatalCircuitOpen, token
            )
            val right = translateLlmBatchWithFallback(
                translator, request, batchSystemPrompt, partReferencePrefix,
                batch.subList(half, batch.size), false, consecutiveTransientFailures, fatalCircuitOpen, token
            )
            return left + right
        }

        if (!lastWasFormatError) {
            val fails = consecutiveTransientFailures.incrementAndGet()
            if (fails >= MAX_CONSECUTIVE_TRANSIENT_FAILURES) {
                logger.warn("ChapterTrans request:{} transient circuit opened after {} failed batches", request.requestId, fails)
            }
        }

        return batch.map { CanonicalOutcome(it, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED) }
    }

    // ==================== Strategy B: Local Single-Segment LLMs (Ollama / LMStudio) ====================

    private fun executeStrategyBLocalSingleLlm(
        translator: ILocalSingleLlmTranslator,
        readerCfg: PublicConfig.ReaderConfig,
        request: ChapterTranslateRequest,
        outcome: ChapterPreprocessOutcome,
        todoCanonicals: List<ChapterCanonicalSegment>,
        currentPhase: AtomicReference<ChapterPhase>,
        doneBlocks: AtomicInteger,
        failedPages: MutableSet<Int>,
        writer: ChapterStreamWriter,
        token: ReaderCancellationToken
    ) {
        val nameTable = LinkedHashMap<String, ReaderNameEntry>()
        if (outcome.persistNames) {
            memoryStore.getChapterNames(outcome.chapterKey, request.targetLang).forEach { nameTable[it.key] = it }
        }

        // Stage 1: Best-effort single opening (~2,500 token) character-name pre-extraction (30s short timeout)
        if (readerCfg.llmChapterAnalyzeNames && outcome.transcriptLines.isNotEmpty()) {
            currentPhase.set(ChapterPhase.CHAPTER_PHASE_ANALYZING)
            writer.sendProgress(ChapterPhase.CHAPTER_PHASE_ANALYZING, doneBlocks.get(), outcome.totalBlocks)

            val headLines = mutableListOf<ChapterTranscriptLine>()
            var headTokens = 0
            for (line in outcome.transcriptLines) {
                if (headLines.isNotEmpty() && headTokens + line.tokenEstimate > LOCAL_HEAD_EXTRACT_MAX_TOKENS) {
                    break
                }
                headLines.add(line)
                headTokens += line.tokenEstimate
            }

            if (headLines.isNotEmpty()) {
                val analysisPrompt = ReaderPromptBuilder.buildChapterAnalysisUserPrompt(
                    partLines = headLines.map { it.formattedLine() },
                    srcLangCode = request.sourceLang,
                    targetLangCode = request.targetLang,
                    knownNames = nameTable.values
                )
                val rawJson = translator.tryExtractJsonOnce(
                    engineCode = request.engineCode,
                    systemPrompt = ReaderPromptBuilder.CHAPTER_ANALYSIS_SYSTEM_PROMPT,
                    userPrompt = analysisPrompt,
                    timeoutSeconds = LOCAL_HEAD_EXTRACT_TIMEOUT_SEC,
                    cancellation = token
                )
                if (!rawJson.isNullOrBlank()) {
                    val parsed = runCatching { ReaderTextRules.parseChapterNamesJson(rawJson) }.getOrDefault(emptyList())
                    val validated = ReaderTextRules.validateAndExpandChapterNames(
                        rawItems = parsed,
                        segmentTexts = headLines.map { it.text },
                        srcLang = request.sourceLang,
                        targetLang = request.targetLang,
                        knownEntries = nameTable.values
                    )
                    validated.forEach { entry ->
                        if (nameTable.size < ReaderMemoryStore.DEFAULT_MAX_NAMES_PER_LANG) {
                            nameTable.putIfAbsent(entry.key, entry)
                        }
                    }
                    if (outcome.persistNames && validated.isNotEmpty()) {
                        memoryStore.putChapterNamesIfAbsent(outcome.chapterKey, request.targetLang, validated)
                    }
                }
            }
        }

        // Stage 2: Cross-page sliding neighbor window (prev 3 + next 2) streaming translation
        token.throwIfCancelled()
        currentPhase.set(ChapterPhase.CHAPTER_PHASE_TRANSLATING)
        writer.sendProgress(ChapterPhase.CHAPTER_PHASE_TRANSLATING, doneBlocks.get(), outcome.totalBlocks)

        val firstTranscriptPosByCanonical = HashMap<Int, Int>()
        outcome.transcriptLines.forEachIndexed { idx, line ->
            firstTranscriptPosByCanonical.putIfAbsent(line.canonicalIndex, idx)
        }

        val contextEnabled = translator.isContextEnabled()
        val customYamlSystemPrompt = translator.getCustomSystemPromptOrNull()
        val chapterNamesList = nameTable.values.toList()
        val concurrency = translator.getConcurrent().coerceAtLeast(1)
        val localPool = Executors.newFixedThreadPool(concurrency) { r ->
            Thread(r, "chapter-local-llm-${THREAD_COUNTER.incrementAndGet()}").apply { isDaemon = true }
        }

        val flushLock = Any()
        val pendingFlush = mutableListOf<CanonicalOutcome>()
        var lastFlushMs = System.currentTimeMillis()
        val deferredSuspects = ConcurrentHashMap<Int, CanonicalOutcome>()
        val allOutcomesByCanonical = ConcurrentHashMap<Int, CanonicalOutcome>()

        fun flushPending(force: Boolean) {
            var toEmit: List<CanonicalOutcome>? = null
            synchronized(flushLock) {
                val now = System.currentTimeMillis()
                if (pendingFlush.isNotEmpty() &&
                    (force || pendingFlush.size >= STREAM_FLUSH_SEGMENT_COUNT || now - lastFlushMs >= STREAM_FLUSH_INTERVAL_MS)
                ) {
                    toEmit = pendingFlush.toList()
                    pendingFlush.clear()
                    lastFlushMs = now
                }
            }
            if (!toEmit.isNullOrEmpty()) {
                commitAndEmitCanonicalOutcomes(
                    outcomes = toEmit!!,
                    persistCache = outcome.persistNames,
                    doneBlocks = doneBlocks,
                    totalBlocks = outcome.totalBlocks,
                    failedPages = failedPages,
                    writer = writer
                )
            }
        }

        try {
            val tasks = todoCanonicals.map { seg ->
                Callable {
                    token.throwIfCancelled()
                    val tPos = firstTranscriptPosByCanonical[seg.canonicalIndex] ?: 0
                    val prev3 = if (contextEnabled) {
                        ((tPos - 3).coerceAtLeast(0) until tPos).map { outcome.transcriptLines[it].text }
                    } else {
                        emptyList()
                    }
                    val next2 = if (contextEnabled) {
                        ((tPos + 1)..(tPos + 2).coerceAtMost(outcome.transcriptLines.lastIndex))
                            .map { outcome.transcriptLines[it].text }
                    } else {
                        emptyList()
                    }

                    val segGlossary = ReaderTextRules.buildSegmentGlossary(
                        segmentText = seg.text,
                        userGlossary = seg.userGlossary,
                        glossaryIgnoreCase = seg.glossaryIgnoreCase,
                        chapterNames = chapterNamesList
                    )
                    val sysPrompt = ReaderPromptBuilder.buildLocalSingleSystemPrompt(
                        srcLangCode = seg.inputLang.ifBlank { request.sourceLang },
                        targetLangCode = request.targetLang,
                        glossaryIgnoreCase = seg.glossaryIgnoreCase,
                        isWebText = false,
                        rawPageTitle = outcome.pageTitle,
                        customYamlSystemPrompt = customYamlSystemPrompt,
                        userCustomPrompt = outcome.customPrompt
                    )
                    val usrPrompt = ReaderPromptBuilder.buildLocalSingleUserPrompt(
                        targetLangCode = request.targetLang,
                        glossaryWords = segGlossary,
                        glossaryIgnoreCase = seg.glossaryIgnoreCase,
                        precedingContext = emptyList(),
                        prevNeighbors = prev3,
                        nextNeighbors = next2,
                        originalText = seg.text
                    )

                    val segOutcome = try {
                        val rawOut = translator.sendReaderSingleChat(
                            engineCode = request.engineCode,
                            systemPrompt = sysPrompt,
                            userPrompt = usrPrompt,
                            cancellation = token
                        )
                        classifyLlmSegmentOutput(seg, rawOut)
                    } catch (e: LlmCancelledException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("Local LLM segment {} failed: {}", seg.sid, e.message?.take(120))
                        CanonicalOutcome(seg, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED)
                    }

                    allOutcomesByCanonical[seg.canonicalIndex] = segOutcome
                    if (segOutcome.status == ChapterSegmentStatus.CHAPTER_SEGMENT_OK &&
                        ReaderTextRules.isNeighborCopySuspect(seg.text, segOutcome.output)
                    ) {
                        deferredSuspects[seg.canonicalIndex] = segOutcome
                    } else {
                        synchronized(flushLock) {
                            pendingFlush.add(segOutcome)
                        }
                        flushPending(force = false)
                    }
                }
            }

            val futures = tasks.map { localPool.submit(it) }
            for (f in futures) {
                try {
                    f.get()
                } catch (ee: ExecutionException) {
                    val cause = ee.cause ?: ee
                    if (cause is LlmCancelledException) throw cause
                    throw cause
                }
            }

            flushPending(force = true)
            token.throwIfCancelled()

            if (deferredSuspects.isNotEmpty()) {
                val resolved = resolveDeferredSuspects(
                    deferredMap = deferredSuspects,
                    partLines = outcome.transcriptLines,
                    outcomesByCanonicalIdx = allOutcomesByCanonical,
                    allCanonicals = outcome.canonicalSegments
                )
                commitAndEmitCanonicalOutcomes(
                    outcomes = resolved,
                    persistCache = outcome.persistNames,
                    doneBlocks = doneBlocks,
                    totalBlocks = outcome.totalBlocks,
                    failedPages = failedPages,
                    writer = writer
                )
            }
        } finally {
            localPool.shutdownNow()
        }
    }

    // ==================== Strategy C: Traditional NMT & Experimental Engines ====================

    private fun executeStrategyCNmt(
        translator: ITranslator,
        readerCfg: PublicConfig.ReaderConfig,
        request: ChapterTranslateRequest,
        outcome: ChapterPreprocessOutcome,
        todoCanonicals: List<ChapterCanonicalSegment>,
        currentPhase: AtomicReference<ChapterPhase>,
        doneBlocks: AtomicInteger,
        failedPages: MutableSet<Int>,
        writer: ChapterStreamWriter,
        token: ReaderCancellationToken
    ) {
        currentPhase.set(ChapterPhase.CHAPTER_PHASE_TRANSLATING)
        writer.sendProgress(ChapterPhase.CHAPTER_PHASE_TRANSLATING, doneBlocks.get(), outcome.totalBlocks)

        val isExperimental = translator.javaClass.name.contains(".experimental.")
        val isSingleInputExperimental = isExperimental && translator is SingleInputTranslator
        val isYandexExperimental = translator is YandexExperimentalTranslator
        val isBaidu = translator is BaiduTranslator
        val supportsGlossary = translator is NiutransTranslator || translator is YandexTranslator

        val knownNames = if (supportsGlossary && outcome.persistNames) {
            memoryStore.getChapterNames(outcome.chapterKey, request.targetLang)
        } else {
            emptyList()
        }

        if (isSingleInputExperimental) {
            // SingleInputTranslator-based experimental engines have internal mConcurrent=3 pools;
            // execute 1 segment at a time with inter-request jitter to prevent 429 IP bans,
            // flushing results to the client every 10 segments or 300 ms.
            val pending = mutableListOf<CanonicalOutcome>()
            var lastFlushMs = System.currentTimeMillis()

            for ((idx, seg) in todoCanonicals.withIndex()) {
                token.throwIfCancelled()
                if (idx > 0 && experimentalMaxDelayMs > 0L) {
                    val jitter = if (experimentalMaxDelayMs > experimentalMinDelayMs) {
                        experimentalMinDelayMs + ThreadLocalRandom.current().nextLong(experimentalMaxDelayMs - experimentalMinDelayMs + 1)
                    } else {
                        experimentalMinDelayMs
                    }
                    token.sleepCancellable(jitter)
                }

                val singleOutcome = invokeNmtBatchSync(
                    translator = translator,
                    request = request,
                    batch = listOf(seg),
                    knownNames = emptyList(),
                    isYandex = false,
                    token = token
                ).single()

                pending.add(singleOutcome)
                val now = System.currentTimeMillis()
                if (pending.size >= STREAM_FLUSH_SEGMENT_COUNT || now - lastFlushMs >= STREAM_FLUSH_INTERVAL_MS) {
                    commitAndEmitCanonicalOutcomes(
                        outcomes = pending.toList(),
                        persistCache = outcome.persistNames,
                        doneBlocks = doneBlocks,
                        totalBlocks = outcome.totalBlocks,
                        failedPages = failedPages,
                        writer = writer
                    )
                    pending.clear()
                    lastFlushMs = now
                }
            }
            if (pending.isNotEmpty()) {
                commitAndEmitCanonicalOutcomes(
                    outcomes = pending.toList(),
                    persistCache = outcome.persistNames,
                    doneBlocks = doneBlocks,
                    totalBlocks = outcome.totalBlocks,
                    failedPages = failedPages,
                    writer = writer
                )
            }
            return
        }

        val batches = buildNmtBatches(
            segments = todoCanonicals,
            defaultSrcLang = request.sourceLang,
            maxItemsPerBatch = if (isYandexExperimental) {
                minOf(readerCfg.nmtChapterBatchSize, NMT_YANDEX_EXP_MAX_ITEMS)
            } else {
                readerCfg.nmtChapterBatchSize
            },
            maxCharsPerBatch = when {
                isYandexExperimental -> NMT_YANDEX_EXP_MAX_URL_CHARS
                isBaidu -> NMT_BAIDU_MAX_CHARS
                else -> NMT_DEFAULT_MAX_CHARS
            },
            measureUrlEncoded = isYandexExperimental
        )

        if (isExperimental) {
            for ((idx, batch) in batches.withIndex()) {
                token.throwIfCancelled()
                if (idx > 0 && experimentalMinDelayMs > 0L) {
                    token.sleepCancellable(experimentalMinDelayMs)
                }
                val batchOutcomes = invokeNmtBatchSync(
                    translator = translator,
                    request = request,
                    batch = batch,
                    knownNames = knownNames,
                    isYandex = translator is YandexTranslator,
                    token = token
                )
                commitAndEmitCanonicalOutcomes(
                    outcomes = batchOutcomes,
                    persistCache = outcome.persistNames,
                    doneBlocks = doneBlocks,
                    totalBlocks = outcome.totalBlocks,
                    failedPages = failedPages,
                    writer = writer
                )
            }
        } else {
            val nmtConcurrency = minOf(translator.getConcurrent(), 2).coerceAtLeast(1)
            val nmtPool = Executors.newFixedThreadPool(nmtConcurrency) { r ->
                Thread(r, "chapter-nmt-batch-${THREAD_COUNTER.incrementAndGet()}").apply { isDaemon = true }
            }
            try {
                val futures = batches.map { batch ->
                    nmtPool.submit(Callable {
                        token.throwIfCancelled()
                        val batchOutcomes = invokeNmtBatchSync(
                            translator = translator,
                            request = request,
                            batch = batch,
                            knownNames = knownNames,
                            isYandex = translator is YandexTranslator,
                            token = token
                        )
                        commitAndEmitCanonicalOutcomes(
                            outcomes = batchOutcomes,
                            persistCache = outcome.persistNames,
                            doneBlocks = doneBlocks,
                            totalBlocks = outcome.totalBlocks,
                            failedPages = failedPages,
                            writer = writer
                        )
                    })
                }
                for (f in futures) {
                    try {
                        f.get()
                    } catch (ee: ExecutionException) {
                        val cause = ee.cause ?: ee
                        if (cause is LlmCancelledException) throw cause
                        throw cause
                    }
                }
            } finally {
                nmtPool.shutdownNow()
            }
        }
    }

    /**
     * Group NMT segments by source language (so [net.gtransagent.translator.base.FullBatchTranslator]
     * always sees `langItems.size == 1` and preserves glossaries) and split by both item count and character/URL budget.
     */
    internal fun buildNmtBatches(
        segments: List<ChapterCanonicalSegment>,
        defaultSrcLang: String,
        maxItemsPerBatch: Int,
        maxCharsPerBatch: Int,
        measureUrlEncoded: Boolean
    ): List<List<ChapterCanonicalSegment>> {
        if (segments.isEmpty()) return emptyList()
        val safeMaxItems = maxItemsPerBatch.coerceAtLeast(1)
        val safeMaxChars = maxCharsPerBatch.coerceAtLeast(100)

        val byLang = LinkedHashMap<String, MutableList<ChapterCanonicalSegment>>()
        for (seg in segments) {
            val lang = seg.inputLang.ifBlank { defaultSrcLang }
            byLang.getOrPut(lang) { mutableListOf() }.add(seg)
        }

        val batches = mutableListOf<List<ChapterCanonicalSegment>>()
        for ((_, langSegs) in byLang) {
            var current = mutableListOf<ChapterCanonicalSegment>()
            var usedChars = 0
            for (seg in langSegs) {
                val segCost = if (measureUrlEncoded) {
                    URLEncoder.encode(seg.text, StandardCharsets.UTF_8.name()).length + 6
                } else {
                    seg.text.length + 1
                }
                if (current.isNotEmpty() && (current.size >= safeMaxItems || usedChars + segCost > safeMaxChars)) {
                    batches.add(current)
                    current = mutableListOf()
                    usedChars = 0
                }
                current.add(seg)
                usedChars += segCost
            }
            if (current.isNotEmpty()) {
                batches.add(current)
            }
        }
        return batches
    }

    private fun invokeNmtBatchSync(
        translator: ITranslator,
        request: ChapterTranslateRequest,
        batch: List<ChapterCanonicalSegment>,
        knownNames: List<ReaderNameEntry>,
        isYandex: Boolean,
        token: ReaderCancellationToken
    ): List<CanonicalOutcome> {
        token.throwIfCancelled()
        val grpLang = batch.first().inputLang.ifBlank { request.sourceLang }
        var remainingGlossaryPairs = if (isYandex) YANDEX_MAX_GLOSSARY_PAIRS else Int.MAX_VALUE

        val langBuilder = LangItem.newBuilder().setInputLang(grpLang)
        batch.forEach { seg ->
            val ib = InputItem.newBuilder()
                .setId(seg.canonicalIndex + 1)
                .setInput(seg.text)
                .setGlossaryIgnoreCase(seg.glossaryIgnoreCase)

            val mergedGloss = if (knownNames.isNotEmpty()) {
                ReaderTextRules.buildSegmentGlossary(
                    segmentText = seg.text,
                    userGlossary = seg.userGlossary,
                    glossaryIgnoreCase = seg.glossaryIgnoreCase,
                    chapterNames = knownNames
                )
            } else {
                seg.userGlossary
            }
            val capped = if (mergedGloss.size > remainingGlossaryPairs) {
                mergedGloss.take(remainingGlossaryPairs.coerceAtLeast(0))
            } else {
                mergedGloss
            }
            remainingGlossaryPairs = (remainingGlossaryPairs - capped.size).coerceAtLeast(0)
            capped.forEach { (src, tgt) ->
                ib.addGlossaryList(Glossary.newBuilder().setSrcWords(src).setTargetWords(tgt).build())
            }
            langBuilder.addInputItemList(ib.build())
        }

        val resultsByLocalId = ConcurrentHashMap<Int, String>()
        val hasError = AtomicBoolean(false)
        val latch = CountDownLatch(1)

        try {
            translator.translate(
                requestId = "${request.requestId}-b${batch.first().canonicalIndex}",
                targetLang = request.targetLang,
                engineCode = request.engineCode,
                isAutoTrans = true,
                langItems = listOf(langBuilder.build()),
                sourceLang = grpLang,
                isSourceLanguageUserSetToAuto = request.isSourceLanguageUserSetToAuto,
                previousTranslationInputs = emptyList(),
                customPrompt = ""
            ) { _, isAllFinished, items: List<ResultItem>, status: Status? ->
                if (status != null && status.code != Status.Code.OK) {
                    hasError.set(true)
                }
                items.forEach { ri ->
                    resultsByLocalId[ri.id] = ri.result
                }
                // Wait until the translator signals final completion for the batch so SingleInputTranslator
                // does not abandon remaining in-flight items when an earlier item fails.
                if (isAllFinished) {
                    latch.countDown()
                }
            }

            while (!latch.await(200L, TimeUnit.MILLISECONDS)) {
                token.throwIfCancelled()
            }
        } catch (e: LlmCancelledException) {
            throw e
        } catch (e: Exception) {
            logger.warn("NMT batch {}..{} threw exception: {}", batch.first().sid, batch.last().sid, e.message?.take(160))
            return batch.map { CanonicalOutcome(it, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED) }
        }

        return batch.map { seg ->
            val localId = seg.canonicalIndex + 1
            val translated = resultsByLocalId[localId]?.trim()
            if (translated.isNullOrEmpty() && hasError.get()) {
                CanonicalOutcome(seg, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED)
            } else if (translated.isNullOrEmpty()) {
                CanonicalOutcome(seg, "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED)
            } else {
                CanonicalOutcome(seg, translated, ChapterSegmentStatus.CHAPTER_SEGMENT_OK)
            }
        }
    }

    /**
     * Cancel all active chapter tasks and shut down chapter executors cleanly on server exit.
     */
    fun shutdown() {
        activeTasks.values.forEach { runCatching { it.cancel() } }
        activeTasks.clear()
        synchronized(slotLock) {
            slotWaitQueue.clear()
            slotLock.notifyAll()
        }
        heartbeatScheduler.shutdownNow()
        chapterExecutor.shutdownNow()
    }
}
