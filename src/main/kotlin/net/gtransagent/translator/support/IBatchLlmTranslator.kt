package net.gtransagent.translator.support

import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.gtransagent.translator.base.ITranslator
import okhttp3.Call
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Structured JSON output schemas shared across batch LLM translators.
 */
enum class LlmJsonSchemaType(val expectedArrayKey: String, val schemaName: String) {
    /** Standard batch translation: `{"translations": [{"id": 1, "text": "..."}]}` */
    TRANSLATIONS("translations", "translations_response"),

    /**
     * Reader live batch translation with inline character names:
     * `{"translations": [{"id": 1, "text": "..."}], "names": [{"src": "...", "target": "..."}]}`
     */
    TRANSLATIONS_WITH_NAMES("translations", "translations_with_names_response"),

    /**
     * Whole-chapter character name extraction:
     * `{"names": [{"stem": "...", "surfaces": ["..."], "gender": "...", "target": "..."}]}`
     */
    CHAPTER_NAMES("names", "chapter_names_response")
}

/**
 * Normalized JSON response returned by [IBatchLlmTranslator.sendJsonChat].
 *
 * @param normalizedJson cleaned JSON string stripped of Markdown fences / `<think>` blocks
 * @param truncated true when upstream finish_reason indicates output token truncation (`length` / `max_tokens` / `MAX_TOKENS`)
 */
data class LlmJsonChatResult(
    val normalizedJson: String,
    val truncated: Boolean = false
)

/**
 * Cooperative cancellation handle that cancels all registered in-flight OkHttp [Call]s
 * and wakes any backoff waits immediately without leaving stray thread interrupt flags on pooled threads.
 */
class ReaderCancellationToken {
    private val cancelled = AtomicBoolean(false)
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val waitLock = Object()

    fun isCancelled(): Boolean = cancelled.get()

    @Throws(LlmCancelledException::class)
    fun throwIfCancelled() {
        if (cancelled.get()) {
            throw LlmCancelledException()
        }
    }

    @Throws(LlmCancelledException::class)
    fun register(call: Call) {
        activeCalls.add(call)
        if (cancelled.get()) {
            activeCalls.remove(call)
            runCatching { call.cancel() }
            throw LlmCancelledException()
        }
    }

    fun unregister(call: Call) {
        activeCalls.remove(call)
    }

    /**
     * Mark cancelled, abort all active OkHttp HTTP calls immediately, and wake any sleeping retry waiters.
     */
    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            val snapshot = activeCalls.toList()
            activeCalls.clear()
            snapshot.forEach { call ->
                runCatching { call.cancel() }
            }
            synchronized(waitLock) {
                waitLock.notifyAll()
            }
        }
    }

    /**
     * Sleep up to [durationMs] while remaining immediately responsive to [cancel].
     */
    @Throws(LlmCancelledException::class)
    fun sleepCancellable(durationMs: Long) {
        throwIfCancelled()
        if (durationMs <= 0L) return
        val deadline = System.currentTimeMillis() + durationMs
        synchronized(waitLock) {
            while (!cancelled.get()) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                try {
                    waitLock.wait(remaining)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw LlmCancelledException("Interrupted during backoff wait", ie)
                }
            }
        }
        throwIfCancelled()
    }
}

/**
 * Typed exception hierarchy thrown by [IBatchLlmTranslator.sendJsonChat] so Reader coordinators
 * can distinguish content-filter blocks, transient rate/network errors, fatal auth/model errors,
 * and user cancellation without fragile string matching.
 */
sealed class LlmChatException(
    message: String,
    val grpcStatusDescription: String = message,
    cause: Throwable? = null
) : RuntimeException(message, cause) {

    /**
     * Map back to the standard gRPC [StatusRuntimeException] expected by legacy `translate` callers.
     */
    open fun toStatusRuntimeException(): StatusRuntimeException {
        return Status.UNAVAILABLE.withDescription(grpcStatusDescription).asRuntimeException()
    }
}

class LlmContentFilteredException(
    message: String,
    val provider: String,
    grpcStatusDescription: String = message
) : LlmChatException(message, grpcStatusDescription)

class LlmTransientException(
    message: String,
    val httpCode: Int? = null,
    grpcStatusDescription: String = message,
    cause: Throwable? = null
) : LlmChatException(message, grpcStatusDescription, cause)

class LlmFatalException(
    message: String,
    val httpCode: Int? = null,
    grpcStatusDescription: String = message,
    cause: Throwable? = null
) : LlmChatException(message, grpcStatusDescription, cause)

class LlmCancelledException(
    message: String = "Translation cancelled",
    cause: Throwable? = null
) : LlmChatException(message, message, cause) {
    override fun toStatusRuntimeException(): StatusRuntimeException {
        return Status.CANCELLED.withDescription(grpcStatusDescription).asRuntimeException()
    }
}

/**
 * Unified structured-JSON chat execution interface implemented by [AbstractOpenAiTranslator],
 * `AnthropicTranslator`, and `GeminiTranslator`.
 */
interface IBatchLlmTranslator : ITranslator {

    @Throws(LlmChatException::class)
    fun sendJsonChat(
        engineCode: String,
        systemPrompt: String,
        userPrompt: String,
        schemaType: LlmJsonSchemaType = LlmJsonSchemaType.TRANSLATIONS,
        cancellation: ReaderCancellationToken? = null,
        minMaxTokens: Int? = null,
        cacheableUserPrefix: String? = null
    ): LlmJsonChatResult

    /**
     * Return the user's customized system prompt if it differs from built-in / historical default templates
     * after whitespace normalization, or null when using the standard template.
     */
    fun getCustomSystemPromptOrNull(): String?
}
