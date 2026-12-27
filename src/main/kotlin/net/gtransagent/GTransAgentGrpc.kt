package net.gtransagent

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.StreamObserver
import net.gtransagent.core.PayloadDecryptionException
import net.gtransagent.core.PayloadParseException
import net.gtransagent.core.TransDataConverter
import net.gtransagent.grpc.AgentInfoRequest
import net.gtransagent.grpc.AgentInfoResponse
import net.gtransagent.grpc.ChapterTranslateRequest
import net.gtransagent.grpc.ChapterTranslateResponse
import net.gtransagent.grpc.GTransAgentServiceGrpc
import net.gtransagent.grpc.InputItem
import net.gtransagent.grpc.LangItem
import net.gtransagent.grpc.ResultItem
import net.gtransagent.grpc.TranslateEngine
import net.gtransagent.grpc.TranslateRequest
import net.gtransagent.grpc.TranslateResponse
import net.gtransagent.grpc.UsabilityCheckRequest
import net.gtransagent.grpc.UsabilityCheckResponse
import net.gtransagent.reader.ChapterTransCoordinator
import net.gtransagent.reader.ReaderLiveCoordinator
import net.gtransagent.translator.support.ReaderCancellationToken
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

class GTransAgentGrpc(
    private val liveCoordinator: ReaderLiveCoordinator = ReaderLiveCoordinator.shared,
    private val chapterCoordinator: ChapterTransCoordinator = ChapterTransCoordinator.shared,
    private val translatorLookup: (String) -> net.gtransagent.translator.base.ITranslator? = AgentFactory::getTranslatorByEngineKey,
    private val allEnginesProvider: () -> List<net.gtransagent.core.PublicConfig.TranslateEngine> = AgentFactory::getAllTranslateEngine
) : GTransAgentServiceGrpc.GTransAgentServiceImplBase() {
    private val logger: Logger = LoggerFactory.getLogger(this::class.java)

    override fun agentInfo(request: AgentInfoRequest, responseObserver: StreamObserver<AgentInfoResponse>) {
        logger.info("AgentInfo request: ${request.clientVersion}")
        val responseBuilder = AgentInfoResponse.newBuilder()
        val keyVerificationResult = try {
            val decoded = TransDataConverter.decryptData(request.ciphertext)
            val plaintext = String(decoded, Charsets.UTF_8)
            if (plaintext != request.plaintext) {
                logger.warn("key verification failed: plaintext mismatch")
                false
            } else {
                true
            }
        } catch (e: Exception) {
            logger.warn("key verification failed: ${e.message}", e)
            false
        }

        val readerCfg = AgentFactory.publicConfig.effectiveReaderConfig()
        responseBuilder.setKeyVerificationResult(keyVerificationResult)
        responseBuilder.setAgentVersion(AgentFactory.internalConfig.agentVersionName)
        responseBuilder.setAgentVersionNumber(AgentFactory.internalConfig.agentVersionNumber)
        responseBuilder.setSupportsReaderEnhancement(readerCfg.liveEnhanceEnabled)
        responseBuilder.setSupportsChapterTrans(readerCfg.chapterTransEnabled)

        allEnginesProvider().forEach { engine ->
            val translator = translatorLookup(engine.code)
            val engineSupportsChapter = readerCfg.chapterTransEnabled && translator != null
            responseBuilder.addEngines(
                TranslateEngine.newBuilder()
                    .setCode(engine.code)
                    .setName(engine.name)
                    .setSupportsChapterTrans(engineSupportsChapter)
                    .build()
            )
        }

        responseObserver.onNext(responseBuilder.build())
        responseObserver.onCompleted()
    }

    override fun usabilityCheck(
        request: UsabilityCheckRequest,
        responseObserver: StreamObserver<UsabilityCheckResponse>
    ) {
        val responseBuilder = UsabilityCheckResponse.newBuilder()
        responseBuilder.setCt(request.ct)
        responseBuilder.setAt(System.currentTimeMillis())

        val engineCode = request.engineCode
        val translator = translatorLookup(engineCode)
        if (translator == null) {
            logger.error("No translator found for engineCode: $engineCode")
            responseBuilder.setResult(false)
            responseObserver.onNext(responseBuilder.build())
            responseObserver.onCompleted()
            return
        }

        val langTransItems: List<LangItem> = listOf(
            LangItem.newBuilder()
                .setInputLang("en")
                .addInputItemList(InputItem.newBuilder().setId(1).setInput("Hi").build())
                .build()
        )
        val completed = AtomicBoolean(false)
        translator.translate(
            System.currentTimeMillis().toString(),
            "es",
            request.engineCode,
            false,
            langTransItems,
            sourceLang = "en",
            isSourceLanguageUserSetToAuto = false
        ) { _, _, _, status ->
            if (!completed.compareAndSet(false, true)) return@translate
            if (status != null && status.code != Status.Code.OK) {
                logger.error("UsabilityCheck translate error: ${status.code} ${status.description}")
                responseBuilder.setResult(false)
            } else {
                responseBuilder.setResult(true)
            }
            responseObserver.onNext(responseBuilder.build())
            responseObserver.onCompleted()
        }
    }

    override fun translate(request: TranslateRequest, responseObserver: StreamObserver<TranslateResponse>) {
        val hasReaderScope = request.encryptedReaderScope.isNotBlank()
        logger.info(
            "Translate request: ${request.requestId}, engineCode: ${request.engineCode}, targetLang: ${request.targetLang}, " +
                "sourceLang: ${request.sourceLang}, isSourceLanguageUserSetToAuto: ${request.isSourceLanguageUserSetToAuto}, " +
                "isAutoTrans: ${request.isAutoTrans}, inputDataList: ${request.inputDataListList.size}, readerScope: $hasReaderScope"
        )

        val beginTime = System.currentTimeMillis()
        val engineCode = request.engineCode
        val translator = translatorLookup(engineCode)
        if (translator == null) {
            logger.error("No translator found for engineCode: $engineCode")
            responseObserver.onError(StatusRuntimeException(Status.NOT_FOUND))
            return
        }

        val inputs = try {
            TransDataConverter.decryptData(request.inputDataListList)
        } catch (e: Exception) {
            logger.error("decrypt error: ${e.message}", e)
            responseObserver.onError(StatusRuntimeException(Status.PERMISSION_DENIED))
            return
        }

        if (!hasReaderScope) {
            val inputsLogStr = inputs.joinToString(",") { langItem ->
                "[${langItem.inputLang}]" + langItem.inputItemListList.joinToString(",") { "(${it.id}, ${it.input})" }
            }
            logger.info("Translate request: ${request.requestId}, inputs: $inputsLogStr")
        } else {
            logger.debug("Translate reader request: ${request.requestId}, langGroups: ${inputs.size}")
        }

        val customPrompt = try {
            if (request.customPrompt.isNotBlank()) {
                String(TransDataConverter.decryptData(request.customPrompt), Charsets.UTF_8)
            } else {
                ""
            }
        } catch (e: Exception) {
            logger.warn("decrypt customPrompt error: ${e.message}", e)
            ""
        }

        val readerCfg = AgentFactory.publicConfig.effectiveReaderConfig()
        val readerScope = if (hasReaderScope && readerCfg.liveEnhanceEnabled) {
            try {
                TransDataConverter.decryptReaderScope(request.encryptedReaderScope)
            } catch (e: PayloadDecryptionException) {
                logger.error("decrypt encryptedReaderScope failed: ${e.message}")
                responseObserver.onError(StatusRuntimeException(Status.PERMISSION_DENIED))
                return
            } catch (e: PayloadParseException) {
                logger.warn("parse encryptedReaderScope failed, falling back to plain translate: ${e.message}")
                null
            }
        } else {
            null
        }

        // Per-request stream write lock and terminal guard prevent concurrent StreamObserver crashes.
        val callLock = Any()
        val callTerminated = AtomicBoolean(false)
        val serverObserver = responseObserver as? ServerCallStreamObserver<TranslateResponse>
        val liveToken = ReaderCancellationToken()
        serverObserver?.setOnCancelHandler {
            liveToken.cancel()
        }

        val responseCallback: (String, Boolean, List<ResultItem>, Status?) -> Unit = { requestId, isAllItemTransFinished, transResultItems, status ->
            synchronized(callLock) {
                if (!callTerminated.get() && serverObserver?.isCancelled != true) {
                    if (status != null && status.code != Status.Code.OK) {
                        callTerminated.set(true)
                        liveToken.cancel()
                        logger.error("Translate error: ${status.code} ${status.description}")
                        responseObserver.onError(status.asRuntimeException())
                    } else {
                        val responseBuilder = TranslateResponse.newBuilder()
                        responseBuilder.requestId = requestId
                        responseBuilder.isAllItemTransFinished = isAllItemTransFinished
                        responseBuilder.addAllOutputDataList(TransDataConverter.encryptResultData(transResultItems))

                        logger.info(
                            "Translate onNext: $requestId, isAllItemTransFinished: $isAllItemTransFinished, transResultItems: ${transResultItems.size}"
                        )
                        responseObserver.onNext(responseBuilder.build())

                        if (isAllItemTransFinished) {
                            callTerminated.set(true)
                            val endTime = System.currentTimeMillis()
                            logger.info("Translate finished: $requestId, time: ${endTime - beginTime} ms")
                            responseObserver.onCompleted()
                        }
                    }
                }
            }
        }

        if (readerScope != null) {
            liveCoordinator.translateLive(
                translator = translator,
                readerConfig = readerCfg,
                requestId = request.requestId,
                targetLang = request.targetLang,
                engineCode = request.engineCode,
                isAutoTrans = request.isAutoTrans,
                langItems = inputs,
                sourceLang = request.sourceLang,
                isSourceLanguageUserSetToAuto = request.isSourceLanguageUserSetToAuto,
                customPrompt = customPrompt,
                scope = readerScope,
                cancellation = liveToken,
                callback = responseCallback
            )
            return
        }

        // Standard non-reader translation path (100% backward-compatible)
        val previousTranslationInputs = try {
            request.previousTranslationInputsList
                .filter { it.isNotBlank() }
                .map { String(TransDataConverter.decryptData(it), Charsets.UTF_8) }
        } catch (e: Exception) {
            logger.warn("decrypt previousTranslationInputs error: ${e.message}", e)
            emptyList()
        }

        if (previousTranslationInputs.isNotEmpty()) {
            logger.info("Translate request: ${request.requestId}, previousTranslationInputs count: ${previousTranslationInputs.size}")
        }
        if (customPrompt.isNotBlank()) {
            logger.info("Translate request: ${request.requestId}, customPrompt length: ${customPrompt.length}")
        }

        translator.translate(
            request.requestId,
            request.targetLang,
            request.engineCode,
            request.isAutoTrans,
            inputs,
            sourceLang = request.sourceLang,
            isSourceLanguageUserSetToAuto = request.isSourceLanguageUserSetToAuto,
            previousTranslationInputs = previousTranslationInputs,
            customPrompt = customPrompt,
            callback = responseCallback
        )
    }

    override fun translateChapter(
        request: ChapterTranslateRequest,
        responseObserver: StreamObserver<ChapterTranslateResponse>
    ) {
        logger.info(
            "TranslateChapter request: ${request.requestId}, engineCode: ${request.engineCode}, sourceLang: ${request.sourceLang}, targetLang: ${request.targetLang}"
        )
        chapterCoordinator.translateChapter(request, responseObserver)
    }
}
