package com.wdr.readestx6d.engine

/**
 * Two-pass author extractor & normalizer for Chinese/Japanese/Western ebook libraries.
 *
 * Pass 1: Parses explicit filename patterns first, prioritizing:
 *   - `书名 (【国籍】作者名)` / `书名（[国籍]作者名）` / `书名 (作者名)`
 *   - `书名【国籍】作者名` / `书名[国籍]作者名`
 *   (Automatically ignores non-author parenthesized tags like `(2020版)`, `(全集)`, `(Z-Library)`.)
 *
 * Pass 2: Falls back to embedded book metadata author (`dc:creator`, etc.) when the filename
 *   does not carry an explicit author pattern.
 *
 * Finally normalizes nationality prefixes (`【日】`, `[美]`, `(英)`), role suffixes (`著`, `译`),
 * middle-dot variants (`•`/`・`/`·`), and secondary co-authors/translators so books by the same
 * author consistently merge into a single Author Folder.
 */
object AuthorParser {

    // Matches trailing "(...)" or "（...）" in a filename stem (supports multiple trailing parens)
    private val TRAILING_PAREN_REGEX = Regex("""[（(]\s*([^()（）]{1,60}?)\s*[）)]\s*$""")

    // Matches inline nationality tag without parens: e.g. "七个证人【日】西村京太郎"
    private val INLINE_NATIONALITY_REGEX =
        Regex("""[\[【〔]\s*([^\]】〕]{1,6})\s*[\]】〕]\s*([^\s()（）【】\[\]〔〕]{2,36})\s*$""")

    // Leading nationality prefix inside an author string: 【日】, [美], (英), 〔法〕, <德>, 日/, 美·
    private val LEADING_NATIONALITY_REGEX =
        Regex("""^(?:[\[【〔(（<]\s*[中中美日英法德俄苏意西澳加韩印古希腊奥捷波荷瑞丹挪比葡巴阿墨新马泰越台港清民国唐宋元明汉秦晋魏隋\p{L}]{1,6}\s*[\]】〕)）>]\s*)+""")

    // Non-author parenthesized tags to ignore in Pass 1 (edition, source, format, volume, year)
    private val NON_AUTHOR_TAG_REGEX = Regex(
        """^(?:z-?lib(?:rary)?|calibre|kindle|epub|pdf|txt|mobi|azw3?|精校版?|校对版?|完整版?|典藏版?|修订版?|插图版?|珍藏版?|全集|全本|合集|套装|未删减版?|无删减版?|出书版?|实体版?|完结|番外|特典|短篇集?|第?\d+[卷册部集期]?|\d{4}版?|\d+本)$""",
        RegexOption.IGNORE_CASE
    )

    // Trailing role markers ("著", "编著", "原著", "作品", "文", "绘", "译"...)
    private val TRAILING_ROLE_REGEX = Regex("""[\s/·•,，]+(?:原?著|编著|主编|编|作者|作|文|绘|图|译|翻译|校译|整理|等)$""")

    // Separators between primary author and translator / illustrator / co-author
    private val SECONDARY_SPLIT_REGEX = Regex("""\s*(?:[,，;；/、|]|(?:\s+(?:著|文|作)\s+))\s*""")

    /**
     * Two-pass resolution:
     * 1. Try filename pattern (`书名 (【国籍】作者名)` / `书名 (作者名)` / `书名【国籍】作者名`).
     * 2. Fall back to embedded metadata author.
     */
    fun resolveAuthor(filenameOrTitle: String?, metadataAuthor: String?): String {
        val fromFilename = extractFromFilename(filenameOrTitle)
        if (fromFilename.isNotEmpty()) {
            return fromFilename
        }
        return normalizeAuthor(metadataAuthor)
    }

    /**
     * Pass 1: Extract & normalize author from a filename like `占星术杀人魔法 (【日】岛田庄司) .epub`.
     */
    fun extractFromFilename(rawFilename: String?): String {
        if (rawFilename.isNullOrBlank()) return ""
        var stem = stripFileExtension(rawFilename).trim()
        if (stem.isEmpty()) return ""

        // Peel trailing parenthesized segments (handles e.g. "书名 (【日】作者) (Z-Library)")
        var guard = 0
        while (guard++ < 4) {
            val match = TRAILING_PAREN_REGEX.find(stem) ?: break
            val inside = match.groupValues[1].trim()
            val candidate = normalizeAuthor(inside)
            if (candidate.isNotEmpty() && !isNonAuthorTag(inside) && !isNonAuthorTag(candidate)) {
                return candidate
            }
            stem = stem.substring(0, match.range.first).trim()
        }

        // Check inline nationality pattern: e.g. "七个证人【日】西村京太郎"
        val inlineMatch = INLINE_NATIONALITY_REGEX.find(stem)
        if (inlineMatch != null) {
            val tag = inlineMatch.groupValues[1].trim()
            val after = inlineMatch.groupValues[2].trim()
            if (!isNonAuthorTag(tag) && after.isNotEmpty()) {
                val candidate = normalizeAuthor(after)
                if (candidate.isNotEmpty() && !isNonAuthorTag(candidate)) {
                    return candidate
                }
            }
        }

        return ""
    }

    /**
     * Pass 2 / Unified Normalizer: cleans nationality tags, punctuation, role suffixes,
     * and secondary translators/illustrators so the same author always maps to one key.
     */
    fun normalizeAuthor(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var s = raw.trim()
            .replace('\u3000', ' ')
            .replace(Regex("""\s+"""), " ")

        // Remove common "作者：" / "Author:" prefix
        s = s.replace(Regex("""^(?:作者|Author|By)\s*[:：]\s*""", RegexOption.IGNORE_CASE), "").trim()

        // Take primary author when multiple names/translators/illustrators are listed
        val parts = SECONDARY_SPLIT_REGEX.split(s).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isNotEmpty()) {
            // Prefer first non-translator segment
            s = parts.firstOrNull { !it.endsWith("译") && !it.endsWith("绘") && !it.endsWith("图") }
                ?: parts.first()
        }

        // Strip leading nationality brackets: 【日】, [美], (英), 〔法〕
        s = LEADING_NATIONALITY_REGEX.replace(s, "").trim()

        // Strip stray surrounding brackets if the whole segment was wrapped
        s = s.trim('(', ')', '（', '）', '[', ']', '【', '】', ' ', '\t')

        // Strip trailing role suffixes like " 著", "编著", "译"
        var prev: String
        do {
            prev = s
            s = TRAILING_ROLE_REGEX.replace(s, "").trim()
        } while (s != prev && s.isNotEmpty())

        // Also strip tightly attached trailing "著" / "编著" when length >= 3 (e.g. "岛田庄司著")
        if (s.length >= 4 && s.endsWith("编著")) {
            s = s.dropLast(2).trim()
        } else if (s.length >= 3 && s.endsWith("著") && !s.endsWith("名著")) {
            s = s.dropLast(1).trim()
        }

        // Normalize middle dots (•, ・, ‧, ． -> ·) and remove spaces around middle dot
        s = s.replace(Regex("""\s*[•・‧．·]\s*"""), "·").trim()

        if (s.isEmpty() || isNonAuthorTag(s) || s.equals("unknown", ignoreCase = true) || s == "未知" || s == "佚名") {
            return if (s == "佚名") "佚名" else ""
        }
        return s
    }

    private fun isNonAuthorTag(text: String): Boolean {
        val clean = text.trim().trim('[', ']', '【', '】', '(', ')', '（', '）')
        if (clean.isEmpty()) return true
        if (NON_AUTHOR_TAG_REGEX.matches(clean)) return true
        if (clean.all { it.isDigit() || it == '.' || it == '-' || it == '_' }) return true
        if (clean.contains("精排") || clean.contains("校对") || clean.contains("更新") || clean.contains("制作")) {
            return true
        }
        return false
    }

    private fun stripFileExtension(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        return base.replace(Regex("""\.(?:fb2\.zip|epub|txt|pdf|cbz|fb2|fbz|mobi|azw3?|zip)$""", RegexOption.IGNORE_CASE), "")
    }
}
