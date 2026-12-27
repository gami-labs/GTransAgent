package net.gtransagent.internal

import java.util.Locale

/**
 * Language code normalization and display-name mapping utilities for prompts and cache keys.
 */
object LangCodes {

    private val SIMPLIFIED_CHINESE_CODES = setOf(
        "zh_hans", "zh_cn", "zh_sg", "zh_chs", "zh_hans_cn", "zh_hans_sg"
    )

    private val TRADITIONAL_CHINESE_CODES = setOf(
        "zh_hant", "zh_tw", "zh_hk", "zh_mo", "zh_cht", "zh_hant_tw", "zh_hant_hk", "zh_hant_mo"
    )

    private val LEGACY_CODE_ALIASES = mapOf(
        "in" to "id",
        "iw" to "he",
        "ji" to "yi",
        "fil" to "tl"
    )

    val langCodes: Map<String, String> = mapOf(
        "ab" to "Abkhazian",
        "aa" to "Afar",
        "af" to "Afrikaans",
        "ak" to "Akan",
        "sq" to "Albanian",
        "am" to "Amharic",
        "ar" to "Arabic",
        "an" to "Aragonese",
        "hy" to "Armenian",
        "as" to "Assamese",
        "av" to "Avaric",
        "ae" to "Avestan",
        "ay" to "Aymara",
        "az" to "Azerbaijani",
        "bm" to "Bambara",
        "ba" to "Bashkir",
        "eu" to "Basque",
        "be" to "Belarusian",
        "bn" to "Bengali",
        "bi" to "Bislama",
        "bs" to "Bosnian",
        "br" to "Breton",
        "bg" to "Bulgarian",
        "my" to "Burmese",
        "ca" to "Catalan",
        "ch" to "Chamorro",
        "ce" to "Chechen",
        "ny" to "Chichewa",
        "zh" to "Chinese",
        "zh-CN" to "Simplified Chinese",
        "zh-TW" to "Traditional Chinese",
        "zh_Hans" to "Simplified Chinese",
        "zh_Hant" to "Traditional Chinese",
        "cv" to "Chuvash",
        "kw" to "Cornish",
        "co" to "Corsican",
        "cr" to "Cree",
        "hr" to "Croatian",
        "cs" to "Czech",
        "da" to "Danish",
        "dv" to "Divehi",
        "nl" to "Dutch",
        "dz" to "Dzongkha",
        "en" to "English",
        "eo" to "Esperanto",
        "et" to "Estonian",
        "ee" to "Ewe",
        "fo" to "Faroese",
        "fj" to "Fijian",
        "fi" to "Finnish",
        "fr" to "French",
        "ff" to "Fula",
        "gl" to "Galician",
        "ka" to "Georgian",
        "de" to "German",
        "el" to "Greek",
        "gn" to "Guaraní",
        "gu" to "Gujarati",
        "ht" to "Haitian Creole",
        "ha" to "Hausa",
        "he" to "Hebrew",
        "hz" to "Herero",
        "hi" to "Hindi",
        "ho" to "Hiri Motu",
        "hu" to "Hungarian",
        "is" to "Icelandic",
        "io" to "Ido",
        "ig" to "Igbo",
        "id" to "Indonesian",
        "ie" to "Interlingue",
        "iu" to "Inuktitut",
        "ik" to "Inupiaq",
        "ga" to "Irish",
        "it" to "Italian",
        "ja" to "Japanese",
        "jv" to "Javanese",
        "kl" to "Kalaallisut",
        "kn" to "Kannada",
        "kr" to "Kanuri",
        "ks" to "Kashmiri",
        "kk" to "Kazakh",
        "km" to "Khmer",
        "ki" to "Kikuyu",
        "rw" to "Kinyarwanda",
        "ky" to "Kyrgyz",
        "kv" to "Komi",
        "kg" to "Kongo",
        "ko" to "Korean",
        "ku" to "Kurdish",
        "kj" to "Kwanyama",
        "la" to "Latin",
        "lb" to "Luxembourgish",
        "lg" to "Luganda",
        "li" to "Limburgish",
        "ln" to "Lingala",
        "lo" to "Lao",
        "lt" to "Lithuanian",
        "lv" to "Latvian",
        "gv" to "Manx",
        "mk" to "Macedonian",
        "mg" to "Malagasy",
        "ms" to "Malay",
        "ml" to "Malayalam",
        "mt" to "Maltese",
        "mi" to "Māori",
        "mr" to "Marathi",
        "mh" to "Marshallese",
        "mn" to "Mongolian",
        "na" to "Nauru",
        "nv" to "Navajo",
        "nd" to "Northern Ndebele",
        "ne" to "Nepali",
        "ng" to "Ndonga",
        "nb" to "Norwegian Bokmål",
        "nn" to "Norwegian Nynorsk",
        "no" to "Norwegian",
        "ii" to "Nuosu",
        "nr" to "Southern Ndebele",
        "oc" to "Occitan",
        "oj" to "Ojibwe",
        "cu" to "Old Church Slavonic",
        "om" to "Oromo",
        "or" to "Oriya",
        "os" to "Ossetian",
        "pa" to "Panjabi",
        "pi" to "Pāli",
        "fa" to "Persian",
        "pl" to "Polish",
        "ps" to "Pashto",
        "pt" to "Portuguese",
        "qu" to "Quechua",
        "rm" to "Romansh",
        "rn" to "Kirundi",
        "ro" to "Romanian",
        "ru" to "Russian",
        "sa" to "Sanskrit",
        "sc" to "Sardinian",
        "sd" to "Sindhi",
        "se" to "Northern Sami",
        "sm" to "Samoan",
        "sg" to "Sango",
        "sr" to "Serbian",
        "gd" to "Scottish Gaelic",
        "sn" to "Shona",
        "si" to "Sinhala",
        "sk" to "Slovak",
        "sl" to "Slovenian",
        "so" to "Somali",
        "st" to "Southern Sotho",
        "es" to "Spanish",
        "su" to "Sundanese",
        "sw" to "Swahili",
        "ss" to "Swati",
        "sv" to "Swedish",
        "ta" to "Tamil",
        "te" to "Telugu",
        "tg" to "Tajik",
        "th" to "Thai",
        "ti" to "Tigrinya",
        "bo" to "Tibetan",
        "tk" to "Turkmen",
        "tl" to "Tagalog",
        "tn" to "Tswana",
        "to" to "Tonga",
        "tr" to "Turkish",
        "ts" to "Tsonga",
        "tt" to "Tatar",
        "tw" to "Twi",
        "ty" to "Tahitian",
        "ug" to "Uyghur",
        "uk" to "Ukrainian",
        "ur" to "Urdu",
        "uz" to "Uzbek",
        "ve" to "Venda",
        "vi" to "Vietnamese",
        "vo" to "Volapük",
        "wa" to "Walloon",
        "cy" to "Welsh",
        "wo" to "Wolof",
        "fy" to "Western Frisian",
        "xh" to "Xhosa",
        "yi" to "Yiddish",
        "yo" to "Yoruba",
        "za" to "Zhuang",
        "zu" to "Zulu"
    )

    private val lowerCaseLookup: Map<String, String> = langCodes.entries.associate { (k, v) ->
        k.lowercase(Locale.ROOT).replace('-', '_') to v
    }

    /**
     * Check whether the given language code denotes Simplified Chinese (case- and separator-insensitive).
     */
    fun isSimplifiedChinese(code: String): Boolean {
        val norm = code.trim().lowercase(Locale.ROOT).replace('-', '_')
        return norm in SIMPLIFIED_CHINESE_CODES || norm.startsWith("zh_hans")
    }

    /**
     * Check whether the given language code denotes Traditional Chinese (case- and separator-insensitive).
     */
    fun isTraditionalChinese(code: String): Boolean {
        val norm = code.trim().lowercase(Locale.ROOT).replace('-', '_')
        return norm in TRADITIONAL_CHINESE_CODES || norm.startsWith("zh_hant")
    }

    /**
     * Normalize a language code into a canonical key preserving Simplified vs Traditional Chinese distinction
     * (e.g. "zh_CN"/"zh-Hans" -> "zh-Hans", "zh_HK"/"zh-TW" -> "zh-Hant", "ko_KR" -> "ko", "in" -> "id").
     * Returns "auto" when blank or "auto".
     */
    fun normalizeLangKey(code: String): String {
        val trimmed = code.trim()
        if (trimmed.isEmpty() || trimmed.equals("auto", ignoreCase = true)) {
            return "auto"
        }
        if (isSimplifiedChinese(trimmed)) return "zh-Hans"
        if (isTraditionalChinese(trimmed)) return "zh-Hant"
        val primary = trimmed.lowercase(Locale.ROOT).replace('-', '_').substringBefore('_')
        if (primary == "zh") return "zh"
        return LEGACY_CODE_ALIASES[primary] ?: primary
    }

    /**
     * Collapse a language code to its base ISO family code ("zh", "ja", "ko", "en", etc.),
     * returning "" when blank or "auto".
     */
    fun normalizeBaseLang(code: String): String {
        val key = normalizeLangKey(code)
        if (key == "auto") return ""
        if (key.startsWith("zh")) return "zh"
        return key
    }

    /**
     * Resolve a human-readable English language name for LLM prompts.
     * Distinguishes "Simplified Chinese" and "Traditional Chinese" regardless of case or hyphen/underscore format,
     * and falls back to primary subtag lookup for regional tags (e.g. "ko-KR" -> "Korean", "en_US" -> "English").
     */
    fun langCodeToName(code: String): String {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.equals("auto", ignoreCase = true)) return "Auto"
        if (isSimplifiedChinese(trimmed)) return "Simplified Chinese"
        if (isTraditionalChinese(trimmed)) return "Traditional Chinese"

        val underscored = trimmed.lowercase(Locale.ROOT).replace('-', '_')
        lowerCaseLookup[underscored]?.let { return it }

        val primary = underscored.substringBefore('_')
        val aliased = LEGACY_CODE_ALIASES[primary] ?: primary
        return lowerCaseLookup[aliased] ?: langCodes[trimmed] ?: trimmed
    }

    /**
     * Uppercase the first character of a language name using Locale.ROOT, safely handling empty strings.
     */
    fun langNameUppercase(origin: String): String {
        if (origin.isEmpty()) return ""
        return origin.substring(0, 1).uppercase(Locale.ROOT) + origin.substring(1)
    }
}
