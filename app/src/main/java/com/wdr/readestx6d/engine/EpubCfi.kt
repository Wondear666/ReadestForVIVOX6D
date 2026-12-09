package com.wdr.readestx6d.engine

/**
 * Readest / foliate-js compatible EPUB CFI builder and parser.
 */
object EpubCfi {

    data class ParsedCfi(
        val spineIndex: Int,
        val paragraphIndex: Int,
        val charOffset: Int,
        val endParagraphIndex: Int? = null,
        val endCharOffset: Int? = null
    )

    private val ASSERTION_REGEX = Regex("""\[(?:[^\]^]|\^.)*]""")
    private val STEP_REGEX = Regex("""/(\d+)""")
    private val CHAR_OFFSET_REGEX = Regex(""":(\d+)$""")

    /**
     * Builds a single-point CFI:
     * `epubcfi(/6/{(spineIndex+1)*2}!/4/{(paragraphIndex+1)*2}/1:{charOffset})`
     */
    fun buildChapterCharCfi(spineIndex: Int, paragraphIndex: Int, charOffset: Int): String {
        val spineStep = (spineIndex.coerceAtLeast(0) + 1) * 2
        val paraStep = (paragraphIndex.coerceAtLeast(0) + 1) * 2
        val safeChar = charOffset.coerceAtLeast(0)
        return "epubcfi(/6/$spineStep!/4/$paraStep/1:$safeChar)"
    }

    /**
     * Builds a standard range CFI:
     * `epubcfi(/6/{(spineIndex+1)*2}!/4,/{(startPara+1)*2}/1:{startChar},/{(endPara+1)*2}/1:{endChar})`
     */
    fun buildRangeCfi(
        spineIndex: Int,
        startPara: Int,
        startChar: Int,
        endPara: Int,
        endChar: Int
    ): String {
        val spineStep = (spineIndex.coerceAtLeast(0) + 1) * 2
        val startParaStep = (startPara.coerceAtLeast(0) + 1) * 2
        val endParaStep = (endPara.coerceAtLeast(0) + 1) * 2
        val safeStartChar = startChar.coerceAtLeast(0)
        val safeEndChar = endChar.coerceAtLeast(0)
        return "epubcfi(/6/$spineStep!/4,/$startParaStep/1:$safeStartChar,/$endParaStep/1:$safeEndChar)"
    }

    /**
     * Parses both single-point and range CFIs produced by Readest / foliate-js,
     * including optional `[id]` assertions (e.g. `epubcfi(/6/14[chap1]!/4/2[p1]/1:42)`).
     */
    fun parse(cfi: String?): ParsedCfi? {
        if (cfi.isNullOrBlank()) return null
        var body = cfi.trim()
        if (body.startsWith("epubcfi(", ignoreCase = true)) {
            if (!body.endsWith(")")) return null
            body = body.substring(8, body.length - 1).trim()
        }
        if (body.isEmpty() || !body.startsWith("/")) return null

        // Strip bracketed ID/side-bias assertions before splitting range commas
        val cleaned = ASSERTION_REGEX.replace(body, "")
        val commaParts = cleaned.split(',')

        return when (commaParts.size) {
            1 -> parseSinglePoint(commaParts[0])
            3 -> {
                val parent = commaParts[0]
                val startPoint = parseSinglePoint(parent + commaParts[1]) ?: return null
                val endPoint = parseSinglePoint(parent + commaParts[2])
                if (endPoint != null) {
                    ParsedCfi(
                        spineIndex = startPoint.spineIndex,
                        paragraphIndex = startPoint.paragraphIndex,
                        charOffset = startPoint.charOffset,
                        endParagraphIndex = endPoint.paragraphIndex,
                        endCharOffset = endPoint.charOffset
                    )
                } else {
                    startPoint
                }
            }
            else -> parseSinglePoint(commaParts[0])
        }
    }

    private fun parseSinglePoint(path: String): ParsedCfi? {
        val bangIndex = path.indexOf('!')
        val packagePart = if (bangIndex >= 0) path.substring(0, bangIndex) else path
        val localPart = if (bangIndex >= 0) path.substring(bangIndex + 1) else ""

        val packageSteps = extractSteps(packagePart)
        if (packageSteps.isEmpty()) return null

        // Standard EPUB spine reference is /6/<spineStep>, where spineStep is even >= 2.
        val spineStep = when {
            packageSteps.size >= 2 && packageSteps[0] == 6 -> packageSteps[1]
            packageSteps.size >= 2 -> packageSteps.last()
            else -> packageSteps[0]
        }
        if (spineStep < 2) return null
        val spineIndex = ((spineStep / 2) - 1).coerceAtLeast(0)

        val (paragraphIndex, charOffset) = parseLocalPath(localPart)
        return ParsedCfi(
            spineIndex = spineIndex,
            paragraphIndex = paragraphIndex,
            charOffset = charOffset
        )
    }

    private fun parseLocalPath(localPath: String): Pair<Int, Int> {
        if (localPath.isEmpty()) return 0 to 0

        val offsetMatch = CHAR_OFFSET_REGEX.find(localPath)
        val charOffset = offsetMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val stepsPart = if (offsetMatch != null) {
            localPath.substring(0, offsetMatch.range.first)
        } else {
            localPath
        }

        val steps = extractSteps(stepsPart)
        if (steps.isEmpty()) return 0 to charOffset

        // Local path typically begins with /4 (<body>) followed by element step(s) and optional /1 (text node).
        val contentSteps = if (steps.first() == 4) steps.drop(1) else steps
        val paraStep = contentSteps.firstOrNull { it >= 2 && it % 2 == 0 } ?: return 0 to charOffset
        val paragraphIndex = ((paraStep / 2) - 1).coerceAtLeast(0)
        return paragraphIndex to charOffset
    }

    private fun extractSteps(segment: String): List<Int> {
        if (segment.isEmpty()) return emptyList()
        val result = ArrayList<Int>(4)
        for (match in STEP_REGEX.findAll(segment)) {
            val step = match.groupValues[1].toIntOrNull()
            if (step != null) result.add(step)
        }
        return result
    }
}
