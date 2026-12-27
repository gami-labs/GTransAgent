package net.gtransagent.reader

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import net.gtransagent.internal.LangCodes
import net.gtransagent.translator.support.LlmTranslationSupport
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Character-name entry stored in the per-chapter in-memory name table.
 */
data class ReaderNameEntry(
    val key: String,
    val stem: String,
    val surfaces: List<String> = emptyList(),
    val target: String,
    val gender: String = "unknown",
    val firstSentence: String? = null
) {
    /** Return distinct non-empty surface forms (including stem) ordered longest-first. */
    fun formsLongestFirst(): List<String> {
        return (listOf(stem) + surfaces)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
    }
}

/**
 * Inline `(src, target)` name pair reported alongside batch translation JSON.
 */
data class ReportedNamePair(
    val src: String,
    val target: String
)

/**
 * Raw character name object extracted during whole-chapter name analysis.
 */
data class RawChapterName(
    val stem: String,
    val surfaces: List<String> = emptyList(),
    val gender: String = "unknown",
    val target: String
)

/**
 * Matched character name occurrence within a source segment.
 */
data class ReaderNameMatch(
    val entry: ReaderNameEntry,
    val primaryForm: String,
    val matchedForms: List<String> = listOf(primaryForm)
)

/**
 * Pure, stateless text processing rules for Reader Browse & Translate and Translate Before Reading:
 * - Three-tier token estimation and preceding context truncation;
 * - OCR noise and symbol-only segment filtering;
 * - Inline reported name validation (shape, country filter, dual source+translation presence);
 * - Whole-chapter name extraction parsing, short-form expansion, and target-script validation;
 * - Longest-first masked name matching (Latin word boundaries, ALL-CAPS bubbles, Hiragana/Katakana folding);
 * - Output sanitization, commentary/context-leak detection, script-aware LazyEcho, and NeighborCheck.
 */
object ReaderTextRules {

    private val MEANINGFUL_REGEX = Regex("[\\p{L}\\p{N}]")
    private val CJK_CHAR_REGEX = Regex("[\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF\\u1100-\\u11FF\\u3130-\\u318F\\uAC00-\\uD7A3]")
    private val HANGUL_REGEX = Regex("[\\u1100-\\u11FF\\u3130-\\u318F\\uAC00-\\uD7A3]")
    private val KANA_REGEX = Regex("[\\u3040-\\u30FF]")
    private val HAN_REGEX = Regex("[\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF]")
    private val LETTER_WORD_REGEX = Regex("\\p{L}{2,}")

    private const val NAME_MAX_CHARS = 40
    private const val NAME_MAX_WORDS = 5
    private val SENTENCE_PUNCTUATION = Regex("[。！？!?;；\\r\\n\\t]")
    private const val SENTENCE_ENDS = ".!?。！？…"

    private val CJK_BASE_CODES = setOf("zh", "ja", "ko")
    private val LATIN_TARGET_CODES = setOf("en", "fr", "de", "es", "pt", "it", "id", "vi", "ms", "tl", "nl", "pl", "tr")
    private val DEFAULT_MAX_STEM_LEN = mapOf("ko" to 5, "ja" to 16, "zh" to 16)
    private val NAME_SEPARATORS_CJK = setOf('・', '·', '-')
    private val NAME_SEPARATORS_LATIN = setOf(' ', '.', '\'', '’', '-')

    private val TARGET_SCRIPT_REGEX = mapOf(
        "zh" to Regex("^[\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF·・]{1,16}$"),
        "ja" to Regex("^[\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF・ー＝=]{1,20}$"),
        "ko" to Regex("^[\\uAC00-\\uD7A3 ]{1,16}$")
    )

    private val HYPHEN_REGEX = Regex("[-‐‑–－]")
    private val STEM_INNER_INITIAL = Regex("\\s[A-Z][.．]?(?=\\s|$)")
    private val TARGET_INNER_INITIAL = Regex("(?<=[·・\\s])[A-Z][.．]?(?:\\s*[·・]\\s*|\\s+|$)")
    private val LATIN_TITLE_PREFIX = Regex("^(?:Mr|Mrs|Ms|Miss|Mx|Dr|Prof|Sir|Madam|Lady|Lord)\\.?\\s+(?=\\S)", RegexOption.IGNORE_CASE)
    private val LATIN_INITIALS_PREFIX = Regex("^(?:[A-Z][.．]?\\s*[·・]?\\s*)+(?=\\S)")
    private val STEM_INITIALS = Regex("^(?:[A-Z][.．]|[A-Z]\\s|[A-Z]{2}[.．]?\\s)")
    private val NAME_OBJECT_START = Regex("\\{\\s*\"stem\"")
    private val TARGET_SPLIT = Regex("[·・\\s\\-]+")
    private val TARGET_SEPARATOR = Regex("[·・\\s\\-]")
    private const val LATIN_HONORIFIC_SUFFIX = "(?:-?(?:sama|san|kun|chan|dono|sensei|senpai|sempai))?"

    private val HIRAGANA_HONORIFICS = listOf("さん", "くん", "ちゃん", "さま", "たち")
    private val HONORIFIC_COLLOCATIONS = setOf("みなさん", "みなさま")
    private const val HIRAGANA_PARTICLES = "のとはをにへもでねよ"
    private const val SMALL_VOWELS = "ぁぃぅぇぉ"
    private const val HIRAGANA_NAME_PREFIX_CHARS = "とのはがをにへもでねよっぁぃぅぇぉ"

    private val SKIP_PATH_SEGMENTS = setOf(
        "login", "logout", "signin", "sign-in", "signup", "sign-up", "register",
        "account", "accounts", "auth", "oauth", "settings", "password", "update-ac"
    )

    private val LEADING_SEG_ID_REGEX = Regex("^\\[p\\d+-\\d+]\\s*")
    private val EMBEDDED_SEG_ID_REGEX = Regex("\\[p\\d+-\\d+]")
    private val COMMENTARY_PREFIX_REGEX = Regex(
        "^(?:translation\\s*:|note\\s*:|explanation\\s*:|here\\s+is\\s+the\\s+translation|i\\s+cannot\\s+translate)",
        RegexOption.IGNORE_CASE
    )
    private val CONTEXT_HEADER_LEAK_REGEX = Regex(
        "(?:Story so far \\(reference only\\)|Chapter(?: \\(part \\d+(?: of \\d+)?\\))? \\(reference only)",
        RegexOption.IGNORE_CASE
    )

    private val latinFormRegexCache = ConcurrentHashMap<String, Regex>()

    private val COUNTRY_NAMES: Set<String> by lazy {
        val locales = listOf(
            Locale.ENGLISH,
            Locale.SIMPLIFIED_CHINESE,
            Locale.TRADITIONAL_CHINESE,
            Locale.JAPANESE,
            Locale.KOREAN
        )
        val names = HashSet<String>()
        for (code in Locale.getISOCountries()) {
            for (locale in locales) {
                val display = Locale("", code).getDisplayCountry(locale).trim().lowercase(Locale.ROOT)
                if (display.isNotEmpty() && display != code.lowercase(Locale.ROOT)) {
                    names.add(display)
                }
            }
        }
        names.addAll(
            listOf(
                "america", "usa", "u.s.", "u.s.a.", "us", "uk", "u.k.", "britain", "great britain", "england",
                "russia", "south korea", "north korea", "美國", "美国", "英國", "英国", "韓國", "韩国",
                "朝鲜", "朝鮮", "俄國", "俄国", "アメリカ", "イギリス", "韓国", "미국", "영국", "한국", "북한"
            )
        )
        names
    }

    fun isCjkChar(c: Char): Boolean {
        return c in '\u3040'..'\u30FF' ||
            c in '\u3400'..'\u4DBF' ||
            c in '\u4E00'..'\u9FFF' ||
            c in '\uF900'..'\uFAFF' ||
            c in '\u1100'..'\u11FF' ||
            c in '\u3130'..'\u318F' ||
            c in '\uAC00'..'\uD7A3'
    }

    /**
     * Three-tier token estimator without remote tokenizer calls:
     * - CJK (Han/Kana/Hangul): 1 char = 1 token
     * - ASCII non-whitespace: ~3 chars = 1 token
     * - Other non-whitespace scripts (Thai, Cyrillic, Arabic, Vietnamese diacritics, etc.): ~2.5 chars = 1 token
     * Returns 0 for blank strings and >= 1 for non-blank strings.
     */
    fun estimateTokens(text: String): Int {
        var cjk = 0
        var ascii = 0
        var other = 0
        for (c in text) {
            if (c.isWhitespace()) continue
            when {
                c.code < 0x80 -> ascii++
                isCjkChar(c) -> cjk++
                else -> other++
            }
        }
        if (cjk == 0 && ascii == 0 && other == 0) return 0
        return maxOf(1, cjk + (ascii + 2) / 3 + (other * 2 + 4) / 5)
    }

    /**
     * Check whether a segment contains at least one letter or digit (pure punctuation/blank is skipped).
     */
    fun isMeaningfulText(text: String): Boolean = MEANINGFUL_REGEX.containsMatchIn(text)

    /**
     * Heuristic check for single-character or garbled OCR noise that should not enter the chapter source buffer.
     */
    fun looksLikeOcrNoise(text: String, srcLang: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        return when (LangCodes.normalizeBaseLang(srcLang)) {
            "ko" -> {
                val hangul = HANGUL_REGEX.findAll(t).count()
                val kana = KANA_REGEX.findAll(t).count()
                hangul < 2 || kana > hangul
            }
            "ja" -> KANA_REGEX.findAll(t).count() + HAN_REGEX.findAll(t).count() < 2
            "zh" -> HAN_REGEX.findAll(t).count() < 2
            else -> !LETTER_WORD_REGEX.containsMatchIn(t)
        }
    }

    /**
     * Check whether a chapterId path belongs to obvious non-chapter pages (login, account, settings, etc.).
     * Matches whole path segments only so "/comic/login-lover/3" is never excluded.
     */
    fun isExcludedNonChapterPath(chapterId: String): Boolean {
        if (chapterId.isBlank()) return true
        val pathPart = chapterId.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return pathPart.split('/').any { it.isNotEmpty() && it in SKIP_PATH_SEGMENTS }
    }

    /**
     * Sanitize a web page title for safe embedding inside system prompts (strips newlines, quotes, and template braces).
     */
    fun sanitizePageTitle(rawTitle: String?, maxChars: Int = 80): String {
        if (rawTitle.isNullOrBlank()) return ""
        val cleaned = rawTitle
            .replace('{', '(')
            .replace('}', ')')
            .replace('"', '\'')
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (cleaned.length > maxChars) cleaned.take(maxChars).trim() else cleaned
    }

    /** Collapse multi-line text into a single trimmed line. */
    fun oneLine(text: String): String = text.replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim()

    /**
     * Select preceding chapter lines (ordered in reading order) up to [maxTokens],
     * skipping duplicates and any text identical to an item in [currentBatchTexts].
     */
    fun selectPrecedingContext(
        precedingOrderedTexts: List<String>,
        currentBatchTexts: Collection<String>,
        maxTokens: Int
    ): List<String> {
        if (maxTokens <= 0 || precedingOrderedTexts.isEmpty()) return emptyList()
        val batchSet = currentBatchTexts.map { oneLine(it) }.filter { it.isNotEmpty() }.toSet()
        val candidates = precedingOrderedTexts
            .map { oneLine(it) }
            .filter { it.isNotEmpty() && it !in batchSet }
        if (candidates.isEmpty()) return emptyList()

        val kept = ArrayDeque<String>()
        var total = 0
        for (line in candidates.asReversed()) {
            if (line in kept) continue
            val tokens = estimateTokens(line)
            if (total + tokens > maxTokens) {
                if (kept.isEmpty()) {
                    kept.addFirst(tailByTokens(line, maxTokens))
                }
                break
            }
            kept.addFirst(line)
            total += tokens
        }
        return kept.toList()
    }

    /**
     * Extract the trailing portion of [text] fitting within [maxTokens], preferring sentence or word boundaries.
     */
    fun tailByTokens(text: String, maxTokens: Int): String {
        if (estimateTokens(text) <= maxTokens) return text
        var budget = maxTokens * 15
        var start = text.length
        while (start > 0) {
            val c = text[start - 1]
            val cost = when {
                c.isWhitespace() -> 0
                c.code < 0x80 -> 5
                isCjkChar(c) -> 15
                else -> 6
            }
            if (cost > budget) break
            budget -= cost
            start--
        }
        val tail = text.substring(start)
        if (tail.isEmpty()) return ""
        val limit = tail.length * 2 / 5
        val sentenceIdx = (0 until limit).lastOrNull { tail[it] in SENTENCE_ENDS }
        val cut = when {
            sentenceIdx != null -> sentenceIdx + 1
            start > 0 && !text[start - 1].isWhitespace() && !isCjkChar(tail.first()) ->
                (0 until limit).firstOrNull { tail[it].isWhitespace() } ?: 0
            else -> 0
        }
        return "…" + tail.substring(cut).trim()
    }

    // ==================== Inline Reported Character-Name Validation ====================

    fun isCountryName(text: String): Boolean = text.trim().lowercase(Locale.ROOT) in COUNTRY_NAMES

    /**
     * Validate inline `(src, target)` character names reported by batch LLMs during Browse & Translate.
     * Enforces shape rules, country exclusion, dictionary/known deduplication, and dual presence in source + translation.
     */
    fun checkReportedNames(
        reported: List<ReportedNamePair>,
        sourceAndTranslations: List<Pair<String, String>>,
        userGlossarySourcesLower: Set<String>,
        knownNameFormsLower: Set<String>,
        maxAccepted: Int = 30
    ): List<ReaderNameEntry> {
        if (reported.isEmpty() || sourceAndTranslations.isEmpty() || maxAccepted <= 0) return emptyList()
        val seenLower = HashSet<String>()
        val accepted = mutableListOf<ReaderNameEntry>()
        for ((rawSrc, rawTarget) in reported) {
            if (accepted.size >= maxAccepted) break
            val src = rawSrc.trim()
            val target = rawTarget.trim()
            if (!isValidInlineNameShape(src, target)) continue
            val lower = src.lowercase(Locale.ROOT)
            if (lower in userGlossarySourcesLower || lower in knownNameFormsLower) continue
            if (!seenLower.add(lower)) continue
            if (isCountryName(src)) continue

            val holders = sourceAndTranslations.mapNotNull { (input, output) ->
                if (output.isBlank()) null else findFormInSource(input, src)?.let { actualForm -> actualForm to output }
            }
            if (holders.isEmpty()) continue
            if (holders.none { (_, output) -> output.contains(target, ignoreCase = true) }) continue

            val canonicalStem = holders.map { it.first }.let { forms ->
                forms.firstOrNull { it == src } ?: src
            }
            val surfaces = (holders.map { it.first } + src).distinct()
            val key = canonicalStem.lowercase(Locale.ROOT)
            accepted.add(
                ReaderNameEntry(
                    key = key,
                    stem = canonicalStem,
                    surfaces = surfaces,
                    target = target,
                    gender = "unknown"
                )
            )
        }
        return accepted
    }

    private fun isValidInlineNameShape(src: String, target: String): Boolean {
        if (src.length < 2 || src.length > NAME_MAX_CHARS) return false
        if (target.isEmpty() || target.length > NAME_MAX_CHARS) return false
        if (src.none { it.isLetter() } || target.none { it.isLetter() }) return false
        if (SENTENCE_PUNCTUATION.containsMatchIn(src) || SENTENCE_PUNCTUATION.containsMatchIn(target)) return false
        if (src.split(Regex("\\s+")).size > NAME_MAX_WORDS) return false
        val firstLetter = src.first { it.isLetter() }
        if (firstLetter.isLowerCase()) return false
        if (src.equals(target, ignoreCase = true)) return false
        return true
    }

    /**
     * Find [name] inside [text], checking exact case first and falling back to case-insensitive matching
     * (for ALL-CAPS comic bubbles), enforcing Latin word boundaries on both ends.
     */
    fun findFormInSource(text: String, name: String): String? {
        if (text.isEmpty() || name.isEmpty()) return null
        for (ignoreCase in listOf(false, true)) {
            var from = 0
            while (from <= text.length - name.length) {
                val idx = text.indexOf(name, from, ignoreCase)
                if (idx < 0) break
                val end = idx + name.length
                val leftOk = idx == 0 || !(isLatinWordChar(text[idx - 1]) && isLatinWordChar(name.first()))
                val rightOk = end == text.length || !(isLatinWordChar(text[end]) && isLatinWordChar(name.last()))
                if (leftOk && rightOk) {
                    return text.substring(idx, end)
                }
                from = idx + 1
            }
        }
        return null
    }

    // ==================== Whole-Chapter Name Extraction & Validation ====================

    /**
     * Parse whole-chapter character-name extraction JSON (`{"names": [...]}` or `[...]`),
     * falling back to a brace-balanced object scanner if the outer JSON container is truncated.
     */
    fun parseChapterNamesJson(rawContent: String): List<RawChapterName> {
        val cleaned = LlmTranslationSupport.normalizeLlmJsonText(rawContent, expectedArrayKey = "names")
        return try {
            val element = parseFirstJsonElement(cleaned)
            val array: JsonArray = when {
                element.isJsonArray -> element.asJsonArray
                element.isJsonObject -> element.asJsonObject.get("names")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
                else -> JsonArray()
            }
            array.filter { it.isJsonObject }.map { toRawChapterName(it.asJsonObject) }
        } catch (_: Exception) {
            parseChapterNamesLenient(rawContent)
        }
    }

    private fun parseFirstJsonElement(text: String): JsonElement {
        val pairs = listOf('{' to '}', '[' to ']').sortedBy { (open, _) ->
            text.indexOf(open).let { if (it < 0) text.length else it }
        }
        for ((open, close) in pairs) {
            val start = text.indexOf(open)
            val end = text.lastIndexOf(close)
            if (start >= 0 && end > start) {
                try {
                    val parsed = LlmTranslationSupport.gson.fromJson(text.substring(start, end + 1), JsonElement::class.java)
                    if (parsed != null) return parsed
                } catch (_: Exception) {
                    // Try next delimiter pair
                }
            }
        }
        throw IllegalArgumentException("No valid JSON element found")
    }

    private fun parseChapterNamesLenient(content: String): List<RawChapterName> {
        val result = mutableListOf<RawChapterName>()
        var from = 0
        while (true) {
            val start = NAME_OBJECT_START.find(content, from)?.range?.first ?: break
            val end = findMatchingBrace(content, start)
            if (end < 0) break
            try {
                val el = LlmTranslationSupport.gson.fromJson(content.substring(start, end + 1), JsonElement::class.java)
                if (el != null && el.isJsonObject) {
                    result.add(toRawChapterName(el.asJsonObject))
                }
            } catch (_: Exception) {
                // Ignore malformed partial entry
            }
            from = end + 1
        }
        return result
    }

    private fun findMatchingBrace(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return i
            }
        }
        return -1
    }

    private fun toRawChapterName(obj: JsonObject): RawChapterName {
        fun str(key: String): String = obj.get(key)?.takeUnless { it.isJsonNull }?.let {
            if (it.isJsonPrimitive) it.asString else it.toString()
        }?.trim().orEmpty()

        fun strList(key: String): List<String> {
            val v = obj.get(key) ?: return emptyList()
            return when {
                v.isJsonArray -> v.asJsonArray.filter { it.isJsonPrimitive }.map { it.asString.trim() }.filter { it.isNotEmpty() }
                v.isJsonPrimitive -> listOf(v.asString.trim()).filter { it.isNotEmpty() }
                else -> emptyList()
            }
        }

        val genderRaw = str("gender").lowercase(Locale.ROOT)
        val gender = if (genderRaw == "male" || genderRaw == "female") genderRaw else "unknown"
        return RawChapterName(
            stem = str("stem"),
            surfaces = strList("surfaces"),
            gender = gender,
            target = str("target")
        )
    }

    /**
     * Validate and expand whole-chapter extracted character names against the chapter source segments.
     * Invalid or untransliterated entries are filtered out cleanly without extra round-trip API calls.
     */
    fun validateAndExpandChapterNames(
        rawItems: List<RawChapterName>,
        segmentTexts: List<String>,
        srcLang: String,
        targetLang: String,
        knownEntries: Collection<ReaderNameEntry> = emptyList()
    ): List<ReaderNameEntry> {
        if (rawItems.isEmpty() || segmentTexts.isEmpty()) return emptyList()
        val baseSrc = LangCodes.normalizeBaseLang(srcLang).ifEmpty { "en" }
        val baseTgt = LangCodes.normalizeBaseLang(targetLang).ifEmpty { "en" }
        val maxStemLen = DEFAULT_MAX_STEM_LEN[baseSrc] ?: 30
        val allText = segmentTexts.joinToString("\n")

        val expanded = expandShortForms(rawItems, baseSrc, baseTgt)
        val allForms = HashSet<String>()
        knownEntries.forEach { allForms.addAll(it.formsLongestFirst()) }
        expanded.forEach { item ->
            if (item.stem.isNotBlank()) allForms.add(item.stem.trim())
            item.surfaces.forEach { s -> if (s.isNotBlank()) allForms.add(s.trim()) }
        }

        data class ValidatedCandidate(
            val key: String,
            val stem: String,
            val surfaces: List<String>,
            val gender: String,
            var target: String,
            val firstSentence: String?
        )

        val candidates = mutableListOf<ValidatedCandidate>()
        for (item in expanded) {
            var stem = item.stem.trim()
            if (stem.isEmpty()) continue
            val isLatinStem = stem.any { isLatinLetter(it) }
            if (isLatinStem && LATIN_TITLE_PREFIX.containsMatchIn(stem)) {
                stem = LATIN_TITLE_PREFIX.replaceFirst(stem, "").trim()
            }
            val effectiveMaxLen = if (isLatinStem) 30 else maxStemLen
            if (stem.isEmpty() || stem.length > effectiveMaxLen) continue
            if (hasBadStemChar(stem, baseSrc, isLatinStem)) continue
            if (isCountryName(stem)) continue
            if (!containsNameForm(allText, stem)) continue

            val target = item.target.trim()
            if (target.isEmpty() || target.equals(stem, ignoreCase = true)) continue
            if (SENTENCE_PUNCTUATION.containsMatchIn(target)) continue
            if (checkTargetScript(target, baseTgt, stem) != null) continue

            val ignoreStemCase = stem.any { isLatinLetter(it) }
            val validSurfaces = item.surfaces
                .map { it.trim() }
                .filter { it.isNotEmpty() && containsNameForm(allText, it) && it.contains(stem, ignoreCase = ignoreStemCase) }
                .distinct()

            val forms = (validSurfaces + stem).distinct().sortedByDescending { it.length }
            val longerOtherForms = allForms.filter { it.contains(stem) && it !in forms }
            val firstSentence = segmentTexts.firstOrNull { seg ->
                val masked = maskForms(seg, longerOtherForms)
                forms.any { f -> containsNameForm(masked, f) }
            } ?: segmentTexts.firstOrNull { seg -> forms.any { f -> containsNameForm(seg, f) } }

            // Single-character stems require a recorded sentence to avoid rampant false-positive injection.
            if (stem.length == 1 && firstSentence.isNullOrBlank()) continue

            val normKey = normalizeNameKey(stem, baseSrc).lowercase(Locale.ROOT)
            candidates.add(
                ValidatedCandidate(
                    key = normKey,
                    stem = stem,
                    surfaces = validSurfaces,
                    gender = item.gender,
                    target = target,
                    firstSentence = firstSentence
                )
            )
        }

        // Align standalone English given-name translations with full-name translations when both exist.
        if (baseSrc == "en") {
            val byStem = candidates.associateBy { it.stem }
            for (full in candidates) {
                val words = full.stem.split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (words.size < 2) continue
                val parts = full.target.split(TARGET_SPLIT).filter { it.isNotEmpty() }
                if (parts.size != words.size) continue
                for ((word, part) in words.zip(parts)) {
                    val given = byStem[word] ?: continue
                    if (given.target != part && checkTargetScript(part, baseTgt, word) == null) {
                        given.target = part
                    }
                }
            }
        }

        val deduped = LinkedHashMap<String, ReaderNameEntry>()
        for (c in candidates) {
            val existing = deduped[c.key]
            if (existing == null) {
                deduped[c.key] = ReaderNameEntry(
                    key = c.key,
                    stem = c.stem,
                    surfaces = c.surfaces,
                    target = c.target,
                    gender = c.gender,
                    firstSentence = c.firstSentence
                )
            } else {
                deduped[c.key] = existing.copy(
                    surfaces = (existing.surfaces + c.surfaces).distinct()
                )
            }
        }
        return deduped.values.toList()
    }

    /**
     * Expand short forms that appear in [RawChapterName.surfaces] and are substrings/sub-words of full stems
     * (e.g. `鶴岡唯穂 -> 鹤冈唯穗` derives `唯穂 -> 唯穗`; `Mara Quinn -> 玛拉·奎因` derives `Mara -> 玛拉`).
     */
    fun expandShortForms(items: List<RawChapterName>, baseSrc: String, baseTgt: String): List<RawChapterName> {
        val stems = items.map { it.stem.trim() }.toMutableSet()
        val added = mutableListOf<RawChapterName>()
        for (item in items) {
            val stem = item.stem.trim()
            val isLatinStem = stem.any { isLatinLetter(it) }
            val fullTarget = item.target.trim()
            for (rawSurface in item.surfaces) {
                val s = rawSurface.trim()
                if (s.isEmpty() || s == stem || s in stems || !stem.contains(s)) continue
                if (isLatinStem && !Regex("(?<!\\S)${Regex.escape(s)}(?!\\S)").containsMatchIn(stem)) continue
                if (!isLatinStem && baseSrc in CJK_BASE_CODES && s.length < 2) continue
                val derivedTarget = derivePartTarget(stem, fullTarget, s, baseSrc, baseTgt, isLatinStem)
                if (derivedTarget.isNotEmpty()) {
                    stems.add(s)
                    added.add(
                        RawChapterName(
                            stem = s,
                            surfaces = listOf(s),
                            gender = item.gender,
                            target = derivedTarget
                        )
                    )
                }
            }
        }
        return items + added
    }

    internal fun derivePartTarget(
        fullStem: String,
        fullTarget: String,
        part: String,
        baseSrc: String,
        baseTgt: String,
        isLatinStem: Boolean = fullStem.any { isLatinLetter(it) }
    ): String {
        if (isLatinStem || baseSrc !in CJK_BASE_CODES) {
            val words = fullStem.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val partWords = part.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val sep = TARGET_SEPARATOR.find(fullTarget)
            val pieces = fullTarget.split(TARGET_SPLIT).filter { it.isNotEmpty() }
            if (sep == null || pieces.size != words.size || partWords.isEmpty()) return ""
            for (i in 0..(words.size - partWords.size)) {
                if (words.subList(i, i + partWords.size) == partWords) {
                    return pieces.subList(i, i + partWords.size).joinToString(sep.value)
                }
            }
            return ""
        }
        val isAllHan = { s: String -> s.isNotEmpty() && s.all { HAN_REGEX.matches(it.toString()) } }
        val isAllHangul = { s: String -> s.isNotEmpty() && s.all { it in '가'..'힣' } }
        val sourceCharAligned = isAllHan(fullStem) || (baseSrc == "ko" && isAllHangul(fullStem))
        if (baseTgt == "zh" && fullTarget.length == fullStem.length && sourceCharAligned && isAllHan(fullTarget)) {
            val start = fullStem.indexOf(part)
            return if (start >= 0) fullTarget.substring(start, start + part.length) else ""
        }
        return ""
    }

    /**
     * Normalize Korean affectionate suffix `이` following a batchim syllable (e.g. `별이 -> 별`, `지우 -> 지우`).
     */
    fun normalizeNameKey(stem: String, baseSrc: String): String {
        val s = stem.trim()
        if (baseSrc == "ko" && s.length >= 2 && s.endsWith("이") && hasKoreanBatchim(s[s.length - 2])) {
            return s.dropLast(1)
        }
        return s
    }

    private fun hasKoreanBatchim(ch: Char): Boolean = ch in '가'..'힣' && (ch.code - 0xAC00) % 28 != 0

    /**
     * Validate whether [rawTarget] conforms to the expected writing system of [baseTgt].
     * Returns null when valid, or a diagnostic reason when rejected.
     */
    fun checkTargetScript(rawTarget: String?, baseTgt: String, stem: String? = null): String? {
        var target = (rawTarget ?: "").trim()
        if (target.isEmpty()) return "empty target"
        val scriptRegex = TARGET_SCRIPT_REGEX[baseTgt]
        if (scriptRegex != null && stem != null) {
            if (STEM_INITIALS.containsMatchIn(stem)) {
                target = LATIN_INITIALS_PREFIX.replaceFirst(target, "").ifEmpty { target }
            }
            if (STEM_INNER_INITIAL.containsMatchIn(stem)) {
                target = TARGET_INNER_INITIAL.replace(target, "").trimEnd('·', '・', ' ').ifEmpty { target }
            }
            if (HYPHEN_REGEX.containsMatchIn(stem)) {
                target = HYPHEN_REGEX.replace(target, "").ifEmpty { target }
            }
        }
        if (scriptRegex != null) {
            return if (scriptRegex.matches(target)) null else "target script mismatch for $baseTgt"
        }
        if (baseTgt in LATIN_TARGET_CODES) {
            if (target.length > NAME_MAX_CHARS) return "target too long"
            for (word in target.split(' ')) {
                if (word.isEmpty()) continue
                if (!isLatinLetter(word[0]) || !word[0].isUpperCase()) return "target word not capitalized Latin"
                if (word.any { !(isLatinLetter(it) || it == '\'' || it == '’' || it == '.' || it == '-') }) {
                    return "target contains non-Latin characters"
                }
                if (word.split('-').any { it.isEmpty() }) return "target has empty hyphen part"
            }
            return null
        }
        if (CJK_CHAR_REGEX.containsMatchIn(target) || target.length > NAME_MAX_CHARS) {
            return "target script mismatch for $baseTgt"
        }
        return null
    }

    private fun hasBadStemChar(stem: String, baseSrc: String, isLatinStem: Boolean = stem.any { isLatinLetter(it) }): Boolean {
        val separators = if (!isLatinStem && baseSrc in CJK_BASE_CODES) NAME_SEPARATORS_CJK else NAME_SEPARATORS_LATIN
        for (ch in stem) {
            if (ch in separators) continue
            if (ch.isWhitespace() || isPunctuationOrSymbol(ch)) return true
        }
        return false
    }

    private fun isPunctuationOrSymbol(ch: Char): Boolean = when (Character.getType(ch).toByte()) {
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
        Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
        Character.OTHER_PUNCTUATION, Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL,
        Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL -> true
        else -> false
    }

    private fun latinFormRegex(form: String): Regex = latinFormRegexCache.getOrPut(form) {
        val before = if (isLatinWordChar(form.first())) "(?<![\\p{IsLatin}\\p{N}])" else ""
        val after = if (isLatinWordChar(form.last())) "(?![\\p{IsLatin}\\p{N}])" else ""
        Regex("$before${Regex.escape(form)}(?=$LATIN_HONORIFIC_SUFFIX$after)", RegexOption.IGNORE_CASE)
    }

    fun containsNameForm(text: String, form: String): Boolean {
        if (form.isEmpty() || text.isEmpty()) return false
        return if (form.any { isLatinLetter(it) }) {
            latinFormRegex(form).containsMatchIn(text)
        } else {
            text.contains(form)
        }
    }

    private fun maskForms(text: String, forms: Collection<String>): String {
        var masked = text
        for (form in forms.sortedByDescending { it.length }) {
            if (form.isEmpty()) continue
            masked = if (form.any { isLatinLetter(it) }) {
                latinFormRegex(form).replace(masked, "\u0000")
            } else {
                masked.replace(form, "\u0000")
            }
        }
        return masked
    }

    // ==================== Per-Segment Name Matching & Glossary Merging ====================

    /**
     * Match known chapter character names inside [text]:
     * - Longest surface/stem matched first with in-place masking (so "林晓雨" masks "晓雨");
     * - Latin word boundary enforcement (allowing attached CJK particles / Japanese honorifics);
     * - Automatic case-insensitive matching for ALL-CAPS / all-lowercase segments, emitting actual surface spelling;
     * - Hiragana <-> Katakana folding with strict Japanese particle/boundary guards.
     */
    fun matchNamesInText(text: String, entries: Collection<ReaderNameEntry>): List<ReaderNameMatch> {
        if (text.isBlank() || entries.isEmpty()) return emptyList()
        val formPairs = entries.flatMap { entry ->
            entry.formsLongestFirst().map { form -> form to entry }
        }.sortedByDescending { it.first.length }

        val ignoreCase = isSingleCaseText(text)
        val masked = StringBuilder(foldKana(text))
        val found = LinkedHashMap<String, ReaderNameMatch>()

        for ((form, entry) in formPairs) {
            val key = entry.key.ifEmpty { entry.stem.lowercase(Locale.ROOT) }
            if (form.length == 1 && (entry.firstSentence.isNullOrBlank() || !text.contains(entry.firstSentence.trim(), ignoreCase))) {
                continue
            }
            val foldedForm = foldKana(form)
            var from = 0
            while (from <= masked.length - foldedForm.length) {
                val idx = masked.indexOf(foldedForm, from, ignoreCase)
                if (idx < 0) break
                val end = idx + form.length
                if (hasAsciiLatin(form) && !atLatinWordBoundary(masked, idx, end)) {
                    from = idx + 1
                    continue
                }
                val actual = text.substring(idx, end)
                if (!actual.equals(form, ignoreCase) && !crossKanaBoundaryOk(text, idx, end, actual)) {
                    from = idx + 1
                    continue
                }
                val prev = found[key]
                if (prev == null) {
                    found[key] = ReaderNameMatch(entry, actual, listOf(actual))
                } else if (actual !in prev.matchedForms) {
                    found[key] = prev.copy(matchedForms = prev.matchedForms + actual)
                }
                for (i in idx until end) {
                    masked.setCharAt(i, '\u0000')
                }
                from = end
            }
        }
        return found.values.toList()
    }

    /**
     * Resolve the exact source surface forms to inject into a segment's glossary for a [ReaderNameMatch].
     */
    fun glossaryFormsForMatch(text: String, match: ReaderNameMatch): List<String> {
        val primary = if (text.contains(match.entry.stem)) match.entry.stem else match.primaryForm
        val foldedPrimary = foldKana(primary)
        return (listOf(primary) + match.matchedForms.filter { foldKana(it) == foldedPrimary }).distinct()
    }

    /**
     * Match known chapter names in [segmentText] and merge them with [userGlossary],
     * giving strict priority to [userGlossary] and deduplicating source keys.
     */
    fun buildSegmentGlossary(
        segmentText: String,
        userGlossary: List<Pair<String, String>>,
        glossaryIgnoreCase: Boolean,
        chapterNames: Collection<ReaderNameEntry>
    ): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        val seenKeys = HashSet<String>()
        fun normKey(s: String): String = if (glossaryIgnoreCase) s.trim().lowercase(Locale.ROOT) else s.trim()

        for ((src, tgt) in userGlossary) {
            if (src.isBlank() || tgt.isBlank()) continue
            if (seenKeys.add(normKey(src))) {
                result.add(src to tgt)
            }
        }

        val matches = matchNamesInText(segmentText, chapterNames)
        for (match in matches) {
            for (surface in glossaryFormsForMatch(segmentText, match)) {
                val k = surface.trim().lowercase(Locale.ROOT)
                val alreadyInUser = if (glossaryIgnoreCase) {
                    k in seenKeys
                } else {
                    userGlossary.any { it.first.trim().equals(surface.trim(), ignoreCase = true) } || surface.trim() in seenKeys
                }
                if (!alreadyInUser && seenKeys.add(normKey(surface))) {
                    result.add(surface to match.entry.target)
                }
            }
        }
        return result
    }

    /**
     * Deduplicate a batch-wide glossary list while preserving insertion priority (user glossary entries first).
     */
    fun deduplicateBatchGlossary(
        entries: List<Pair<String, String>>,
        ignoreCase: Boolean
    ): List<Pair<String, String>> {
        if (entries.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val deduped = mutableListOf<Pair<String, String>>()
        for ((src, tgt) in entries) {
            if (src.isBlank() || tgt.isBlank()) continue
            val key = if (ignoreCase) src.trim().lowercase(Locale.ROOT) else src.trim()
            if (seen.add(key)) {
                deduped.add(src to tgt)
            }
        }
        return deduped
    }

    internal fun foldKana(s: String): String {
        if (s.none { it in '\u3041'..'\u3096' }) return s
        val sb = StringBuilder(s.length)
        for (c in s) {
            sb.append(if (c in '\u3041'..'\u3096') (c.code + 0x60).toChar() else c)
        }
        return sb.toString()
    }

    private fun isHiragana(c: Char): Boolean = c in '\u3041'..'\u309F'
    private fun isKatakanaLetter(c: Char): Boolean = c in '\u30A1'..'\u30FA'

    private fun crossKanaBoundaryOk(text: String, start: Int, end: Int, actual: String): Boolean {
        val prev = if (start > 0) text[start - 1] else null
        val next = if (end < text.length) text[end] else null
        val afterNext = if (end + 1 < text.length) text[end + 1] else null
        if (actual.any { isHiragana(it) }) {
            if (prev != null && isHiragana(prev) && prev !in HIRAGANA_NAME_PREFIX_CHARS) return false
            if (next == null) return true
            if (next == 'ー' || next == 'っ') return afterNext == null || !isHiragana(afterNext)
            if (!isHiragana(next)) return true
            if (next in SMALL_VOWELS) return true
            HIRAGANA_HONORIFICS.firstOrNull { text.startsWith(it, end) }?.let { honorific ->
                return (actual + honorific) !in HONORIFIC_COLLOCATIONS
            }
            if (actual.length <= 2) return false
            if (next == 'が') return afterNext == null || afterNext !in "らりるれろっ"
            return next in HIRAGANA_PARTICLES
        }
        if (actual.any { isKatakanaLetter(it) }) {
            val leftOk = prev == null || (!isKatakanaLetter(prev) && prev != 'ー')
            val rightOk = when {
                next == null -> true
                next == 'ー' -> afterNext == null || !isKatakanaLetter(afterNext)
                else -> !isKatakanaLetter(next)
            }
            return leftOk && rightOk
        }
        return true
    }

    private fun isSingleCaseText(text: String): Boolean {
        var hasUpper = false
        var hasLower = false
        for (c in text) {
            if (c.isUpperCase()) hasUpper = true else if (c.isLowerCase()) hasLower = true
            if (hasUpper && hasLower) return false
        }
        return hasUpper || hasLower
    }

    private fun hasAsciiLatin(s: String): Boolean = s.any { it in 'A'..'Z' || it in 'a'..'z' }

    private fun isLatinLetter(c: Char): Boolean =
        c.isLetter() && Character.UnicodeScript.of(c.code) == Character.UnicodeScript.LATIN

    private fun isLatinWordChar(c: Char): Boolean = c.isDigit() || isLatinLetter(c)

    private fun atLatinWordBoundary(s: CharSequence, start: Int, end: Int): Boolean {
        val leftOk = !isLatinWordChar(s[start]) || start == 0 || !isLatinWordChar(s[start - 1])
        val rightOk = !isLatinWordChar(s[end - 1]) || end >= s.length || !isLatinWordChar(s[end])
        return leftOk && rightOk
    }

    // ==================== Output Cleanup, Leak Detection, LazyEcho & NeighborCheck ====================

    /**
     * Sanitize a single translated segment: strip BOM, leaked `<think>` blocks, `>>> ` markers,
     * and echoed `[p1-2]` segment tags (when not present in [source]).
     */
    fun cleanTranslationOutput(raw: String, source: String): String {
        var out = LlmTranslationSupport.stripBomAndThinkingBlocks(raw).trim()
        if (out.startsWith(">>> ") && !source.trim().startsWith(">>>")) {
            out = out.removePrefix(">>> ").trim()
        }
        if (LEADING_SEG_ID_REGEX.containsMatchIn(out) && !LEADING_SEG_ID_REGEX.containsMatchIn(source.trim())) {
            out = LEADING_SEG_ID_REGEX.replaceFirst(out, "").trim()
        }
        return out
    }

    fun looksLikeCommentary(output: String, source: String): Boolean {
        if (COMMENTARY_PREFIX_REGEX.containsMatchIn(output) && !COMMENTARY_PREFIX_REGEX.containsMatchIn(source.trim())) {
            return true
        }
        if (output.contains("\nNote:", ignoreCase = true) && !source.contains("Note:", ignoreCase = true)) {
            return true
        }
        return false
    }

    fun looksLikeContextLeak(output: String, source: String): Boolean {
        if (CONTEXT_HEADER_LEAK_REGEX.containsMatchIn(output) && !CONTEXT_HEADER_LEAK_REGEX.containsMatchIn(source)) {
            return true
        }
        if (EMBEDDED_SEG_ID_REGEX.containsMatchIn(output) && !EMBEDDED_SEG_ID_REGEX.containsMatchIn(source)) {
            return true
        }
        val srcTrim = source.trim()
        if (srcTrim.length <= 8 && output.length > maxOf(100, srcTrim.length * 12)) {
            return true
        }
        return false
    }

    /**
     * Script-aware check for whether an LLM lazily echoed a substantive batch untranslated (> 60% unchanged across >= 4 long segments).
     * Safe under `sourceLang = "auto"` and mixed-script comic pages (e.g. English SFX or Kanji names).
     */
    fun isLazyEchoBatch(
        sources: List<String>,
        outputs: List<String>,
        srcLang: String,
        targetLang: String
    ): Boolean {
        if (sources.size != outputs.size || sources.size < 4) return false
        val baseSrc = LangCodes.normalizeBaseLang(srcLang)
        val baseTgt = LangCodes.normalizeBaseLang(targetLang)
        if (baseSrc.isNotEmpty() && baseSrc == baseTgt) {
            return false
        }

        var substantive = 0
        var unchanged = 0
        for (i in sources.indices) {
            val src = sources[i].trim()
            if (!isSubstantiveForeignSegment(src, baseTgt)) continue
            substantive++
            val cleaned = cleanTranslationOutput(outputs[i], src)
            if (cleaned == src) {
                unchanged++
            }
        }
        return substantive >= 4 && unchanged * 5 > substantive * 3
    }

    private fun isSubstantiveForeignSegment(text: String, baseTgt: String): Boolean {
        if (text.length < 4) return false
        val hanCount = HAN_REGEX.findAll(text).count()
        val kanaCount = KANA_REGEX.findAll(text).count()
        val hangulCount = HANGUL_REGEX.findAll(text).count()
        val latinCount = text.count { isLatinLetter(it) }
        val otherLetters = text.count { it.isLetter() && !isCjkChar(it) && !isLatinLetter(it) }

        return when (baseTgt) {
            "zh" -> kanaCount >= 3 || hangulCount >= 4 || (latinCount >= 10 && text.contains(' ')) || otherLetters >= 8
            "ja" -> hangulCount >= 4 || (latinCount >= 10 && text.contains(' ')) || (hanCount >= 6 && kanaCount == 0) || otherLetters >= 8
            "ko" -> hanCount >= 4 || kanaCount >= 3 || (latinCount >= 10 && text.contains(' ')) || otherLetters >= 8
            in LATIN_TARGET_CODES -> (hanCount + kanaCount + hangulCount) >= 4 || otherLetters >= 8 ||
                (latinCount >= 10 && text.contains(' ') && text.length >= 12)
            else -> (hanCount + kanaCount + hangulCount) >= 4 || (latinCount >= 10 && text.contains(' '))
        }
    }

    // ==================== Short-Segment Neighbor Plagiarism Check ====================

    private const val NEIGHBOR_MAX_SOURCE_ALNUM = 4
    private const val NEIGHBOR_MIN_COMPARE_LEN = 4
    private const val NEIGHBOR_SIMILARITY_THRESHOLD = 0.6
    private const val NEIGHBOR_MIN_LENGTH_RATIO = 0.8

    private fun normalizeAlnum(text: String): String = text.filter { Character.isLetterOrDigit(it) }

    /**
     * Check whether a short segment's translation is suspiciously inflated and should be held back
     * until Part completion to verify it did not copy an adjacent bubble.
     */
    fun isNeighborCopySuspect(source: String, output: String): Boolean {
        val src = normalizeAlnum(source)
        val out = normalizeAlnum(output)
        return src.length <= NEIGHBOR_MAX_SOURCE_ALNUM &&
            out.length >= maxOf(NEIGHBOR_MIN_COMPARE_LEN, 2 * src.length + 1) &&
            !out.equals(src, ignoreCase = true)
    }

    /**
     * Check whether a suspect short segment's [output] plagiarized either [neighborOutput] or [neighborSource].
     */
    fun copiesNeighbor(
        source: String,
        output: String,
        neighborSource: String,
        neighborOutput: String
    ): Boolean {
        val normSrc = normalizeAlnum(source)
        val normNeighborSrc = normalizeAlnum(neighborSource)
        if (normSrc.equals(normNeighborSrc, ignoreCase = true)) return false
        if (normNeighborSrc.length <= normSrc.length) return false
        val outNorm = normalizeAlnum(output).lowercase(Locale.ROOT)
        return isPlagiarizedText(outNorm, normalizeAlnum(neighborOutput).lowercase(Locale.ROOT)) ||
            isPlagiarizedText(outNorm, normNeighborSrc.lowercase(Locale.ROOT))
    }

    private fun isPlagiarizedText(suspectOut: String, reference: String): Boolean {
        if (suspectOut.length < NEIGHBOR_MIN_COMPARE_LEN || reference.length < NEIGHBOR_MIN_COMPARE_LEN) {
            return false
        }
        return suspectOut == reference ||
            suspectOut.contains(reference) ||
            (suspectOut.length >= NEIGHBOR_MIN_LENGTH_RATIO * reference.length &&
                bigramDiceSimilarity(suspectOut, reference) >= NEIGHBOR_SIMILARITY_THRESHOLD)
    }

    private fun bigramDiceSimilarity(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val x = a.windowed(2)
        val y = b.windowed(2)
        val counts = y.groupingBy { it }.eachCount().toMutableMap()
        var common = 0
        for (gram in x) {
            val left = counts[gram] ?: 0
            if (left > 0) {
                common++
                counts[gram] = left - 1
            }
        }
        return 2.0 * common / (x.size + y.size)
    }
}
