package net.gtransagent.reader

import com.google.gson.Gson
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.ClientCallStreamObserver
import io.grpc.stub.ClientResponseObserver
import net.gtransagent.AgentFactory
import net.gtransagent.GTransAgentGrpc
import net.gtransagent.core.PayloadDecryptionException
import net.gtransagent.core.PayloadParseException
import net.gtransagent.core.PublicConfig
import net.gtransagent.core.SecurityKeyAccessor
import net.gtransagent.core.TransDataConverter
import net.gtransagent.grpc.AgentInfoRequest
import net.gtransagent.grpc.ChapterBlockItem
import net.gtransagent.grpc.ChapterPageItem
import net.gtransagent.grpc.ChapterPhase
import net.gtransagent.grpc.ChapterRejectReason
import net.gtransagent.grpc.ChapterResultBatch
import net.gtransagent.grpc.ChapterResultItem
import net.gtransagent.grpc.ChapterSegmentStatus
import net.gtransagent.grpc.ChapterTranslatePayload
import net.gtransagent.grpc.ChapterTranslateRequest
import net.gtransagent.grpc.ChapterTranslateResponse
import net.gtransagent.grpc.GTransAgentServiceGrpc
import net.gtransagent.grpc.Glossary
import net.gtransagent.grpc.InputItem
import net.gtransagent.grpc.LangItem
import net.gtransagent.grpc.ReaderChapterScope
import net.gtransagent.grpc.SegmentPosition
import net.gtransagent.grpc.SegmentSource
import net.gtransagent.grpc.TranslateRequest
import net.gtransagent.internal.InternalConfig
import net.gtransagent.internal.LangCodes
import net.gtransagent.translator.DeepLTranslator
import net.gtransagent.translator.OllamaTranslator
import net.gtransagent.translator.OpenAITranslator
import net.gtransagent.translator.base.ITranslator
import net.gtransagent.translator.experimental.GoogleExperimentalTranslator
import net.gtransagent.translator.experimental.YandexExperimentalTranslator
import net.gtransagent.translator.support.LlmTranslationSupport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive deterministic unit and in-process gRPC integration tests for Stage 1, Stage 2, and Stage 3
 * of Reader "Browse & Translate" and "Translate Before Reading".
 */
class ReaderAndChapterUnitTest {

    private val gson = Gson()
    private lateinit var httpServer: HttpServer
    private var baseUrl: String = ""

    private val capturedBodies = CopyOnWriteArrayList<String>()
    private val capturedUris = CopyOnWriteArrayList<String>()

    private var grpcServer: Server? = null
    private var grpcChannel: ManagedChannel? = null
    private val activeTranslators = mutableListOf<ITranslator>()

    @BeforeEach
    fun setUp() {
        SecurityKeyAccessor.checkAndCreateSecurityKey()
        LlmTranslationSupport.resetCapabilityCacheForTest()
        ReaderMemoryStore.shared.clear()
        capturedBodies.clear()
        capturedUris.clear()

        httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.executor = java.util.concurrent.Executors.newCachedThreadPool()
        httpServer.start()
        baseUrl = "http://127.0.0.1:${httpServer.address.port}"

        AgentFactory.internalConfig = InternalConfig().apply {
            agentVersionNumber = 22L
            agentVersionName = "1.12"
        }
        AgentFactory.publicConfig = PublicConfig().apply {
            port = 6028
            enablesTranslators = emptyList()
            translatorDefines = emptyList()
            reader = PublicConfig.ReaderConfig()
        }
    }

    @AfterEach
    fun tearDown() {
        grpcChannel?.shutdownNow()
        grpcServer?.shutdownNow()
        httpServer.stop(0)
        activeTranslators.forEach { runCatching { it.destroy() } }
        activeTranslators.clear()
        ReaderMemoryStore.shared.clear()
        LlmTranslationSupport.resetCapabilityCacheForTest()
    }

    private fun registerHttpHandler(path: String, handler: (HttpExchange, String) -> Pair<Int, String>) {
        httpServer.createContext(path) { exchange ->
            val body = String(exchange.requestBody.readBytes(), StandardCharsets.UTF_8)
            capturedBodies.add(body)
            capturedUris.add(exchange.requestURI.toString())
            val (code, resp) = handler(exchange, body)
            val bytes = resp.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            try {
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } catch (_: Exception) {
                // Client may actively cancel in-flight socket
            }
        }
    }

    private fun startInProcessGrpc(
        translators: Map<String, ITranslator>,
        coordinator: ChapterTransCoordinator? = null
    ): GTransAgentServiceGrpc.GTransAgentServiceBlockingStub {
        val store = ReaderMemoryStore.shared
        val liveCoord = ReaderLiveCoordinator(store)
        val chapCoord = coordinator ?: ChapterTransCoordinator(
            memoryStore = store,
            translatorLookup = { code -> translators[code] },
            readerConfigProvider = { AgentFactory.publicConfig.effectiveReaderConfig() },
            queueTimeoutMs = 400L,
            heartbeatIntervalMs = 150L,
            netRetryBackoffMs = 50L,
            experimentalMinDelayMs = 20L,
            experimentalMaxDelayMs = 30L
        )
        val serverName = InProcessServerBuilder.generateName()
        grpcServer = InProcessServerBuilder.forName(serverName)
            .directExecutor()
            .addService(
                GTransAgentGrpc(
                    liveCoordinator = liveCoord,
                    chapterCoordinator = chapCoord,
                    translatorLookup = { code -> translators[code] },
                    allEnginesProvider = {
                        translators.values.distinct().flatMap { it.getSupportedEngines() }
                    }
                )
            )
            .build()
            .start()
        grpcChannel = InProcessChannelBuilder.forName(serverName)
            .directExecutor()
            .build()
        return GTransAgentServiceGrpc.newBlockingStub(grpcChannel)
    }

    // ==================== Stage 1 Tests ====================

    @Test
    fun `TransDataConverter encrypts and decrypts Reader messages and separates decrypt vs parse errors`() {
        val scope = ReaderChapterScope.newBuilder()
            .setSiteHost("www.bomtoon.com")
            .setChapterId("/viewer/ep12")
            .setTitle("Solo Leveling Ep 12")
            .setOrderSession(1700000001L)
            .build()

        val encScope = TransDataConverter.encryptReaderScope(scope)
        val decScope = TransDataConverter.decryptReaderScope(encScope)
        assertEquals(scope, decScope)

        val payload = ChapterTranslatePayload.newBuilder()
            .setScope(scope)
            .setCustomPrompt("Keep honorifics")
            .addPages(
                ChapterPageItem.newBuilder()
                    .setIndex(0)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(101).setText("Hello Tobias").build())
                    .build()
            )
            .build()
        val encPayload = TransDataConverter.encryptChapterPayload(payload)
        assertEquals(payload, TransDataConverter.decryptChapterPayload(encPayload))

        val batch = ChapterResultBatch.newBuilder()
            .addItems(
                ChapterResultItem.newBuilder()
                    .setItemId(101)
                    .setTargetString("你好托比亚斯")
                    .setStatus(ChapterSegmentStatus.CHAPTER_SEGMENT_OK)
                    .build()
            )
            .build()
        assertEquals(batch, TransDataConverter.decryptChapterResultBatch(TransDataConverter.encryptChapterResultBatch(batch)))

        // Corrupted ciphertext triggers PayloadDecryptionException (-> PERMISSION_DENIED)
        assertThrows(PayloadDecryptionException::class.java) {
            TransDataConverter.decryptChapterPayload("not-valid-base64-ciphertext!!")
        }

        // Validly encrypted non-protobuf bytes trigger PayloadParseException (-> INVALID_ARGUMENT)
        val invalidProtoCipher = TransDataConverter.encryptData(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F))
        assertThrows(PayloadParseException::class.java) {
            TransDataConverter.decryptChapterPayload(invalidProtoCipher)
        }
    }

    @Test
    fun `PublicConfig handles omitted or null SnakeYAML reader section and clamps out-of-range values`() {
        val yaml = Yaml()

        // 1. Legacy config.yaml without reader section
        val legacyCfg = yaml.loadAs(
            """
            port: 6028
            enablesTranslators: []
            translatorDefines: []
            """.trimIndent(),
            PublicConfig::class.java
        )
        assertNull(legacyCfg.reader)
        val eff1 = legacyCfg.effectiveReaderConfig()
        assertTrue(eff1.liveEnhanceEnabled)
        assertTrue(eff1.chapterTransEnabled)
        assertEquals(120, eff1.liveContextTokens)
        assertEquals(30, eff1.llmChapterBatchSize)

        // 2. Empty `reader:` key where SnakeYAML injects null
        val emptyReaderCfg = yaml.loadAs(
            """
            port: 6028
            enablesTranslators: []
            translatorDefines: []
            reader:
            """.trimIndent(),
            PublicConfig::class.java
        )
        assertNotNull(emptyReaderCfg.effectiveReaderConfig())

        // 3. Out-of-range negative/huge values clamped safely
        val badReaderCfg = yaml.loadAs(
            """
            port: 6028
            enablesTranslators: []
            translatorDefines: []
            reader:
              maxConcurrentChapters: 0
              llmChapterBatchSize: -5
              llmChapterPartTokens: 10
              nmtChapterBatchSize: 9999
              liveContextTokens: -100
            """.trimIndent(),
            PublicConfig::class.java
        )
        val clamped = badReaderCfg.effectiveReaderConfig()
        assertEquals(1, clamped.maxConcurrentChapters)
        assertEquals(1, clamped.llmChapterBatchSize)
        assertEquals(1000, clamped.llmChapterPartTokens)
        assertEquals(100, clamped.nmtChapterBatchSize)
        assertEquals(0, clamped.liveContextTokens)
    }

    @Test
    fun `LangCodes normalizes Simplified and Traditional Chinese variants, regional codes, and empty strings`() {
        assertEquals("Simplified Chinese", LangCodes.langCodeToName("zh_Hans"))
        assertEquals("Simplified Chinese", LangCodes.langCodeToName("zh-hans"))
        assertEquals("Simplified Chinese", LangCodes.langCodeToName("zh_CN"))
        assertEquals("Simplified Chinese", LangCodes.langCodeToName("zh-SG"))

        assertEquals("Traditional Chinese", LangCodes.langCodeToName("zh_Hant"))
        assertEquals("Traditional Chinese", LangCodes.langCodeToName("zh-TW"))
        assertEquals("Traditional Chinese", LangCodes.langCodeToName("zh_HK"))
        assertEquals("Traditional Chinese", LangCodes.langCodeToName("zh-MO"))

        assertEquals("Korean", LangCodes.langCodeToName("ko-KR"))
        assertEquals("Japanese", LangCodes.langCodeToName("ja_JP"))
        assertEquals("Indonesian", LangCodes.langCodeToName("in-ID"))
        assertEquals("Hebrew", LangCodes.langCodeToName("iw"))
        assertEquals("Tagalog", LangCodes.langCodeToName("fil"))
        assertEquals("Tagalog", LangCodes.langCodeToName("fil-PH"))

        assertEquals("zh-Hans", LangCodes.normalizeLangKey("zh_CN"))
        assertEquals("zh-Hant", LangCodes.normalizeLangKey("zh_HK"))
        assertEquals("zh", LangCodes.normalizeBaseLang("zh_HK"))
        assertEquals("", LangCodes.langNameUppercase(""))
    }

    @Test
    fun `ReaderTextRules validates reported names, expands chapter short forms, and matches ALL-CAPS and Kana names`() {
        // 1. Inline reported name validation: accepts ALL-CAPS bubble PLUTO -> 普鲁托, rejects countries, single chars, lowercase, missing in output
        val sourceAndTrans = listOf(
            "HEY PLUTO, ARE YOU READY?" to "嘿，普鲁托，你准备好了吗？",
            "Welcome to America!" to "欢迎来到美国！"
        )
        val accepted = ReaderTextRules.checkReportedNames(
            reported = listOf(
                ReportedNamePair("Pluto", "普鲁托"),
                ReportedNamePair("America", "美国"),
                ReportedNamePair("a", "阿"),
                ReportedNamePair("ready", "准备"),
                ReportedNamePair("Ghost", "幽灵")
            ),
            sourceAndTranslations = sourceAndTrans,
            userGlossarySourcesLower = emptySet(),
            knownNameFormsLower = emptySet()
        )
        assertEquals(1, accepted.size)
        assertEquals("Pluto", accepted.single().stem)
        assertTrue(accepted.single().surfaces.contains("PLUTO"))
        assertEquals("普鲁托", accepted.single().target)

        // 2. Whole-chapter name extraction: bare JSON array normalization + short-form derivation (Kanji & English) + Korean batchim key
        val rawNames = ReaderTextRules.parseChapterNamesJson(
            """
            [
              {"stem": "鶴岡唯穂", "surfaces": ["鶴岡唯穂", "唯穂"], "gender": "female", "target": "鹤冈唯穗"},
              {"stem": "Mara Quinn", "surfaces": ["Mara Quinn", "Mara"], "gender": "female", "target": "玛拉·奎因"},
              {"stem": "별이", "surfaces": ["별이는"], "gender": "female", "target": "小星"}
            ]
            """.trimIndent()
        )
        assertEquals(3, rawNames.size)
        val chapterExpanded = ReaderTextRules.validateAndExpandChapterNames(
            rawItems = rawNames,
            segmentTexts = listOf("鶴岡唯穂が来た。唯穂！", "Mara Quinn smiled. Mara waved.", "별이는 웃었다. 별이!"),
            srcLang = "ja",
            targetLang = "zh_Hans"
        )
        val byStem = chapterExpanded.associateBy { it.stem }
        assertEquals("鹤冈唯穗", byStem["鶴岡唯穂"]?.target)
        assertEquals("唯穗", byStem["唯穂"]?.target)
        assertEquals("玛拉", byStem["Mara"]?.target)

        assertEquals("별", ReaderTextRules.normalizeNameKey("별이", "ko"))
        assertEquals("지우", ReaderTextRules.normalizeNameKey("지우", "ko"))

        // 3. Per-segment matching: longest-first masking, word boundary, ALL-CAPS surface, Hiragana <-> Katakana folding
        val entries = listOf(
            ReaderNameEntry(key = "林晓雨", stem = "林晓雨", target = "Lin Xiaoyu"),
            ReaderNameEntry(key = "晓雨", stem = "晓雨", target = "Xiaoyu"),
            ReaderNameEntry(key = "ann", stem = "Ann", target = "安"),
            ReaderNameEntry(key = "elize", stem = "Elize", target = "伊莉丝"),
            ReaderNameEntry(key = "ヒロ", stem = "ヒロ", target = "希罗")
        )
        // "林晓雨" masks "晓雨" so short name is not double-injected
        val m1 = ReaderTextRules.matchNamesInText("林晓雨笑了", entries)
        assertEquals(listOf("林晓雨"), m1.map { it.entry.stem })

        // "Ann" does NOT match "Anna", DOES match "Ann-sama"
        assertTrue(ReaderTextRules.matchNamesInText("Anna went home", entries).isEmpty())
        assertEquals(1, ReaderTextRules.matchNamesInText("Ann-sama went home", entries).size)

        // ALL-CAPS bubble injects actual surface "ELIZE"
        val allCapsGloss = ReaderTextRules.buildSegmentGlossary("QUEEN ELIZE'S ORDER!", emptyList(), false, entries)
        assertEquals(listOf("ELIZE" to "伊莉丝"), allCapsGloss)

        // Katakana ヒロ matches Hiragana ひろくん, rejects adjective ひろい and another name まひろ
        assertEquals(1, ReaderTextRules.matchNamesInText("ひろくん、待って！", entries).size)
        assertTrue(ReaderTextRules.matchNamesInText("この部屋はひろいね", entries).isEmpty())
        assertTrue(ReaderTextRules.matchNamesInText("まひろが来た", entries).isEmpty())
    }

    @Test
    fun `ReaderMemoryStore isolates orderSession refreshes while sharing target-lang nameTables across auto sourceLang`() {
        var now = 1_000_000L
        val store = ReaderMemoryStore(maxChapters = 2, maxCachedSegments = 3, ttlMs = 60_000L, clock = { now })
        val ck = ReaderMemoryStore.computeChapterKey("WWW.BOMTOON.COM", "/ep1")!!
        assertNull(ReaderMemoryStore.computeChapterKey("", "/ep1"))

        // Batch 1 (session 100): records lines 1.0 and 2.0
        val snap1 = store.prepareLiveBatch(
            chapterKey = ck,
            incomingOrderSession = 100L,
            targetLang = "zh_CN",
            segments = listOf(
                PositionedSourceSegment(1.0, 0, "Tobias opened the door.", "en"),
                PositionedSourceSegment(2.0, 0, "He looked around the hall.", "en"),
                PositionedSourceSegment(0.0, 0, "Unpositioned UI button text", "en")
            ),
            maxContextTokens = 120
        )
        assertTrue(snap1.precedingContext.isEmpty())
        store.putChapterNamesIfAbsent(ck, "zh-Hans", listOf(ReaderNameEntry("tobias", "Tobias", target = "托比亚斯")))

        // Batch 2 (same session 100, target "zh_Hans" matches "zh_CN"): gets preceding lines strictly < 3.0 AND known name
        val snap2 = store.prepareLiveBatch(
            chapterKey = ck,
            incomingOrderSession = 100L,
            targetLang = "zh_Hans",
            segments = listOf(PositionedSourceSegment(3.0, 0, "Tobias spoke quietly.", "en")),
            maxContextTokens = 120
        )
        assertEquals(1, snap2.knownNames.size)
        assertEquals("托比亚斯", snap2.knownNames.single().target)
        assertEquals(listOf("Tobias opened the door.", "He looked around the hall."), snap2.precedingContext)

        // Retrying order 1.0 does NOT include order 1.0 or 2.0 in its preceding context (strict headMap(1.0, false))
        val retrySnap = store.prepareLiveBatch(
            chapterKey = ck,
            incomingOrderSession = 100L,
            targetLang = "zh_Hans",
            segments = listOf(PositionedSourceSegment(1.0, 0, "Tobias opened the door.", "en")),
            maxContextTokens = 120
        )
        assertTrue(retrySnap.precedingContext.isEmpty())

        // Stale tab (session 90 < 100): gets knownNames, empty precedingContext, does not overwrite buffer
        val staleSnap = store.prepareLiveBatch(
            chapterKey = ck,
            incomingOrderSession = 90L,
            targetLang = "zh_Hans",
            segments = listOf(PositionedSourceSegment(4.0, 0, "Stale line from old tab", "en")),
            maxContextTokens = 120
        )
        assertTrue(staleSnap.isStaleSession)
        assertEquals(1, staleSnap.knownNames.size)
        assertTrue(staleSnap.precedingContext.isEmpty())

        // Refreshed page (session 200 > 100): clears old sourceBuffer, preserves established character names!
        val refreshSnap = store.prepareLiveBatch(
            chapterKey = ck,
            incomingOrderSession = 200L,
            targetLang = "zh_Hans",
            segments = listOf(PositionedSourceSegment(5.0, 0, "Freshly numbered paragraph.", "en")),
            maxContextTokens = 120
        )
        assertFalse(refreshSnap.isStaleSession)
        assertEquals(1, refreshSnap.knownNames.size)
        assertTrue(refreshSnap.precedingContext.isEmpty())

        // First-write-wins: attempting to overwrite Tobias -> 托拜厄斯 keeps 托比亚斯
        store.putChapterNamesIfAbsent(ck, "zh_Hans", listOf(ReaderNameEntry("tobias", "Tobias", target = "托拜厄斯")))
        assertEquals("托比亚斯", store.getChapterNames(ck, "zh-CN").single().target)

        // Segment cache stores OK & SKIPPED, ignores FAILED & DEGRADED, and expires after TTL
        store.putCachedSegment("k-ok", "src", "tgt", ChapterSegmentStatus.CHAPTER_SEGMENT_OK)
        store.putCachedSegment("k-fail", "src", "", ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED)
        store.putCachedSegment("k-deg", "src", "deg", ChapterSegmentStatus.CHAPTER_SEGMENT_DEGRADED)
        assertNotNull(store.getCachedSegment("k-ok"))
        assertNull(store.getCachedSegment("k-fail"))
        assertNull(store.getCachedSegment("k-deg"))

        now += 61_000L
        assertNull(store.getCachedSegment("k-ok"))
    }

    // ==================== Stage 2 & Stage 3 End-to-End gRPC Tests ====================

    @Test
    fun `Browse and Translate learns character names inline, strips OCR prompt on web text, and falls back on split misalignment`() {
        val callSeq = AtomicInteger(0)
        registerHttpHandler("/v1/chat/completions") { _, body ->
            when (callSeq.incrementAndGet()) {
                1 -> {
                    // Batch 1: reports Tobias -> 托比亚斯 inline
                    200 to """
                        {
                          "choices": [{
                            "finish_reason": "stop",
                            "message": {
                              "role": "assistant",
                              "content": "{\"translations\":[{\"id\":1,\"text\":\"托比亚斯走进了房间。\"},{\"id\":2,\"text\":\"他看着窗外。\"}],\"names\":[{\"src\":\"Tobias\",\"target\":\"托比亚斯\"}]}"
                            }
                          }]
                        }
                    """.trimIndent()
                }
                2 -> {
                    // Batch 2 attempt 1 (TRANSLATIONS_WITH_NAMES): deliberately simulate Mistral-style split (2 outputs for 1 input!)
                    assertTrue(body.contains("TRANSLATIONS_WITH_NAMES", ignoreCase = true) || body.contains("translations_with_names_response"))
                    200 to """
                        {
                          "choices": [{
                            "finish_reason": "stop",
                            "message": {
                              "role": "assistant",
                              "content": "{\"translations\":[{\"id\":1,\"text\":\"拆段一\"},{\"id\":2,\"text\":\"拆段二\"}],\"names\":[]}"
                            }
                          }]
                        }
                    """.trimIndent()
                }
                else -> {
                    // Batch 2 attempt 2: automatic fallback to plain TRANSLATIONS succeeds cleanly
                    200 to """
                        {
                          "choices": [{
                            "finish_reason": "stop",
                            "message": {
                              "role": "assistant",
                              "content": "{\"translations\":[{\"id\":1,\"text\":\"托比亚斯微微一笑。\"}]}"
                            }
                          }]
                        }
                    """.trimIndent()
                }
            }
        }

        val openAi = OpenAITranslator().also { activeTranslators.add(it) }
        val cfg = LinkedHashMap<String, Any?>(AgentFactory.loadTranslatorConfigMap(OpenAITranslator.NAME) as Map<String, Any?>)
        cfg["apiKey"] = "sk-test-12345"
        cfg["url"] = "$baseUrl/v1/chat/completions"
        assertTrue(openAi.init(cfg))

        val stub = startInProcessGrpc(mapOf("gpt-4o-mini" to openAi))

        // Verify agentInfo exposes new capability bits when we register via publicConfig
        val info = stub.agentInfo(
            AgentInfoRequest.newBuilder()
                .setClientVersion(1)
                .setPlaintext("ping")
                .setCiphertext(TransDataConverter.encryptData("ping".toByteArray(Charsets.UTF_8)))
                .build()
        )
        assertTrue(info.keyVerificationResult)
        assertTrue(info.supportsReaderEnhancement)
        assertTrue(info.supportsChapterTrans)

        val scope = ReaderChapterScope.newBuilder()
            .setSiteHost("novel.example.com")
            .setChapterId("/book/42/ch-1")
            .setTitle("The Tower\n{Vol. 1}")
            .setOrderSession(500L)
            .build()
        val encScope = TransDataConverter.encryptReaderScope(scope)

        // Batch 1: Multi-LangItem with out-of-order positions (order 2.0 in LangItem 1, order 1.0 in LangItem 2)
        val batch1LangItems = listOf(
            LangItem.newBuilder()
                .setInputLang("en")
                .addInputItemList(
                    InputItem.newBuilder()
                        .setId(20)
                        .setInput("He looked out the window.")
                        .setPosition(SegmentPosition.newBuilder().setSource(SegmentSource.SEGMENT_TEXT).setOrder(2.0).setSub(0))
                        .build()
                ).build(),
            LangItem.newBuilder()
                .setInputLang("en")
                .addInputItemList(
                    InputItem.newBuilder()
                        .setId(10)
                        .setInput("Tobias walked into the room.")
                        .setPosition(SegmentPosition.newBuilder().setSource(SegmentSource.SEGMENT_TEXT).setOrder(1.0).setSub(0))
                        .build()
                ).build()
        )

        val resp1 = stub.translate(
            TranslateRequest.newBuilder()
                .setRequestId("live-1")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_CN")
                .addAllInputDataList(TransDataConverter.encryptData(batch1LangItems))
                .addPreviousTranslationInputs(TransDataConverter.encryptData("STALE SCREENSHOT CONTEXT".toByteArray()))
                .setEncryptedReaderScope(encScope)
                .build()
        ).asSequence().toList()

        val results1 = resp1.flatMap { TransDataConverter.decryptResultData(it.outputDataListList) }.associate { it.id to it.result }
        assertEquals("托比亚斯走进了房间。", results1[10])
        assertEquals("他看着窗外。", results1[20])

        // Verify web-text prompt stripped "Fix OCR errors", sanitized title braces, and ignored screenshot previousTranslationInputs
        val firstReqPayload = capturedBodies[0]
        assertFalse(firstReqPayload.contains("Fix OCR errors"), "Web text prompt must not instruct OCR error fixing")
        assertFalse(firstReqPayload.contains("STALE SCREENSHOT CONTEXT"), "Reader request must ignore outer screenshot context")
        assertTrue(firstReqPayload.contains("The Tower (Vol. 1)"))
        assertTrue(firstReqPayload.contains("Simplified Chinese"))

        // Batch 2 (order 3.0): automatically injects learned glossary {"Tobias":"托比亚斯"} and preceding lines in user message,
        // and recovers from split misalignment on attempt 1 via fallback retry!
        val batch2LangItems = listOf(
            LangItem.newBuilder()
                .setInputLang("en")
                .addInputItemList(
                    InputItem.newBuilder()
                        .setId(30)
                        .setInput("Tobias smiled faintly.")
                        .setPosition(SegmentPosition.newBuilder().setSource(SegmentSource.SEGMENT_TEXT).setOrder(3.0).setSub(0))
                        .build()
                ).build()
        )
        val resp2 = stub.translate(
            TranslateRequest.newBuilder()
                .setRequestId("live-2")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_CN")
                .addAllInputDataList(TransDataConverter.encryptData(batch2LangItems))
                .setEncryptedReaderScope(encScope)
                .build()
        ).asSequence().toList()

        val results2 = resp2.flatMap { TransDataConverter.decryptResultData(it.outputDataListList) }.associate { it.id to it.result }
        assertEquals("托比亚斯微微一笑。", results2[30])
        assertEquals(3, capturedBodies.size, "Expected fallback retry without inline names on split misalignment")
        val secondReqMap = gson.fromJson(capturedBodies[1], Map::class.java)
        @Suppress("UNCHECKED_CAST")
        val secondReqMessages = secondReqMap["messages"] as List<Map<*, *>>
        val secondUserContent = secondReqMessages.last { it["role"] == "user" }["content"].toString()
        assertTrue(secondUserContent.contains("\"Tobias\":\"托比亚斯\""), "Expected learned character name to be injected in batch 2")
        assertTrue(secondUserContent.contains("Tobias walked into the room."), "Expected preceding chapter text in user prompt")
    }

    @Test
    fun `Whole-chapter Strategy A handles name extraction, CONTENT_FILTERED binary split, NeighborCheck holdback, dedup fan-out, and cache hits`() {
        registerHttpHandler("/v1/chat/completions") { _, body ->
            when {
                // 1. Name extraction call
                body.contains("chapter_names_response") || body.contains("Extract personal and character names") -> {
                    200 to """
                        {
                          "choices": [{
                            "finish_reason": "stop",
                            "message": {
                              "role": "assistant",
                              "content": "[{\"stem\":\"Elize\",\"surfaces\":[\"ELIZE\"],\"gender\":\"female\",\"target\":\"伊莉丝\"}]"
                            }
                          }]
                        }
                    """.trimIndent()
                }
                // 2. Simulate CONTENT_FILTERED whenever the forbidden token "FORBIDDEN_BUBBLE" is present
                body.contains("Start:") && body.substringAfter("Start:").contains("FORBIDDEN_BUBBLE") -> {
                    400 to """{"error":{"code":"content_policy_violation","message":"Blocked due to inappropriate content"}}"""
                }
                // 3. Normal translation response (including suspect short bubble "ス" copying neighbor output!)
                else -> {
                    val startArrayJson = body.substringAfter("Start:\\n").substringBefore("\"}").let { _ ->
                        // Parse the actual user content from the Chat Completions JSON request
                        val reqMap = gson.fromJson(body, Map::class.java)
                        val msgs = reqMap["messages"] as List<Map<*, *>>
                        val userText = msgs.last { it["role"] == "user" }["content"].toString()
                        userText.substringAfter("Start:\n").trim()
                    }
                    @Suppress("UNCHECKED_CAST")
                    val items = gson.fromJson(startArrayJson, List::class.java) as List<Map<String, Any>>
                    val outItems = items.map { item ->
                        val id = (item["id"] as Number).toInt()
                        val src = item["text"].toString()
                        val translated = when (src) {
                            "QUEEN ELIZE ARRIVED!" -> "伊莉丝女王驾到！"
                            "ス" -> "伊莉丝女王驾到！" // Short noise bubble plagiarizing adjacent bubble!
                            "Watch out!" -> "小心！"
                            else -> "译:$src"
                        }
                        mapOf("id" to id, "text" to translated)
                    }
                    val respContent = gson.toJson(mapOf("translations" to outItems))
                    val wrapped = mapOf(
                        "choices" to listOf(
                            mapOf(
                                "finish_reason" to "stop",
                                "message" to mapOf("role" to "assistant", "content" to respContent)
                            )
                        )
                    )
                    200 to gson.toJson(wrapped)
                }
            }
        }

        val openAi = OpenAITranslator().also { activeTranslators.add(it) }
        val cfg = LinkedHashMap<String, Any?>(AgentFactory.loadTranslatorConfigMap(OpenAITranslator.NAME) as Map<String, Any?>)
        cfg["apiKey"] = "sk-test-chapter"
        cfg["url"] = "$baseUrl/v1/chat/completions"
        assertTrue(openAi.init(cfg))

        val stub = startInProcessGrpc(mapOf("gpt-4o-mini" to openAi))

        val scope = ReaderChapterScope.newBuilder()
            .setSiteHost("comic.example.com")
            .setChapterId("/series/9/ep-1")
            .setTitle("Queen Elize")
            .build()

        // 3 pages:
        // Page 0: block 1 ("..."), block 2 ("QUEEN ELIZE ARRIVED!"), block 3 ("ス" -> suspect neighbor copy!)
        // Page 1: block 4 ("FORBIDDEN_BUBBLE" -> fails), block 5 ("Watch out!" -> succeeds via binary split)
        // Page 2: block 6 ("FORBIDDEN_BUBBLE" -> duplicate of block 4, must fan out page 2 into failedPages!),
        //         block 7 ("Watch out!" -> duplicate of block 5, must fan out translation!)
        val payload = ChapterTranslatePayload.newBuilder()
            .setScope(scope)
            .addPages(
                ChapterPageItem.newBuilder().setIndex(0)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(1).setText("...").build())
                    .addBlocks(ChapterBlockItem.newBuilder().setId(2).setText("QUEEN ELIZE ARRIVED!").build())
                    .addBlocks(ChapterBlockItem.newBuilder().setId(3).setText("ス").build())
                    .build()
            )
            .addPages(
                ChapterPageItem.newBuilder().setIndex(1)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(4).setText("FORBIDDEN_BUBBLE").build())
                    .addBlocks(ChapterBlockItem.newBuilder().setId(5).setText("Watch out!").build())
                    .build()
            )
            .addPages(
                ChapterPageItem.newBuilder().setIndex(2)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(6).setText("FORBIDDEN_BUBBLE").build())
                    .addBlocks(ChapterBlockItem.newBuilder().setId(7).setText("Watch out!").build())
                    .build()
            )
            .build()

        val responses = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("chap-a-1")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(TransDataConverter.encryptChapterPayload(payload))
                .build()
        ).asSequence().toList()

        val phases = responses.filter { it.hasProgress() }.map { it.progress.phase }.distinct()
        assertTrue(phases.contains(ChapterPhase.CHAPTER_PHASE_ANALYZING))
        assertTrue(phases.contains(ChapterPhase.CHAPTER_PHASE_TRANSLATING))

        val resultMap = responses
            .filter { it.hasEncryptedResults() }
            .flatMap { TransDataConverter.decryptChapterResultBatch(it.encryptedResults).itemsList }
            .associateBy { it.itemId }

        assertEquals(7, resultMap.size)
        // Block 1: pure symbols -> SKIPPED immediately
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_SKIPPED, resultMap[1]!!.status)
        assertEquals("...", resultMap[1]!!.targetString)
        // Block 2: normal OK
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_OK, resultMap[2]!!.status)
        assertEquals("伊莉丝女王驾到！", resultMap[2]!!.targetString)
        // Block 3: short bubble "ス" plagiarized neighbor -> caught by Part-end NeighborCheck and rewritten to SKIPPED!
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_SKIPPED, resultMap[3]!!.status)
        assertEquals("ス", resultMap[3]!!.targetString)
        // Block 4 & duplicate Block 6: isolated via CONTENT_FILTERED binary split -> FAILED
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED, resultMap[4]!!.status)
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED, resultMap[6]!!.status)
        // Block 5 & duplicate Block 7: rescued via binary split -> OK!
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_OK, resultMap[5]!!.status)
        assertEquals("小心！", resultMap[5]!!.targetString)
        assertEquals("小心！", resultMap[7]!!.targetString)

        // Failed pages MUST include BOTH Page 1 (block 4) and Page 2 (duplicate block 6)!
        val finished = responses.single { it.hasFinished() }.finished
        assertEquals(listOf(1, 2), finished.failedPagesList)

        // Shared nameTable check: Browse & Translate on the same chapter immediately knows "Elize -> 伊莉丝"!
        assertEquals("伊莉丝", ReaderMemoryStore.shared.getChapterNames(
            ReaderMemoryStore.computeChapterKey("comic.example.com", "/series/9/ep-1")!!,
            "zh-CN"
        ).single().target)

        // Second run with only succeeded pages (Page 0): hits ChapterSegmentCache 100% with zero new HTTP requests!
        val beforeCalls = capturedBodies.size
        val cachedPayload = ChapterTranslatePayload.newBuilder()
            .setScope(scope)
            .addPages(payload.getPages(0))
            .build()
        val cachedResponses = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("chap-a-cached")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(TransDataConverter.encryptChapterPayload(cachedPayload))
                .build()
        ).asSequence().toList()
        assertEquals(beforeCalls, capturedBodies.size, "Expected 100% segment cache hit without extra LLM calls")
        assertTrue(cachedResponses.single { it.hasFinished() }.finished.failedPagesList.isEmpty())
    }

    @Test
    fun `Whole-chapter Strategy B (Ollama) extracts head names with json format, isolates sliding window in user message, and strips think blocks`() {
        registerHttpHandler("/api/chat") { _, body ->
            val map = gson.fromJson(body, Map::class.java)
            val isJsonExtract = map["format"] == "json"
            val respText = if (isJsonExtract) {
                "<think>analyzing names...</think>{\"names\":[{\"stem\":\"Kaito\",\"surfaces\":[\"Kaito\"],\"gender\":\"male\",\"target\":\"海斗\"}]}"
            } else {
                val msgs = map["messages"] as List<Map<*, *>>
                val sys = msgs[0]["content"].toString()
                val usr = msgs[1]["content"].toString()
                assertFalse(sys.contains("Previous:"), "Untrusted neighbor context must not be placed in system prompt")
                assertTrue(usr.contains("Translate to Simplified Chinese:"))
                "<think>translating...</think>海斗你好！"
            }
            200 to gson.toJson(mapOf("message" to mapOf("role" to "assistant", "content" to respText), "done" to true))
        }

        val ollama = OllamaTranslator().also { activeTranslators.add(it) }
        assertTrue(
            ollama.init(
                mapOf(
                    "url" to "$baseUrl/api/chat",
                    "concurrent" to 2,
                    "enableContext" to true,
                    "enableThinking" to false,
                    "engineMapping" to mapOf("qwen3-4b" to mapOf("name" to "Qwen 3 4B", "model" to "qwen3:4b"))
                )
            )
        )

        val stub = startInProcessGrpc(mapOf("qwen3-4b" to ollama))
        val payload = ChapterTranslatePayload.newBuilder()
            .setScope(ReaderChapterScope.newBuilder().setSiteHost("manga.local").setChapterId("/ch1"))
            .addPages(
                ChapterPageItem.newBuilder().setIndex(0)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(1).setText("Hello Kaito!").build())
                    .build()
            )
            .addPages(
                ChapterPageItem.newBuilder().setIndex(1)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(2).setText("Kaito, wait up!").build())
                    .build()
            )
            .build()

        val responses = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("chap-ollama-1")
                .setEngineCode("qwen3-4b")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(TransDataConverter.encryptChapterPayload(payload))
                .build()
        ).asSequence().toList()

        val items = responses.filter { it.hasEncryptedResults() }
            .flatMap { TransDataConverter.decryptChapterResultBatch(it.encryptedResults).itemsList }
            .associateBy { it.itemId }
        assertEquals("海斗你好！", items[1]!!.targetString)
        assertEquals("海斗你好！", items[2]!!.targetString)
        // Verify cross-page neighbor window and extracted glossary were injected into user prompt
        assertTrue(capturedBodies.drop(1).any { it.contains("Next:") || it.contains("Previous:") })
        assertTrue(capturedBodies.drop(1).any { it.contains("海斗") })
    }

    @Test
    fun `Whole-chapter Strategy C rejects unsupported DeepL targetLang, serializes SingleInput experimental, and caps YandexExperimental GET URLs`() {
        val activeGoogleExpCalls = AtomicInteger(0)
        val maxObservedGoogleExpConcurrency = AtomicInteger(0)

        registerHttpHandler("/google-exp") { _, _ ->
            val active = activeGoogleExpCalls.incrementAndGet()
            maxObservedGoogleExpConcurrency.updateAndGet { maxOf(it, active) }
            try {
                Thread.sleep(25L)
            } finally {
                activeGoogleExpCalls.decrementAndGet()
            }
            200 to """[[["你好","Hello",null,null,1]],null,"en"]"""
        }

        registerHttpHandler("/yandex-widget.js") { _, _ ->
            200 to "var cfg = { sid: 'a1b2c3d4.55667788.9900aabb' };"
        }
        registerHttpHandler("/yandex-tr") { exchange, _ ->
            val query = exchange.requestURI.rawQuery.orEmpty()
            val textCount = query.split('&').count { it.startsWith("text=") }
            assertTrue(textCount <= 8, "YandexExperimental GET batch must be capped <= 8 items, got $textCount")
            assertTrue(query.length <= 1800, "YandexExperimental GET query length must stay bounded, got ${query.length}")
            val texts = (1..textCount).map { "译文$it" }
            200 to gson.toJson(mapOf("code" to 200, "lang" to "en-zh", "text" to texts))
        }

        val deepl = DeepLTranslator().also { activeTranslators.add(it) }
        assertTrue(deepl.init(mapOf("url" to "$baseUrl/deepl", "apiKey" to "deepl-dummy")))

        val googleExp = GoogleExperimentalTranslator().also { activeTranslators.add(it) }
        assertTrue(googleExp.init(mapOf("url" to "$baseUrl/google-exp", "concurrent" to 3)))

        val yandexExp = YandexExperimentalTranslator().also { activeTranslators.add(it) }
        assertTrue(yandexExp.init(mapOf("url" to "$baseUrl/yandex-tr", "authUrl" to "$baseUrl/yandex-widget.js", "concurrent" to 3)))

        val stub = startInProcessGrpc(
            mapOf(
                "deepl" to deepl,
                "google_experimental" to googleExp,
                "yandex_experimental" to yandexExp
            )
        )

        val scope = ReaderChapterScope.newBuilder().setSiteHost("manga.example").setChapterId("/c1").build()
        val samplePayload = ChapterTranslatePayload.newBuilder()
            .setScope(scope)
            .addPages(
                ChapterPageItem.newBuilder().setIndex(0)
                    .addAllBlocks((1..12).map { i ->
                        ChapterBlockItem.newBuilder().setId(i).setText("Unique English dialogue line number $i").build()
                    })
                    .build()
            )
            .build()
        val enc = TransDataConverter.encryptChapterPayload(samplePayload)

        // 1. DeepL does not support Thai ("th") -> rejected upfront with CHAPTER_REJECT_ENGINE_UNSUPPORTED
        val deeplResp = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("deepl-unsupported")
                .setEngineCode("deepl")
                .setSourceLang("en")
                .setTargetLang("th")
                .setEncryptedPayload(enc)
                .build()
        ).asSequence().toList()
        assertEquals(ChapterRejectReason.CHAPTER_REJECT_ENGINE_UNSUPPORTED, deeplResp.single().rejected.reason)

        // 2. GoogleExperimental (SingleInputTranslator with mConcurrent=3) is strictly serialized (maxConcurrency == 1)
        val gResp = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("gexp-serial")
                .setEngineCode("google_experimental")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(enc)
                .build()
        ).asSequence().toList()
        assertTrue(gResp.any { it.hasFinished() })
        assertEquals(1, maxObservedGoogleExpConcurrency.get(), "SingleInput experimental translator must run serially in chapter mode")

        // 3. YandexExperimental splits 12 segments into >= 2 GET batches respecting <= 8 items & URL length budget
        val yResp = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("yexp-url-cap")
                .setEngineCode("yandex_experimental")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(enc)
                .build()
        ).asSequence().toList()
        assertTrue(yResp.single { it.hasFinished() }.finished.failedPagesList.isEmpty())
    }

    @Test
    fun `Whole-chapter guards enforce 2MB wire cap, PERMISSION_DENIED on bad ciphertext, BUSY on full slot, and millisecond cancel slot release`() {
        val slowStarted = CountDownLatch(1)
        val slowRelease = CountDownLatch(1)
        registerHttpHandler("/v1/chat/completions") { _, body ->
            if (body.contains("SLOW_CHAPTER_BLOCK")) {
                slowStarted.countDown()
                slowRelease.await(10, TimeUnit.SECONDS)
            }
            200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"translations\":[{\"id\":1,\"text\":\"快译\"}]}"}}]}"""
        }

        val openAi = OpenAITranslator().also { activeTranslators.add(it) }
        val cfg = LinkedHashMap<String, Any?>(AgentFactory.loadTranslatorConfigMap(OpenAITranslator.NAME) as Map<String, Any?>)
        cfg["apiKey"] = "sk-test-guard"
        cfg["url"] = "$baseUrl/v1/chat/completions"
        assertTrue(openAi.init(cfg))

        AgentFactory.publicConfig.reader = PublicConfig.ReaderConfig().apply {
            maxConcurrentChapters = 1
            llmChapterAnalyzeNames = false
        }

        val stub = startInProcessGrpc(mapOf("gpt-4o-mini" to openAi))
        val asyncStub = GTransAgentServiceGrpc.newStub(grpcChannel)

        // 1. Over 2MB encryptedPayload -> CHAPTER_REJECT_TOO_LARGE
        val hugeResp = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("too-big")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload("A".repeat(TransDataConverter.MAX_ENCRYPTED_CHAPTER_PAYLOAD_CHARS + 10))
                .build()
        ).asSequence().toList()
        assertEquals(ChapterRejectReason.CHAPTER_REJECT_TOO_LARGE, hugeResp.single().rejected.reason)

        // 2. Corrupted ciphertext -> gRPC PERMISSION_DENIED
        val permEx = assertThrows(StatusRuntimeException::class.java) {
            stub.translateChapter(
                ChapterTranslateRequest.newBuilder()
                    .setRequestId("bad-key")
                    .setEngineCode("gpt-4o-mini")
                    .setSourceLang("en")
                    .setTargetLang("zh_Hans")
                    .setEncryptedPayload("bad-ciphertext")
                    .build()
            ).asSequence().toList()
        }
        assertEquals(Status.Code.PERMISSION_DENIED, permEx.status.code)

        // 3. Start a slow chapter occupying the single slot, verify a second chapter gets QUEUED -> BUSY,
        //    then cancel the slow chapter and verify the slot releases immediately so a third chapter succeeds!
        val slowPayload = ChapterTranslatePayload.newBuilder()
            .setScope(ReaderChapterScope.newBuilder().setSiteHost("s.test").setChapterId("/slow"))
            .addPages(
                ChapterPageItem.newBuilder().setIndex(0)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(1).setText("SLOW_CHAPTER_BLOCK").build())
                    .build()
            ).build()

        val clientCallRef = AtomicReference<ClientCallStreamObserver<ChapterTranslateRequest>>()
        asyncStub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("slow-1")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(TransDataConverter.encryptChapterPayload(slowPayload))
                .build(),
            object : ClientResponseObserver<ChapterTranslateRequest, ChapterTranslateResponse> {
                override fun beforeStart(requestStream: ClientCallStreamObserver<ChapterTranslateRequest>) {
                    clientCallRef.set(requestStream)
                }
                override fun onNext(value: ChapterTranslateResponse) {}
                override fun onError(t: Throwable) {}
                override fun onCompleted() {}
            }
        )

        assertTrue(slowStarted.await(5, TimeUnit.SECONDS), "Slow HTTP request should have started")

        // Second chapter with different requestId queues, receives CHAPTER_PHASE_QUEUED, and times out (400ms) -> BUSY
        val fastPayload = ChapterTranslatePayload.newBuilder()
            .setScope(ReaderChapterScope.newBuilder().setSiteHost("s.test").setChapterId("/fast"))
            .addPages(
                ChapterPageItem.newBuilder().setIndex(0)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(1).setText("Quick hello").build())
                    .build()
            ).build()

        val busyResponses = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("second-busy")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(TransDataConverter.encryptChapterPayload(fastPayload))
                .build()
        ).asSequence().toList()
        assertTrue(busyResponses.any { it.hasProgress() && it.progress.phase == ChapterPhase.CHAPTER_PHASE_QUEUED })
        assertEquals(ChapterRejectReason.CHAPTER_REJECT_BUSY, busyResponses.last().rejected.reason)

        // Now actively cancel slow-1 from client side while slowRelease is STILL blocked!
        val cancelStartMs = System.currentTimeMillis()
        clientCallRef.get().cancel("User closed chapter", null)

        // Immediately start fast-3: because ReaderCancellationToken aborts the in-flight OkHttp Call,
        // the slot frees up within milliseconds (without waiting 10s for slowRelease)!
        val fastResponses = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("fast-after-cancel")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(TransDataConverter.encryptChapterPayload(fastPayload))
                .build()
        ).asSequence().toList()
        val cancelRecoveryMs = System.currentTimeMillis() - cancelStartMs
        slowRelease.countDown()

        assertTrue(fastResponses.any { it.hasFinished() }, "Third chapter should succeed right after cancelling slow-1")
        assertTrue(cancelRecoveryMs < 3000L, "Expected millisecond slot release on cancel, took ${cancelRecoveryMs}ms")
    }

    @Test
    fun `Whole-chapter HTTP 400 in ANALYZING degrades cleanly and space-separated safety system triggers binary split`() {
        registerHttpHandler("/v1/chat/completions") { _, body ->
            val reqMap = gson.fromJson(body, Map::class.java)
            @Suppress("UNCHECKED_CAST")
            val msgs = reqMap["messages"] as List<Map<*, *>>
            val userText = msgs.last { it["role"] == "user" }["content"].toString()
            val startSection = userText.substringAfter("Start:\n", "")
            when {
                // 1. Simulate HTTP 400 context_length_exceeded during ANALYZING name extraction
                body.contains("chapter_names_response") || body.contains("Extract personal and character names") -> {
                    400 to """{"error":{"code":"context_length_exceeded","message":"This model's maximum context length is 8192 tokens"}}"""
                }
                // 2. Simulate OpenAI space-separated "safety system" content filter on a combined batch containing RISKY_LINE
                startSection.contains("RISKY_LINE") && startSection.contains("SAFE_LINE") -> {
                    400 to """{"error":{"message":"Your request was rejected as a result of our safety system.","type":"invalid_request_error"}}"""
                }
                // 3. Simulate single-segment HTTP 400 parameter error on BAD_400_ONLY without tripping chapter fatal circuit breaker
                startSection.contains("BAD_400_ONLY") -> {
                    400 to """{"error":{"message":"Invalid UTF-8 surrogate sequence in segment","type":"invalid_request_error"}}"""
                }
                startSection.contains("RISKY_LINE") -> {
                    400 to """{"error":{"message":"Rejected as a result of our safety system.","type":"invalid_request_error"}}"""
                }
                else -> {
                    val startArrayJson = startSection.trim()
                    @Suppress("UNCHECKED_CAST")
                    val items = gson.fromJson(startArrayJson, List::class.java) as List<Map<String, Any>>
                    val outItems = items.map { item ->
                        mapOf("id" to (item["id"] as Number).toInt(), "text" to "译:${item["text"]}")
                    }
                    val wrapped = mapOf(
                        "choices" to listOf(
                            mapOf(
                                "finish_reason" to "stop",
                                "message" to mapOf("role" to "assistant", "content" to gson.toJson(mapOf("translations" to outItems)))
                            )
                        )
                    )
                    200 to gson.toJson(wrapped)
                }
            }
        }

        val openAi = OpenAITranslator().also { activeTranslators.add(it) }
        @Suppress("UNCHECKED_CAST")
        val cfg = LinkedHashMap<String, Any?>(AgentFactory.loadTranslatorConfigMap(OpenAITranslator.NAME) as Map<String, Any?>)
        cfg["apiKey"] = "sk-test-400-resilience"
        cfg["url"] = "$baseUrl/v1/chat/completions"
        assertTrue(openAi.init(cfg))
        AgentFactory.publicConfig.reader = PublicConfig.ReaderConfig().apply {
            llmChapterBatchSize = 2
        }
        val stub = startInProcessGrpc(mapOf("gpt-4o-mini" to openAi))

        // Batch 1 (size 2): [RISKY_LINE, SAFE_LINE] -> binary split rescues SAFE_LINE;
        // Batch 2 (size 2): [BAD_400_ONLY, BAD_400_COMPANION] -> non-filter HTTP 400 fails only Batch 2 without opening fatal circuit breaker;
        // Batch 3 (size 1): [AFTER_400_LINE] -> succeeds normally!
        val payload = ChapterTranslatePayload.newBuilder()
            .setScope(ReaderChapterScope.newBuilder().setSiteHost("s.test").setChapterId("/ch-400-resilience"))
            .addPages(
                ChapterPageItem.newBuilder().setIndex(0)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(1).setText("RISKY_LINE").build())
                    .addBlocks(ChapterBlockItem.newBuilder().setId(2).setText("SAFE_LINE").build())
                    .build()
            )
            .addPages(
                ChapterPageItem.newBuilder().setIndex(1)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(3).setText("BAD_400_ONLY").build())
                    .addBlocks(ChapterBlockItem.newBuilder().setId(4).setText("BAD_400_COMPANION").build())
                    .build()
            )
            .addPages(
                ChapterPageItem.newBuilder().setIndex(2)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(5).setText("AFTER_400_LINE").build())
                    .build()
            )
            .build()

        val responses = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("req-400-resilience")
                .setEngineCode("gpt-4o-mini")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(TransDataConverter.encryptChapterPayload(payload))
                .build()
        ).asSequence().toList()

        val itemsById = responses.filter { it.hasEncryptedResults() }
            .flatMap { TransDataConverter.decryptChapterResultBatch(it.encryptedResults).itemsList }
            .associateBy { it.itemId }

        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED, itemsById[1]?.status)
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_OK, itemsById[2]?.status)
        assertEquals("译:SAFE_LINE", itemsById[2]?.targetString)
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED, itemsById[3]?.status)
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED, itemsById[4]?.status)
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_OK, itemsById[5]?.status)
        assertEquals("译:AFTER_400_LINE", itemsById[5]?.targetString)
    }

    @Test
    fun `Strategy C SingleInputTranslator waits for all items when first item fails early`() {
        val fakeSingleTranslator = object : net.gtransagent.translator.base.SingleInputTranslator() {
            init {
                mConcurrent = 2
            }

            override fun getName(): String = "FakeDeepLX"

            override fun init(configs: Map<*, *>): Boolean = true

            override fun isSupported(targetLanguage: String): Boolean = true

            override fun isSupported(srcLanguage: String, targetLanguage: String): Boolean = true

            override fun getSupportedEngines(): List<PublicConfig.TranslateEngine> {
                return listOf(
                    PublicConfig.TranslateEngine().apply {
                        code = "fake-deeplx"
                        name = "Fake DeepLX"
                    }
                )
            }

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
                if (input.contains("FAIL_FAST")) {
                    throw StatusRuntimeException(Status.UNAVAILABLE.withDescription("Upstream single item error"))
                }
                Thread.sleep(150L)
                return "单段成功:$input"
            }
        }.also { activeTranslators.add(it) }

        val stub = startInProcessGrpc(mapOf("fake-deeplx" to fakeSingleTranslator))
        val payload = ChapterTranslatePayload.newBuilder()
            .setScope(ReaderChapterScope.newBuilder().setSiteHost("s.test").setChapterId("/ch-single-nmt"))
            .addPages(
                ChapterPageItem.newBuilder().setIndex(0)
                    .addBlocks(ChapterBlockItem.newBuilder().setId(1).setText("FAIL_FAST segment").build())
                    .addBlocks(ChapterBlockItem.newBuilder().setId(2).setText("Slow succeeding segment").build())
                    .build()
            )
            .build()

        val responses = stub.translateChapter(
            ChapterTranslateRequest.newBuilder()
                .setRequestId("req-single-nmt")
                .setEngineCode("fake-deeplx")
                .setSourceLang("en")
                .setTargetLang("zh_Hans")
                .setEncryptedPayload(TransDataConverter.encryptChapterPayload(payload))
                .build()
        ).asSequence().toList()

        val itemsById = responses.filter { it.hasEncryptedResults() }
            .flatMap { TransDataConverter.decryptChapterResultBatch(it.encryptedResults).itemsList }
            .associateBy { it.itemId }

        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_FAILED, itemsById[1]?.status)
        assertEquals(ChapterSegmentStatus.CHAPTER_SEGMENT_OK, itemsById[2]?.status)
        assertEquals("单段成功:Slow succeeding segment", itemsById[2]?.targetString)
    }
}
