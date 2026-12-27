package net.gtransagent.core

/**
 * Root configuration model loaded from editable config.yaml via SnakeYAML.
 */
class PublicConfig {
    class TranslateEngine {
        // Engine code
        lateinit var code: String
        // Engine display name
        lateinit var name: String

        override fun toString(): String {
            return "TranslateEngine(code='$code', name='$name')"
        }
    }

    class TranslatorDefine {
        lateinit var translatorCode: String
        lateinit var classFile: String

        override fun toString(): String {
            return "TranslatorDefine(translatorCode='$translatorCode', classFile='$classFile')"
        }
    }

    /**
     * Optional configuration section for Gaminik Reader ("Browse & Translate" and "Translate Before Reading").
     * All properties provide safe defaults and are range-clamped via [clamped] before runtime use.
     */
    class ReaderConfig {
        var liveEnhanceEnabled: Boolean = true
        var liveContextTokens: Int = 120
        var liveReportNamesEnabled: Boolean = true
        var chapterTransEnabled: Boolean = true
        var maxConcurrentChapters: Int = 1
        var llmChapterAnalyzeNames: Boolean = true
        var llmChapterBatchSize: Int = 30
        var llmChapterPartTokens: Int = 10000
        var nmtChapterBatchSize: Int = 25

        /**
         * Return a copy with all numeric knobs clamped to safe operational bounds
         * so malformed user edits (e.g. 0 or negative sizes) cannot break executors or loops.
         */
        fun clamped(): ReaderConfig {
            return ReaderConfig().also { c ->
                c.liveEnhanceEnabled = liveEnhanceEnabled
                c.liveContextTokens = liveContextTokens.coerceIn(0, 2000)
                c.liveReportNamesEnabled = liveReportNamesEnabled
                c.chapterTransEnabled = chapterTransEnabled
                c.maxConcurrentChapters = maxConcurrentChapters.coerceIn(1, 8)
                c.llmChapterAnalyzeNames = llmChapterAnalyzeNames
                c.llmChapterBatchSize = llmChapterBatchSize.coerceIn(1, 100)
                c.llmChapterPartTokens = llmChapterPartTokens.coerceIn(1000, 50000)
                c.nmtChapterBatchSize = nmtChapterBatchSize.coerceIn(1, 100)
            }
        }

        override fun toString(): String {
            return "ReaderConfig(liveEnhanceEnabled=$liveEnhanceEnabled, liveContextTokens=$liveContextTokens, " +
                "liveReportNamesEnabled=$liveReportNamesEnabled, chapterTransEnabled=$chapterTransEnabled, " +
                "maxConcurrentChapters=$maxConcurrentChapters, llmChapterAnalyzeNames=$llmChapterAnalyzeNames, " +
                "llmChapterBatchSize=$llmChapterBatchSize, llmChapterPartTokens=$llmChapterPartTokens, " +
                "nmtChapterBatchSize=$nmtChapterBatchSize)"
        }
    }

    var port: Int = 6028
    lateinit var enablesTranslators: List<String>
    lateinit var translatorDefines: List<TranslatorDefine>

    // Declared nullable because SnakeYAML sets empty YAML map keys (`reader:` with commented children) to null.
    var reader: ReaderConfig? = null

    /**
     * Return a non-null, bounds-clamped ReaderConfig regardless of whether `reader:` is omitted or empty in YAML.
     */
    fun effectiveReaderConfig(): ReaderConfig {
        return (reader ?: ReaderConfig()).clamped()
    }

    override fun toString(): String {
        return "PublicConfig(port=$port, enablesTranslators=$enablesTranslators, translatorDefines=$translatorDefines, reader=${effectiveReaderConfig()})"
    }
}
