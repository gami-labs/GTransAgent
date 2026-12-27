package net.gtransagent.reader

import net.gtransagent.grpc.ChapterSegmentStatus
import net.gtransagent.internal.LangCodes
import org.apache.commons.codec.digest.DigestUtils
import java.util.Locale
import java.util.TreeMap

/**
 * Ordering key for segments recorded in a chapter's DOM reading-order source buffer.
 */
data class PositionKey(
    val order: Double,
    val sub: Int
) : Comparable<PositionKey> {
    override fun compareTo(other: PositionKey): Int {
        val cmp = java.lang.Double.compare(this.order, other.order)
        return if (cmp != 0) cmp else this.sub.compareTo(other.sub)
    }
}

/**
 * Input segment descriptor carrying optional DOM reading position for Browse & Translate.
 */
data class PositionedSourceSegment(
    val order: Double,
    val sub: Int,
    val text: String,
    val srcLang: String = ""
)

/**
 * Cached result of a single translated chapter segment (`OK` or `SKIPPED` only).
 */
data class CachedChapterSegment(
    val targetText: String,
    val status: ChapterSegmentStatus
)

/**
 * Snapshot returned by [ReaderMemoryStore.prepareLiveBatch] before sending an LLM/NMT live request.
 */
data class LiveChapterSnapshot(
    val chapterKey: String,
    val knownNames: List<ReaderNameEntry>,
    val precedingContext: List<String>,
    val isStaleSession: Boolean
)

/**
 * Bounded, thread-safe in-memory state store for Gaminik Reader:
 * 1. Per-chapter live context (`orderSession`, ordered `sourceBuffer` up to 500 segments, and `nameTables`
 *    keyed by normalized target language up to 200 names, shared across Browse & Translate and Whole-Chapter Translation);
 * 2. Per-segment result cache for `translateChapter` retries/reconnects (`10,000` entries LRU, 6-hour idle TTL).
 *
 * Enforces hard per-entry character limits so total memory footprint stays strictly under 15 MB.
 */
class ReaderMemoryStore(
    private val maxChapters: Int = DEFAULT_MAX_CHAPTERS,
    private val maxSourceSegmentsPerChapter: Int = DEFAULT_MAX_SOURCE_SEGMENTS,
    private val maxNamesPerTargetLang: Int = DEFAULT_MAX_NAMES_PER_LANG,
    private val maxCachedSegments: Int = DEFAULT_MAX_CACHED_SEGMENTS,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val DEFAULT_MAX_CHAPTERS = 128
        const val DEFAULT_MAX_SOURCE_SEGMENTS = 500
        const val DEFAULT_MAX_NAMES_PER_LANG = 200
        const val DEFAULT_MAX_CACHED_SEGMENTS = 10_000
        const val DEFAULT_TTL_MS = 6L * 60L * 60L * 1000L // 6 hours

        const val MAX_SOURCE_BUFFER_ENTRY_CHARS = 2_048
        const val MAX_SEGMENT_CACHE_TEXT_CHARS = 4_096

        /** Shared singleton store used by the gRPC server process. */
        val shared = ReaderMemoryStore()

        /**
         * Compute canonical chapter key `sha256(lowercase(siteHost) + "\n" + chapterId)`.
         * Returns null when either [siteHost] or [chapterId] is blank so unknown pages never share a global bucket.
         */
        fun computeChapterKey(siteHost: String?, chapterId: String?): String? {
            val host = siteHost?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val cid = chapterId?.trim().orEmpty()
            if (host.isEmpty() || cid.isEmpty()) return null
            return DigestUtils.sha256Hex("$host\n$cid")
        }

        /**
         * Compute deterministic hash of a segment's glossary pairs and case-sensitivity flag.
         */
        fun computeGlossaryHash(glossary: List<Pair<String, String>>, ignoreCase: Boolean): String {
            if (glossary.isEmpty()) return ""
            val normalized = glossary
                .filter { it.first.isNotBlank() && it.second.isNotBlank() }
                .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
                .joinToString("\u0001") { "${it.first.trim()}\u0002${it.second.trim()}" }
            if (normalized.isEmpty()) return ""
            return DigestUtils.sha256Hex("$normalized|$ignoreCase").take(32)
        }

        /**
         * Compute deterministic segment cache key for `translateChapter`.
         */
        fun computeSegmentCacheKey(
            chapterKey: String,
            engineCode: String,
            sourceLang: String,
            targetLang: String,
            customPrompt: String,
            glossaryHash: String,
            sourceText: String
        ): String {
            val normSrc = LangCodes.normalizeLangKey(sourceLang)
            val normTgt = LangCodes.normalizeLangKey(targetLang)
            val raw = "$chapterKey|${engineCode.trim()}|$normSrc|$normTgt|${customPrompt.trim()}|$glossaryHash|$sourceText"
            return DigestUtils.sha256Hex(raw)
        }
    }

    private class ChapterContextHolder(var lastAccessMs: Long) {
        val lock = Any()
        var orderSession: Long = 0L
        val sourceBuffer = TreeMap<PositionKey, String>()
        // Keyed by LangCodes.normalizeLangKey(targetLang)
        val nameTables = HashMap<String, LinkedHashMap<String, ReaderNameEntry>>()
    }

    private data class SegmentCacheValue(
        val segment: CachedChapterSegment,
        var lastAccessMs: Long
    )

    private val chaptersLock = Any()
    private val chaptersLru = object : LinkedHashMap<String, ChapterContextHolder>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ChapterContextHolder>?): Boolean {
            return size > maxChapters
        }
    }

    private val segmentCacheLock = Any()
    private val segmentCacheLru = object : LinkedHashMap<String, SegmentCacheValue>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SegmentCacheValue>?): Boolean {
            return size > maxCachedSegments
        }
    }

    private fun getOrCreateChapter(chapterKey: String, createIfMissing: Boolean = true): ChapterContextHolder? {
        val now = clock()
        synchronized(chaptersLock) {
            evictExpiredChaptersLocked(now)
            val existing = chaptersLru[chapterKey]
            if (existing != null) {
                existing.lastAccessMs = now
                return existing
            }
            if (!createIfMissing) return null
            val created = ChapterContextHolder(now)
            chaptersLru[chapterKey] = created
            return created
        }
    }

    private fun evictExpiredChaptersLocked(now: Long) {
        val iter = chaptersLru.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value.lastAccessMs > ttlMs) {
                iter.remove()
            } else {
                // Access-ordered LinkedHashMap keeps oldest entries at the head.
                break
            }
        }
    }

    /**
     * Atomically update/check `orderSession`, read known character names for [targetLang],
     * extract preceding context strictly before the minimum valid `(order, sub)` of [segments],
     * and record valid non-noise segments into `sourceBuffer`.
     */
    fun prepareLiveBatch(
        chapterKey: String,
        incomingOrderSession: Long,
        targetLang: String,
        segments: List<PositionedSourceSegment>,
        maxContextTokens: Int
    ): LiveChapterSnapshot {
        val holder = getOrCreateChapter(chapterKey, createIfMissing = true)!!
        val normTarget = LangCodes.normalizeLangKey(targetLang)

        synchronized(holder.lock) {
            val isStaleSession: Boolean
            if (incomingOrderSession > 0L) {
                when {
                    incomingOrderSession > holder.orderSession -> {
                        // Page refreshed or SPA re-numbered DOM: clear source buffer but preserve established nameTables!
                        holder.sourceBuffer.clear()
                        holder.orderSession = incomingOrderSession
                        isStaleSession = false
                    }
                    incomingOrderSession < holder.orderSession -> {
                        // Delayed request from an older tab/session: read nameTables only, do not touch sourceBuffer.
                        isStaleSession = true
                    }
                    else -> {
                        isStaleSession = false
                    }
                }
            } else {
                isStaleSession = holder.orderSession > 0L
            }

            val knownNames = holder.nameTables[normTarget]?.values?.toList().orEmpty()

            val validPositioned = segments.filter { it.order.isFinite() && it.order > 0.0 }
            val minPos: PositionKey? = validPositioned
                .map { PositionKey(it.order, it.sub) }
                .minOrNull()

            val precedingContext = if (!isStaleSession && minPos != null && maxContextTokens > 0 && holder.sourceBuffer.isNotEmpty()) {
                // Strictly exclusive headMap(minPos, false) prevents current-batch retry self-pollution.
                val beforeLines = holder.sourceBuffer.headMap(minPos, false).values.toList()
                ReaderTextRules.selectPrecedingContext(
                    precedingOrderedTexts = beforeLines,
                    currentBatchTexts = segments.map { it.text },
                    maxTokens = maxContextTokens
                )
            } else {
                emptyList()
            }

            if (!isStaleSession && validPositioned.isNotEmpty()) {
                for (seg in validPositioned) {
                    if (ReaderTextRules.looksLikeOcrNoise(seg.text, seg.srcLang)) continue
                    val singleLine = ReaderTextRules.oneLine(seg.text)
                    if (singleLine.isEmpty()) continue
                    val boundedText = if (singleLine.length > MAX_SOURCE_BUFFER_ENTRY_CHARS) {
                        singleLine.take(MAX_SOURCE_BUFFER_ENTRY_CHARS)
                    } else {
                        singleLine
                    }
                    holder.sourceBuffer[PositionKey(seg.order, seg.sub)] = boundedText
                }
                while (holder.sourceBuffer.size > maxSourceSegmentsPerChapter) {
                    holder.sourceBuffer.pollFirstEntry()
                }
            }

            return LiveChapterSnapshot(
                chapterKey = chapterKey,
                knownNames = knownNames,
                precedingContext = precedingContext,
                isStaleSession = isStaleSession
            )
        }
    }

    /**
     * Read established character names for [chapterKey] and [targetLang] without modifying `sourceBuffer`.
     */
    fun getChapterNames(chapterKey: String, targetLang: String): List<ReaderNameEntry> {
        val holder = getOrCreateChapter(chapterKey, createIfMissing = false) ?: return emptyList()
        val normTarget = LangCodes.normalizeLangKey(targetLang)
        synchronized(holder.lock) {
            return holder.nameTables[normTarget]?.values?.toList().orEmpty()
        }
    }

    /**
     * Save validated character names into the chapter's name table using strict first-write-wins (`putIfAbsent`)
     * semantics so a character's translation never flips mid-chapter. Additional surface forms for an existing key
     * are merged without altering `target`.
     *
     * @return number of newly inserted character keys.
     */
    fun putChapterNamesIfAbsent(
        chapterKey: String,
        targetLang: String,
        entries: Collection<ReaderNameEntry>
    ): Int {
        if (entries.isEmpty()) return 0
        val holder = getOrCreateChapter(chapterKey, createIfMissing = true)!!
        val normTarget = LangCodes.normalizeLangKey(targetLang)
        var added = 0
        synchronized(holder.lock) {
            val table = holder.nameTables.getOrPut(normTarget) { LinkedHashMap() }
            for (entry in entries) {
                val key = entry.key.ifEmpty { entry.stem.lowercase(Locale.ROOT) }
                val existing = table[key]
                if (existing == null) {
                    if (table.size >= maxNamesPerTargetLang) continue
                    table[key] = entry.copy(key = key)
                    added++
                } else if (entry.surfaces.isNotEmpty()) {
                    val mergedSurfaces = (existing.surfaces + entry.surfaces).distinct()
                    if (mergedSurfaces.size > existing.surfaces.size) {
                        table[key] = existing.copy(surfaces = mergedSurfaces)
                    }
                }
            }
        }
        return added
    }

    /**
     * Look up a cached segment translation for `translateChapter`.
     */
    fun getCachedSegment(cacheKey: String): CachedChapterSegment? {
        val now = clock()
        synchronized(segmentCacheLock) {
            val value = segmentCacheLru[cacheKey] ?: return null
            if (now - value.lastAccessMs > ttlMs) {
                segmentCacheLru.remove(cacheKey)
                return null
            }
            value.lastAccessMs = now
            return value.segment
        }
    }

    /**
     * Store a completed segment translation in `ChapterSegmentCache`.
     * Only `OK` and `SKIPPED` segments within the 4 KB per-text budget are cached (`FAILED` and `DEGRADED` are ignored).
     */
    fun putCachedSegment(
        cacheKey: String,
        sourceText: String,
        targetText: String,
        status: ChapterSegmentStatus
    ) {
        if (status != ChapterSegmentStatus.CHAPTER_SEGMENT_OK && status != ChapterSegmentStatus.CHAPTER_SEGMENT_SKIPPED) {
            return
        }
        if (sourceText.length > MAX_SEGMENT_CACHE_TEXT_CHARS || targetText.length > MAX_SEGMENT_CACHE_TEXT_CHARS) {
            return
        }
        val now = clock()
        synchronized(segmentCacheLock) {
            evictExpiredSegmentsLocked(now)
            segmentCacheLru[cacheKey] = SegmentCacheValue(CachedChapterSegment(targetText, status), now)
        }
    }

    private fun evictExpiredSegmentsLocked(now: Long) {
        val iter = segmentCacheLru.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value.lastAccessMs > ttlMs) {
                iter.remove()
            } else {
                break
            }
        }
    }

    /** Clear all in-memory chapters and cached segments (used on shutdown and unit test teardown). */
    fun clear() {
        synchronized(chaptersLock) {
            chaptersLru.clear()
        }
        synchronized(segmentCacheLock) {
            segmentCacheLru.clear()
        }
    }

    internal fun activeChapterCountForTest(): Int = synchronized(chaptersLock) { chaptersLru.size }
    internal fun cachedSegmentCountForTest(): Int = synchronized(segmentCacheLock) { segmentCacheLru.size }
}
