package io.legado.app.help.book

data class FootnoteSpan(
    val start: Int,
    val end: Int,
    val label: String,
    val content: String,
)

data class FootnoteParseResult(
    val text: String,
    val spans: List<FootnoteSpan>,
)

data class InlineAnnotationParseResult(
    val text: String,
    val rubySpans: List<RubySpan>,
    val footnoteSpans: List<FootnoteSpan>,
)

data class MaskedFootnotes(
    val text: String,
    val tokens: List<String>,
)

object FootnoteText {
    const val START = '\uE003'
    const val SEPARATOR = '\uE004'
    const val END = '\uE005'

    // Encodes multi-paragraph line breaks inside the inline footnote payload so line-based
    // HTML/content splitters keep each footnote marker on a single paragraph line.
    private const val LINE_BREAK = '\uE006'
    // PUA-only placeholder delimiters and base-16 digits used to shield footnote payloads from
    // re-segmentation and user replace rules without matching ASCII \d/\w/\p{P} patterns.
    private const val MASK_START = '\uE007'
    private const val MASK_END = '\uE008'
    private const val MASK_DIGIT_BASE = 0xE010
    private const val RUBY_START = '\uE000'
    private const val RUBY_SEPARATOR = '\uE001'
    private const val RUBY_END = '\uE002'
    private const val MAX_CONTENT_LENGTH = 2000

    private val horizontalWhitespaceAroundNewline = Regex("[ \\t\\f\\u000B]*\\n[ \\t\\f\\u000B]*")
    private val excessiveNewlines = Regex("\\n{3,}")
    private val labelWhitespaceRegex = Regex("\\s+")

    fun hasMarkers(text: String): Boolean = text.indexOf(START) >= 0

    fun encode(label: String, content: String): String {
        val safeLabel = sanitizeMarkers(stripRubyMarkers(label))
        val cleanLabel = safeLabel.replace(labelWhitespaceRegex, " ").trim()
        if (cleanLabel.isEmpty()) {
            return safeLabel
        }
        val cleanContent = normalizeContent(content)
        if (cleanContent.isEmpty()) {
            return cleanLabel
        }
        val wireContent = if (cleanContent.indexOf('\n') >= 0) {
            cleanContent.replace('\n', LINE_BREAK)
        } else {
            cleanContent
        }
        return buildString(cleanLabel.length + wireContent.length + 3) {
            append(START)
            append(cleanLabel)
            append(SEPARATOR)
            append(wireContent)
            append(END)
        }
    }

    /**
     * Replaces intact inline footnote markers with compact PUA-only placeholders so downstream
     * re-segmentation or replace rules cannot split or corrupt footnote payloads.
     * Short-circuits with zero allocation when no footnote markers are present.
     */
    fun mask(text: String): MaskedFootnotes {
        if (!hasMarkers(text)) {
            return MaskedFootnotes(text, emptyList())
        }
        val sb = StringBuilder(text.length)
        val tokens = ArrayList<String>()
        var index = 0
        while (index < text.length) {
            if (text[index] != START) {
                sb.append(text[index])
                index++
                continue
            }
            val separatorIndex = text.indexOf(SEPARATOR, index + 1)
            val endIndex = if (separatorIndex > index) {
                text.indexOf(END, separatorIndex + 1)
            } else {
                -1
            }
            val nextStartIndex = text.indexOf(START, index + 1)
            if (separatorIndex > index
                && endIndex > separatorIndex
                && (nextStartIndex == -1 || nextStartIndex > endIndex)
            ) {
                val tokenIndex = tokens.size
                tokens.add(text.substring(index, endIndex + 1))
                sb.append(MASK_START)
                appendMaskIndex(sb, tokenIndex)
                sb.append(MASK_END)
                index = endIndex + 1
            } else {
                sb.append(text[index])
                index++
            }
        }
        return MaskedFootnotes(sb.toString(), tokens)
    }

    /**
     * Restores placeholders produced by [mask]. Short-circuits immediately when [tokens] is empty.
     */
    fun unmask(text: String, tokens: List<String>): String {
        if (tokens.isEmpty() || text.indexOf(MASK_START) < 0) {
            return text
        }
        val sb = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            if (text[index] != MASK_START) {
                sb.append(text[index])
                index++
                continue
            }
            val endIndex = text.indexOf(MASK_END, index + 1)
            if (endIndex > index + 1) {
                val tokenIdx = decodeMaskIndex(text, index + 1, endIndex)
                if (tokenIdx in tokens.indices) {
                    sb.append(tokens[tokenIdx])
                    index = endIndex + 1
                    continue
                }
            }
            sb.append(text[index])
            index++
        }
        return sb.toString()
    }

    fun parse(text: String): FootnoteParseResult {
        if (!hasMarkers(text)) {
            return FootnoteParseResult(text, emptyList())
        }
        val plainText = StringBuilder(text.length)
        val spans = arrayListOf<FootnoteSpan>()
        var index = 0
        while (index < text.length) {
            if (text[index] != START) {
                plainText.append(text[index])
                index++
                continue
            }
            val separatorIndex = text.indexOf(SEPARATOR, index + 1)
            val endIndex = if (separatorIndex > index) {
                text.indexOf(END, separatorIndex + 1)
            } else {
                -1
            }
            val nextStartIndex = text.indexOf(START, index + 1)
            if (separatorIndex <= index
                || endIndex <= separatorIndex
                || (nextStartIndex in (index + 1) until endIndex)
            ) {
                plainText.append(text[index])
                index++
                continue
            }
            val label = stripRubyMarkers(text.substring(index + 1, separatorIndex))
            val content = stripRubyMarkers(restoreLineBreaks(text.substring(separatorIndex + 1, endIndex)))
            val start = plainText.length
            plainText.append(label)
            if (label.isNotEmpty() && content.isNotBlank()) {
                spans.add(FootnoteSpan(start, plainText.length, label, content))
            }
            index = endIndex + 1
        }
        return FootnoteParseResult(plainText.toString(), spans)
    }

    /**
     * Parses both [RubyText] (`\uE000..\uE002`) and [FootnoteText] (`\uE003..\uE005`) markers
     * in a single linear pass so both span lists stay aligned to the final plain string.
     */
    fun parseCombined(text: String): InlineAnnotationParseResult {
        val hasRuby = text.indexOf(RUBY_START) >= 0
        val hasFootnote = hasMarkers(text)
        if (!hasRuby && !hasFootnote) {
            return InlineAnnotationParseResult(text, emptyList(), emptyList())
        }
        if (!hasFootnote) {
            val rubyResult = RubyText.parse(text)
            return InlineAnnotationParseResult(rubyResult.text, rubyResult.spans, emptyList())
        }
        if (!hasRuby) {
            val fnResult = parse(text)
            return InlineAnnotationParseResult(fnResult.text, emptyList(), fnResult.spans)
        }

        val plainText = StringBuilder(text.length)
        val rubySpans = arrayListOf<RubySpan>()
        val footnoteSpans = arrayListOf<FootnoteSpan>()
        var index = 0
        while (index < text.length) {
            when (text[index]) {
                RUBY_START -> {
                    val separatorIndex = text.indexOf(RUBY_SEPARATOR, index + 1)
                    val endIndex = if (separatorIndex > index) {
                        text.indexOf(RUBY_END, separatorIndex + 1)
                    } else {
                        -1
                    }
                    val nextRubyStart = text.indexOf(RUBY_START, index + 1)
                    val nextFootnoteStart = text.indexOf(START, index + 1)
                    if (separatorIndex > index
                        && endIndex > separatorIndex
                        && (nextRubyStart == -1 || nextRubyStart > endIndex)
                        && (nextFootnoteStart == -1 || nextFootnoteStart > endIndex)
                    ) {
                        val base = text.substring(index + 1, separatorIndex)
                        val ruby = text.substring(separatorIndex + 1, endIndex)
                        val start = plainText.length
                        plainText.append(base)
                        if (base.isNotEmpty() && ruby.isNotBlank()) {
                            rubySpans.add(RubySpan(start, plainText.length, ruby))
                        }
                        index = endIndex + 1
                    } else {
                        plainText.append(text[index])
                        index++
                    }
                }

                START -> {
                    val separatorIndex = text.indexOf(SEPARATOR, index + 1)
                    val endIndex = if (separatorIndex > index) {
                        text.indexOf(END, separatorIndex + 1)
                    } else {
                        -1
                    }
                    val nextFootnoteStart = text.indexOf(START, index + 1)
                    if (separatorIndex > index
                        && endIndex > separatorIndex
                        && (nextFootnoteStart == -1 || nextFootnoteStart > endIndex)
                    ) {
                        val label = stripRubyMarkers(text.substring(index + 1, separatorIndex))
                        val content = stripRubyMarkers(restoreLineBreaks(text.substring(separatorIndex + 1, endIndex)))
                        val start = plainText.length
                        plainText.append(label)
                        if (label.isNotEmpty() && content.isNotBlank()) {
                            footnoteSpans.add(FootnoteSpan(start, plainText.length, label, content))
                        }
                        index = endIndex + 1
                    } else {
                        plainText.append(text[index])
                        index++
                    }
                }

                else -> {
                    plainText.append(text[index])
                    index++
                }
            }
        }
        return InlineAnnotationParseResult(plainText.toString(), rubySpans, footnoteSpans)
    }

    private fun sanitizeMarkers(raw: String): String {
        var hasStray = false
        for (i in raw.indices) {
            val c = raw[i]
            if (c == START || c == SEPARATOR || c == END || c == LINE_BREAK
                || c == MASK_START || c == MASK_END
            ) {
                hasStray = true
                break
            }
        }
        if (!hasStray) return raw
        val sb = StringBuilder(raw.length)
        for (i in raw.indices) {
            val c = raw[i]
            if (c != START && c != SEPARATOR && c != END && c != LINE_BREAK
                && c != MASK_START && c != MASK_END
            ) {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun stripRubyMarkers(raw: String): String {
        var hasRubyMarker = false
        var hasRubyStart = false
        for (i in raw.indices) {
            when (raw[i]) {
                RUBY_START -> {
                    hasRubyMarker = true
                    hasRubyStart = true
                }

                RUBY_SEPARATOR, RUBY_END -> {
                    hasRubyMarker = true
                }
            }
        }
        if (!hasRubyMarker) return raw
        val flattened = if (hasRubyStart) RubyText.parse(raw).text else raw
        var hasStray = false
        for (i in flattened.indices) {
            val c = flattened[i]
            if (c == RUBY_START || c == RUBY_SEPARATOR || c == RUBY_END) {
                hasStray = true
                break
            }
        }
        if (!hasStray) return flattened
        val sb = StringBuilder(flattened.length)
        for (i in flattened.indices) {
            val c = flattened[i]
            if (c != RUBY_START && c != RUBY_SEPARATOR && c != RUBY_END) {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun appendMaskIndex(sb: StringBuilder, index: Int) {
        if (index == 0) {
            sb.append(MASK_DIGIT_BASE.toChar())
            return
        }
        var shift = 28
        var started = false
        while (shift >= 0) {
            val nibble = (index ushr shift) and 0xF
            if (started || nibble != 0) {
                sb.append((MASK_DIGIT_BASE + nibble).toChar())
                started = true
            }
            shift -= 4
        }
    }

    private fun decodeMaskIndex(text: String, start: Int, end: Int): Int {
        val len = end - start
        if (len <= 0 || len > 7) return -1
        var value = 0
        for (i in start until end) {
            val digit = text[i].code - MASK_DIGIT_BASE
            if (digit !in 0..15) return -1
            value = (value shl 4) or digit
        }
        return value
    }

    private fun normalizeContent(raw: String): String {
        var cleaned = sanitizeMarkers(stripRubyMarkers(raw))
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        cleaned = horizontalWhitespaceAroundNewline.replace(cleaned, "\n")
        cleaned = excessiveNewlines.replace(cleaned, "\n\n").trim()
        if (cleaned.length > MAX_CONTENT_LENGTH) {
            var cut = MAX_CONTENT_LENGTH
            if (cut > 0 && Character.isHighSurrogate(cleaned[cut - 1])) {
                cut--
            }
            cleaned = cleaned.substring(0, cut).trimEnd()
        }
        return cleaned
    }

    private fun restoreLineBreaks(raw: String): String {
        return if (raw.indexOf(LINE_BREAK) >= 0) {
            raw.replace(LINE_BREAK, '\n')
        } else {
            raw
        }
    }
}
