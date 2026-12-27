package net.gtransagent.translator.support

import net.gtransagent.translator.base.ITranslator

/**
 * Interface implemented by local single-segment LLM translators (`OllamaTranslator`, `LMStudioTranslator`)
 * to support Reader context isolation in the `user` message and best-effort 30-second head character-name pre-extraction.
 */
interface ILocalSingleLlmTranslator : ITranslator {

    /** Whether neighbor/preceding context injection is enabled in the translator's YAML configuration. */
    fun isContextEnabled(): Boolean

    /**
     * Return the user's customized system prompt if it differs from the built-in default template
     * after whitespace normalization, or null when using the standard template.
     */
    fun getCustomSystemPromptOrNull(): String?

    /**
     * Execute a single-segment translation using pre-assembled `system` and `user` messages
     * (keeping untrusted preceding/neighbor context isolated inside `user`).
     */
    @Throws(Exception::class)
    fun sendReaderSingleChat(
        engineCode: String,
        systemPrompt: String,
        userPrompt: String,
        cancellation: ReaderCancellationToken? = null
    ): String

    /**
     * Best-effort single JSON chat request with a bounded short timeout (default 30 seconds)
     * used to pre-extract character names from the opening ~2,500 tokens of a chapter.
     * Returns null on timeout, non-JSON output, or model error without failing the chapter.
     */
    fun tryExtractJsonOnce(
        engineCode: String,
        systemPrompt: String,
        userPrompt: String,
        timeoutSeconds: Int = 30,
        cancellation: ReaderCancellationToken? = null
    ): String?
}
