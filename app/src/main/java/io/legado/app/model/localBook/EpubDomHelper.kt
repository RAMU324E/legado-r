package io.legado.app.model.localBook

import io.legado.app.help.book.FootnoteText
import io.legado.app.help.book.RubyText
import okio.ByteString.Companion.decodeBase64
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.net.URLDecoder
import java.util.Locale

/**
 * Pure DOM helpers for EPUB content extraction, composite ruby encoding, HTML entity unescaping,
 * and safe cover detection.
 */
object EpubDomHelper {

    private val coverBaseNameRegex = Regex(
        "^(?:p[-_]?|0+[-_]?)?(?:titlepage|cover(?:[-_]?page)?|front[-_]?cover)$"
    )
    private val imgTagRegex = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val voidOrMediaTags = setOf("img", "image", "br", "hr", "svg")
    private val footnoteIdRegex = Regex(
        "^(?:fn|note|ftn|endnote|footnote|comment|n)[-_]?\\d+",
        RegexOption.IGNORE_CASE
    )
    private val footnoteFileHintRegex = Regex(
        "(?:note|footnote|endnote|comment|fn)",
        RegexOption.IGNORE_CASE
    )
    private val backlinkTextRegex = Regex(
        "^(?:[↩↵↑▲▴⇧^←⬅][\\uFE0E\\uFE0F]?|\\[?返回\\]?|\\[?back\\]?|top)$",
        RegexOption.IGNORE_CASE
    )
    private val whitespaceRegex = Regex("\\s+")
    private val footnoteClassKeywords = listOf(
        "noteref", "footnote", "endnote", "note-ref", "duokan-footnote"
    )
    private val backlinkClassKeywords = listOf(
        "backlink", "backref", "footnote-back", "reversefootnote"
    )
    private val inlineAnchorTags = setOf("a", "span", "sup", "sub", "b", "i", "em", "strong")
    private val footnoteBlockTags = setOf(
        "p", "div", "li", "aside", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6",
        "tr", "dd", "dt", "section", "article", "pre", "hr"
    )
    private const val MAX_FOOTNOTE_CONTAINER_TEXT = 2000

    /**
     * Checks whether a spine resource is genuinely a cover/titlepage wrapper rather than a story
     * chapter whose filename happens to contain the substring "cover" (e.g., discovery.xhtml).
     */
    fun isCoverPage(href: String, body: Element): Boolean {
        val fileName = href.substringAfterLast('/').substringBeforeLast('#').lowercase(Locale.ROOT)
        val baseName = fileName.substringBeforeLast('.')
        if (!coverBaseNameRegex.matches(baseName)) {
            return false
        }
        val plainTextLen = body.text().trim().length
        if (plainTextLen > 40) {
            return false
        }
        return body.selectFirst("img, image, svg") != null || plainTextLen == 0
    }

    /**
     * Extracts the DOM range between [startFragmentId] (inclusive) and [endFragmentId] (exclusive)
     * from [body], preserving block structure without fragile raw-HTML string slicing.
     */
    fun extractBodyRange(
        body: Element,
        startFragmentId: String?,
        endFragmentId: String?,
    ): Element {
        val normalizedStart = startFragmentId?.takeIf { it.isNotBlank() }
        val normalizedEnd = endFragmentId?.takeIf { it.isNotBlank() && it != normalizedStart }
        if (normalizedStart == null && normalizedEnd == null) {
            return body
        }
        val startEl = normalizedStart?.let { findAnchorElement(body, it) }
        val endEl = normalizedEnd?.let { findAnchorElement(body, it) }
        if (startEl == null && endEl == null) {
            return body
        }
        if (startEl != null && endEl != null && startEl === endEl) {
            return body
        }

        val resultBody = body.shallowClone()
        val extractor = RangeExtractor(startEl, endEl)
        extractor.copyChildren(body, resultBody)
        return resultBody
    }

    private fun findAnchorElement(body: Element, fragmentId: String): Element? {
        findAnchorElementExact(body, fragmentId)?.let { return it }
        if (fragmentId.contains('%')) {
            val decoded = decodeUriPath(fragmentId)
            if (decoded != fragmentId) {
                return findAnchorElementExact(body, decoded)
            }
        }
        return null
    }

    private fun findAnchorElementExact(body: Element, id: String): Element? {
        body.getElementById(id)?.let { return it }
        // Fallback for legacy EPUB2 <a name="..."> anchors without CSS selector parsing issues
        return body.getElementsByAttributeValue("name", id).firstOrNull()
    }

    private class RangeExtractor(
        private val startEl: Element?,
        private val endEl: Element?,
    ) {
        var started: Boolean = (startEl == null)
        var ended: Boolean = false

        fun copyChildren(sourceParent: Element, targetParent: Element) {
            for (child in sourceParent.childNodes()) {
                if (ended) break
                when (child) {
                    is Element -> {
                        if (endEl != null && child === endEl) {
                            ended = true
                            break
                        }
                        if (startEl != null && child === startEl) {
                            started = true
                        }
                        val tag = child.tagName().lowercase(Locale.ROOT)
                        if (tag in voidOrMediaTags) {
                            if (started) {
                                targetParent.appendChild(child.clone())
                            }
                            continue
                        }
                        val containsEnd = endEl != null && isAncestorOf(child, endEl)
                        val containsStart = !started && startEl != null && isAncestorOf(child, startEl)
                        if (started && !containsEnd) {
                            targetParent.appendChild(child.clone())
                        } else if (started || containsStart || containsEnd) {
                            val shallow = child.shallowClone()
                            copyChildren(child, shallow)
                            if (shallow.childNodeSize() > 0) {
                                targetParent.appendChild(shallow)
                            }
                        }
                    }

                    is TextNode -> {
                        if (started) {
                            targetParent.appendChild(child.clone())
                        }
                    }
                }
            }
        }

        private fun isAncestorOf(ancestor: Element, target: Element): Boolean {
            var current = target.parent()
            while (current != null) {
                if (current === ancestor) return true
                current = current.parent()
            }
            return false
        }
    }

    /**
     * Converts a <ruby> element (including composite multi-pair, okurigana, HTML5 <rb>/<rt>,
     * and XHTML <rbc>/<rtc> forms) into encoded [RubyText] text.
     */
    fun encodeRubyElement(rubyElement: Element): String {
        if (rubyElement.selectFirst("img, image") != null) {
            return ""
        }
        val rbc = rubyElement.children().firstOrNull { it.tagName().equals("rbc", true) }
        val rtc = rubyElement.children().firstOrNull { it.tagName().equals("rtc", true) }
        if (rbc != null && rtc != null) {
            val bases = rbc.select("rb").map { extractBaseText(it) }
            val rubies = rtc.select("rt").map { it.text().trim() }
            if (bases.isNotEmpty() && rubies.isNotEmpty()) {
                return pairBasesAndRubies(bases, rubies)
            }
        }

        val result = StringBuilder()
        val pendingBases = ArrayList<String>()
        val pendingRubies = ArrayList<String>()

        fun flushPairs() {
            if (pendingBases.isEmpty()) {
                pendingRubies.clear()
                return
            }
            if (pendingRubies.isEmpty()) {
                pendingBases.forEach { result.append(it) }
            } else {
                result.append(pairBasesAndRubies(pendingBases, pendingRubies))
            }
            pendingBases.clear()
            pendingRubies.clear()
        }

        for (child in rubyElement.childNodes()) {
            when (child) {
                is TextNode -> {
                    val text = child.wholeText
                    if (text.isEmpty()) continue
                    if (pendingRubies.isNotEmpty()) {
                        flushPairs()
                    }
                    if (text.isBlank()) {
                        if (pendingBases.isEmpty()) {
                            result.append(text)
                        }
                    } else {
                        pendingBases.add(text)
                    }
                }

                is Element -> {
                    when (child.tagName().lowercase(Locale.ROOT)) {
                        "rp" -> Unit
                        "rt" -> {
                            pendingRubies.add(child.text().trim())
                        }

                        "rb" -> {
                            if (pendingRubies.isNotEmpty()) {
                                flushPairs()
                            }
                            val base = extractBaseText(child)
                            if (base.isNotEmpty()) {
                                pendingBases.add(base)
                            }
                        }

                        "ruby" -> {
                            flushPairs()
                            result.append(encodeRubyElement(child))
                        }

                        else -> {
                            if (pendingRubies.isNotEmpty()) {
                                flushPairs()
                            }
                            val nested = extractBaseText(child)
                            if (nested.isNotEmpty()) {
                                pendingBases.add(nested)
                            }
                        }
                    }
                }
            }
        }
        flushPairs()
        return result.toString()
    }

    private fun pairBasesAndRubies(bases: List<String>, rubies: List<String>): String {
        val sb = StringBuilder()
        if (bases.size == rubies.size) {
            for (i in bases.indices) {
                sb.append(RubyText.encode(bases[i], rubies[i]))
            }
            return sb.toString()
        }
        val mergedBase = bases.joinToString("")
        val mergedRuby = rubies.joinToString("").trim()
        sb.append(RubyText.encode(mergedBase, mergedRuby))
        return sb.toString()
    }

    private fun extractBaseText(node: Node): String {
        val sb = StringBuilder()
        fun walk(current: Node) {
            when (current) {
                is TextNode -> sb.append(current.wholeText)
                is Element -> {
                    val tag = current.tagName().lowercase(Locale.ROOT)
                    if (tag == "rt" || tag == "rp") return
                    for (child in current.childNodes()) {
                        walk(child)
                    }
                }
            }
        }
        walk(node)
        return sb.toString()
    }

    /**
     * Detects EPUB2/EPUB3 footnote reference links inside [doc], resolves their target notes
     * (same-document, optional [fallbackSameDoc] for sliced chapters, or cross-file via
     * [externalDocLoader]), replaces each reference inline with [FootnoteText]-encoded text,
     * and removes resolved in-document footnote `<aside>` elements to prevent bottom duplication.
     */
    fun encodeFootnotes(
        doc: Element,
        currentHref: String = "",
        externalDocLoader: ((resolvedHref: String) -> Element?)? = null,
        fallbackSameDoc: Element? = null,
    ) {
        val links = doc.select("a[href]")
        if (links.isEmpty()) return

        val normalizedCurrentHref = if (currentHref.isNotBlank()) {
            decodeUriPath(currentHref.substringBefore('#').substringBefore('?'))
                .replace('\\', '/')
                .trimStart('/')
        } else {
            ""
        }
        val asidesToRemove = ArrayList<Element>()
        val resolvedContainers = ArrayList<Element>()

        for (link in links) {
            if (link.parent() == null) continue
            if (isInsideFootnoteContainer(link)) continue
            if (isBacklinkElement(link)) continue
            if (resolvedContainers.any { it === link || isAncestorElement(it, link) }) continue

            val rawHref = link.attr("href").trim()
            if (rawHref.isEmpty()
                || rawHref.startsWith("http://", ignoreCase = true)
                || rawHref.startsWith("https://", ignoreCase = true)
                || rawHref.startsWith("mailto:", ignoreCase = true)
                || rawHref.startsWith("javascript:", ignoreCase = true)
                || rawHref.startsWith("data:", ignoreCase = true)
            ) {
                continue
            }
            val hashIndex = rawHref.indexOf('#')
            if (hashIndex < 0) continue
            val filePart = rawHref.substring(0, hashIndex).trim()
            val fragmentId = rawHref.substring(hashIndex + 1).trim()
            if (fragmentId.isEmpty()) continue

            val isExplicitNoteRef = hasEpubType(link, "noteref") || hasRole(link, "doc-noteref")
            val anchorText = extractAnchorDisplayText(link)
            if (!isExplicitNoteRef) {
                if (anchorText.length > 16) continue
                if (anchorText.isNotEmpty() && backlinkTextRegex.matches(anchorText)) continue
            }

            val hasFootnoteClass = hasFootnoteClassKeyword(link)
            val isInOrHasSup = hasAncestorTag(link, "sup", maxDepth = 2) || link.selectFirst("sup") != null
            val decodedFragment = decodeUriPath(fragmentId)
            val matchesNoteId = footnoteIdRegex.containsMatchIn(fragmentId)
                || (decodedFragment != fragmentId && footnoteIdRegex.containsMatchIn(decodedFragment))
            val isStrongCandidate = isExplicitNoteRef || hasFootnoteClass || isInOrHasSup || matchesNoteId

            val resolvedFileHref = if (filePart.isEmpty()) {
                normalizedCurrentHref
            } else {
                resolveRelativeHref(currentHref, filePart).trimStart('/')
            }
            val isSameFile = filePart.isEmpty()
                || (normalizedCurrentHref.isNotEmpty()
                    && resolvedFileHref.equals(normalizedCurrentHref, ignoreCase = true))

            if (!isStrongCandidate && !isSameFile) {
                val hasFileHint = footnoteFileHintRegex.containsMatchIn(resolvedFileHref)
                val isShortOrIcon = anchorText.length <= 6
                if (!hasFileHint && !isShortOrIcon) continue
            }

            var targetInCurrentDoc = false
            val targetEl: Element? = if (isSameFile) {
                val inDoc = findAnchorElement(doc, fragmentId)
                if (inDoc != null) {
                    targetInCurrentDoc = true
                    inDoc
                } else {
                    fallbackSameDoc?.let { findAnchorElement(it, fragmentId) }
                }
            } else {
                externalDocLoader?.invoke(resolvedFileHref)?.let { extDoc ->
                    findAnchorElement(extDoc, fragmentId)
                }
            }
            if (targetEl == null || targetEl === link || isAncestorElement(targetEl, link)) continue

            val container = resolveFootnoteContainer(targetEl, link) ?: continue
            if (!isStrongCandidate && !isFootnoteContainer(targetEl) && !isFootnoteContainer(container)) {
                continue
            }

            val displayLabel = anchorText.ifBlank { "[注]" }
            val noteText = extractFootnoteText(container, link, anchorText)
            if (noteText.isBlank()) continue

            val encoded = FootnoteText.encode(displayLabel, noteText)
            val parent = link.parent()
            val replaceTarget = if (parent != null
                && parent.tagName().equals("sup", ignoreCase = true)
                && isSoleMeaningfulChild(parent, link)
            ) {
                parent
            } else {
                link
            }
            replaceTarget.replaceWith(TextNode(encoded))

            if (targetInCurrentDoc) {
                if (resolvedContainers.none { it === container }) {
                    resolvedContainers.add(container)
                }
                if (container.tagName().equals("aside", ignoreCase = true)
                    && isFootnoteContainer(container)
                    && asidesToRemove.none { it === container }
                ) {
                    asidesToRemove.add(container)
                }
            }
        }

        for (aside in asidesToRemove) {
            if (aside.parent() != null) {
                aside.remove()
            }
        }
    }

    private fun hasEpubType(el: Element, vararg types: String): Boolean {
        val raw = el.attr("epub:type").trim()
        if (raw.isEmpty()) return false
        val tokens = raw.lowercase(Locale.ROOT).split(whitespaceRegex)
        return types.any { it in tokens }
    }

    private fun hasRole(el: Element, vararg roles: String): Boolean {
        val raw = el.attr("role").trim()
        if (raw.isEmpty()) return false
        val tokens = raw.lowercase(Locale.ROOT).split(whitespaceRegex)
        return roles.any { it in tokens }
    }

    private fun isFootnoteContainer(el: Element): Boolean {
        if (hasRole(el, "doc-footnote", "doc-endnote")) return true
        if (hasEpubType(el, "footnote", "endnote", "rearnote")) return true
        if (el.tagName().equals("aside", ignoreCase = true) && hasEpubType(el, "note")) {
            return true
        }
        return false
    }

    private fun isInsideFootnoteContainer(el: Element): Boolean {
        var cur = el.parent()
        while (cur != null) {
            if (isFootnoteContainer(cur)) return true
            cur = cur.parent()
        }
        return false
    }

    private fun isBacklinkElement(el: Element): Boolean {
        if (hasEpubType(el, "backlink") || hasRole(el, "doc-backlink")) return true
        val cls = el.className().lowercase(Locale.ROOT)
        if (cls.isNotEmpty() && backlinkClassKeywords.any { cls.contains(it) }) return true
        return false
    }

    private fun hasFootnoteClassKeyword(el: Element): Boolean {
        val cls = el.className().lowercase(Locale.ROOT)
        if (cls.isEmpty()) return false
        if (backlinkClassKeywords.any { cls.contains(it) }) return false
        return footnoteClassKeywords.any { cls.contains(it) }
    }

    private fun hasAncestorTag(el: Element, tagName: String, maxDepth: Int): Boolean {
        var cur = el.parent()
        var depth = 0
        while (cur != null && depth < maxDepth) {
            if (cur.tagName().equals(tagName, ignoreCase = true)) return true
            cur = cur.parent()
            depth++
        }
        return false
    }

    private fun isAncestorElement(ancestor: Element, target: Element): Boolean {
        var cur = target.parent()
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent()
        }
        return false
    }

    private fun isSoleMeaningfulChild(parent: Element, child: Element): Boolean {
        for (node in parent.childNodes()) {
            if (node === child) continue
            if (node is TextNode && node.wholeText.isBlank()) continue
            return false
        }
        return true
    }

    private fun extractAnchorDisplayText(link: Element): String {
        val clone = link.clone()
        clone.select("rt, rp").remove()
        return clone.text().replace(whitespaceRegex, " ").trim()
    }

    private fun resolveFootnoteContainer(targetEl: Element, refLink: Element): Element? {
        val tag = targetEl.tagName().lowercase(Locale.ROOT)
        val container: Element? = if (tag in inlineAnchorTags) {
            var cur = targetEl.parent()
            var found: Element? = null
            while (cur != null
                && !cur.tagName().equals("body", ignoreCase = true)
                && !cur.tagName().equals("html", ignoreCase = true)
            ) {
                val curTag = cur.tagName().lowercase(Locale.ROOT)
                if (curTag == "aside" || curTag == "li" || curTag == "dd") {
                    found = cur
                    break
                }
                if (curTag == "p") {
                    val parent = cur.parent()
                    val parentTag = parent?.tagName()?.lowercase(Locale.ROOT)
                    found = when {
                        parent != null && isFootnoteContainer(parent) -> parent
                        parentTag == "li" && parent.children().firstOrNull() === cur -> parent
                        else -> cur
                    }
                    break
                }
                if (curTag == "div") {
                    if (targetEl.text().isBlank() && targetEl.parent() === cur) {
                        val blockChildCount = cur.children().count {
                            it.tagName().lowercase(Locale.ROOT) in footnoteBlockTags
                        }
                        val next = targetEl.nextElementSibling()
                        val nextTag = next?.tagName()?.lowercase(Locale.ROOT)
                        if (blockChildCount > 1
                            && next != null
                            && (nextTag == "p" || nextTag == "aside" || nextTag == "li" || nextTag == "div")
                            && next.text().trim().length in 1..MAX_FOOTNOTE_CONTAINER_TEXT
                        ) {
                            found = next
                            break
                        }
                    }
                    val textLen = cur.text().trim().length
                    if (textLen in 1..MAX_FOOTNOTE_CONTAINER_TEXT) {
                        found = cur
                    }
                    break
                }
                cur = cur.parent()
            }
            if (found == null) {
                val next = targetEl.nextElementSibling()
                val nextTag = next?.tagName()?.lowercase(Locale.ROOT)
                if (next != null
                    && (nextTag == "p" || nextTag == "aside" || nextTag == "li" || nextTag == "div")
                    && next.text().trim().length in 1..MAX_FOOTNOTE_CONTAINER_TEXT
                ) {
                    found = next
                }
            }
            found
        } else if (tag == "body" || tag == "html") {
            null
        } else if (tag == "div" || tag == "section") {
            if (isFootnoteContainer(targetEl) || targetEl.text().trim().length <= MAX_FOOTNOTE_CONTAINER_TEXT) {
                targetEl
            } else {
                null
            }
        } else {
            val parent = targetEl.parent()
            if (tag == "p" && parent != null && isFootnoteContainer(parent)) parent else targetEl
        }

        if (container == null) return null
        if (container === refLink || isAncestorElement(container, refLink)) return null
        return container
    }

    private fun extractFootnoteText(
        container: Element,
        refLink: Element,
        refLabel: String,
    ): String {
        val clone = container.clone()
        clone.select("rt, rp, script, style").remove()

        val refIds = HashSet<String>(2)
        refLink.id().trim().takeIf { it.isNotEmpty() }?.let {
            refIds.add(it)
            refIds.add(decodeUriPath(it))
        }
        refLink.attr("name").trim().takeIf { it.isNotEmpty() }?.let {
            refIds.add(it)
            refIds.add(decodeUriPath(it))
        }
        refLink.parent()?.takeIf { it.tagName().equals("sup", ignoreCase = true) }
            ?.id()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                refIds.add(it)
                refIds.add(decodeUriPath(it))
            }

        for (a in clone.select("a")) {
            val aText = a.text().trim()
            val isBacklinkMarker = aText.isNotEmpty() && backlinkTextRegex.matches(aText)
            val aHref = a.attr("href").trim()
            val aFrag = if (aHref.contains('#')) aHref.substringAfter('#').trim() else ""
            val pointsBackToRef = aFrag.isNotEmpty() && refIds.isNotEmpty()
                && (aFrag in refIds || decodeUriPath(aFrag) in refIds)
            val isBacklinkRole = isBacklinkElement(a)
            if (isBacklinkMarker || (aText.length <= 16 && (pointsBackToRef || isBacklinkRole))) {
                a.remove()
            }
        }

        val rawText = extractBlockPreservingText(clone)
        var cleaned = rawText.trim()
        if (cleaned.isNotEmpty() && refLabel.isNotEmpty()) {
            val stripped = stripLeadingFootnoteLabel(cleaned, refLabel)
            if (stripped.isNotBlank()) {
                cleaned = stripped
            }
        }
        return cleaned
    }

    private fun extractBlockPreservingText(root: Element): String {
        val sb = StringBuilder()

        fun appendNewlineIfNeeded() {
            while (sb.isNotEmpty() && sb[sb.lastIndex] == ' ') {
                sb.setLength(sb.length - 1)
            }
            if (sb.isNotEmpty() && sb[sb.lastIndex] != '\n') {
                sb.append('\n')
            }
        }

        fun walk(node: Node) {
            when (node) {
                is TextNode -> {
                    val normalized = node.wholeText.replace(whitespaceRegex, " ")
                    if (normalized.isEmpty()) return
                    if (normalized == " ") {
                        if (sb.isNotEmpty() && sb[sb.lastIndex] != ' ' && sb[sb.lastIndex] != '\n') {
                            sb.append(' ')
                        }
                        return
                    }
                    val startTrimmed = if (sb.isEmpty() || sb[sb.lastIndex] == '\n' || sb[sb.lastIndex] == ' ') {
                        normalized.trimStart(' ')
                    } else {
                        normalized
                    }
                    sb.append(startTrimmed)
                }

                is Element -> {
                    val tag = node.tagName().lowercase(Locale.ROOT)
                    if (tag == "br") {
                        appendNewlineIfNeeded()
                        return
                    }
                    val isBlock = tag in footnoteBlockTags
                    if (isBlock) {
                        appendNewlineIfNeeded()
                    }
                    for (child in node.childNodes()) {
                        walk(child)
                    }
                    if (isBlock) {
                        appendNewlineIfNeeded()
                    }
                }
            }
        }

        walk(root)
        return sb.toString().trim()
    }

    private fun stripLeadingFootnoteLabel(text: String, refLabel: String): String {
        if (!text.startsWith(refLabel)) return text
        var rest = text.substring(refLabel.length)
        if (rest.isEmpty()) return text
        val lastLabelChar = refLabel[refLabel.lastIndex]
        val isAlnumLabel = lastLabelChar.isLetterOrDigit()
        val firstRestChar = rest[0]
        if (isAlnumLabel) {
            val isClosingBracket = firstRestChar in charArrayOf(')', '）', ']', '】')
            val isDelimiter = firstRestChar.isWhitespace()
                || isClosingBracket
                || firstRestChar in charArrayOf('.', '．', ':', '：', '、')
            if (!isDelimiter) {
                return text
            }
            if (isClosingBracket) {
                rest = rest.substring(1)
            }
        }
        return rest.trimStart { ch ->
            ch.isWhitespace() || ch in charArrayOf('.', '．', ':', '：', '、')
        }
    }

    /**
     * Decodes HTML entities in text segments while keeping <img src="..."> tags untouched.
     */
    fun unescapeTextKeepingImgTags(formatted: String): String {
        if (!formatted.contains('&')) {
            return formatted
        }
        val sb = StringBuilder(formatted.length)
        var cursor = 0
        for (match in imgTagRegex.findAll(formatted)) {
            if (match.range.first > cursor) {
                val segment = formatted.substring(cursor, match.range.first)
                sb.append(Parser.unescapeEntities(segment, false))
            }
            sb.append(match.value)
            cursor = match.range.last + 1
        }
        if (cursor < formatted.length) {
            sb.append(Parser.unescapeEntities(formatted.substring(cursor), false))
        }
        return sb.toString()
    }

    /**
     * Strips <rt>/<rp> ruby annotations from an HTML title element or string if present.
     */
    fun cleanTocTitle(rawTitle: String?): String {
        if (rawTitle.isNullOrBlank()) return ""
        return rawTitle.replace(Regex("\\s+"), " ").trim()
    }

    data class XhtmlSubChapter(
        val title: String,
        val startBlockIndex: Int,
        val endBlockIndex: Int,
    )

    private val wrapperContainerTags = setOf("div", "section", "article", "main")
    private val headingTagNames = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val subChapterHeadingRegex = Regex(
        "^(?:(?:[【\\[〔〖][^】\\]〕〗]{1,8}[】\\]〕〗]\\s*)?[【〔〖「『〈［\\[◆★☆]?(?:第\\s{0,4}[\\d０-９〇零一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+(?:[.\\-－][\\d０-９]{1,3})?\\s{0,4}(?:章|节(?!课)|卷|集(?![合和])|部(?![分赛游门落])|篇(?!张)|回(?![合来事去])|话|話|幕|折)|(?:[Cc]hapter|[Ee]pisode|[Pp]art|[Ss]ection)\\s{0,4}[\\d０-９IVX]+(?:\\.\\d{1,3})?|[Pp]rologue|[Ee]pilogue|[Ii]nterlude|序[章言]?|楔子|间章|間章|幕间|幕間|插话|插話|特典|外传|外傳|终章|終章|尾声|尾聲|后记|後記|番外(?:篇)?|プロローグ|エピローグ).{0,70}|\\d{1,3}[-－.]\\d{1,4}(?:[ 　\\t]+.{1,60})?)$"
    )

    /**
     * Unwraps single-container wrapper divs/sections so we can index top-level block children.
     */
    private fun unwrapContentContainer(body: Element): Element {
        var container = body
        repeat(4) {
            val childElements = container.children()
            val hasMeaningfulDirectText = container.textNodes().any { it.text().isNotBlank() }
            if (childElements.size == 1
                && !hasMeaningfulDirectText
                && childElements[0].tagName().lowercase(Locale.ROOT) in wrapperContainerTags
            ) {
                container = childElements[0]
            } else {
                return container
            }
        }
        return container
    }

    /**
     * Detects sub-chapters inside an oversized single-XHTML resource that lacks fine-grained TOC.
     * Returns empty list if the resource is not oversized or fewer than 2 clear headings are found.
     */
    fun detectOversizedSubChapters(
        body: Element,
        minTextLength: Int = 25_000,
    ): List<XhtmlSubChapter> {
        val totalLen = body.text().trim().length
        if (totalLen < minTextLength) return emptyList()

        val container = unwrapContentContainer(body)
        if (container.textNodes().any { it.text().isNotBlank() }) {
            return emptyList()
        }
        val blocks = container.children()
        if (blocks.size < 4) return emptyList()

        val headingIndices = ArrayList<Pair<Int, String>>()
        var charsSinceLastHeading = 0
        for (i in blocks.indices) {
            val el = blocks[i]
            val tag = el.tagName().lowercase(Locale.ROOT)
            val text = cleanHeadingText(el)
            val isHeadingTag = tag in headingTagNames && text.isNotEmpty() && text.length <= 80
            val isRegexHeading = !isHeadingTag
                && (tag == "p" || tag == "div")
                && text.isNotEmpty()
                && text.length <= 80
                && subChapterHeadingRegex.matches(text)
            if (isHeadingTag || isRegexHeading) {
                if (headingIndices.isEmpty() || charsSinceLastHeading >= 150) {
                    headingIndices.add(i to text)
                    charsSinceLastHeading = 0
                }
            } else {
                charsSinceLastHeading += el.text().trim().length
            }
        }

        if (headingIndices.size < 2) return emptyList()

        val result = ArrayList<XhtmlSubChapter>(headingIndices.size + 1)
        val firstHeadingIdx = headingIndices.first().first
        if (firstHeadingIdx > 0) {
            var prefixChars = 0
            for (i in 0 until firstHeadingIdx) {
                prefixChars += blocks[i].text().trim().length
            }
            if (prefixChars >= 200) {
                result.add(XhtmlSubChapter("卷首", 0, firstHeadingIdx))
            }
        }
        for (h in headingIndices.indices) {
            val (startIdx, title) = headingIndices[h]
            val endIdx = if (h + 1 < headingIndices.size) headingIndices[h + 1].first else blocks.size
            val effectiveStart = if (h == 0 && result.isEmpty()) 0 else startIdx
            result.add(XhtmlSubChapter(title, effectiveStart, endIdx))
        }
        return if (result.size >= 2) result else emptyList()
    }

    /**
     * Extracts block children in `[startBlockIndex, endBlockIndex)` from [body] into a fresh body element.
     */
    fun extractBlockIndexRange(
        body: Element,
        startBlockIndex: Int,
        endBlockIndex: Int,
    ): Element {
        val container = unwrapContentContainer(body)
        val blocks = container.children()
        if (blocks.isEmpty()) return body
        val safeStart = startBlockIndex.coerceIn(0, blocks.size)
        val safeEnd = endBlockIndex.coerceIn(safeStart, blocks.size)
        val out = body.shallowClone()
        for (i in safeStart until safeEnd) {
            out.appendChild(blocks[i].clone())
        }
        return out
    }

    private fun cleanHeadingText(el: Element): String {
        val clone = el.clone()
        clone.select("rt, rp").remove()
        return cleanTocTitle(clone.text())
    }

    /**
     * Decodes a URI path segment safely while preserving literal `+` signs
     * (unlike `URLDecoder.decode`, which converts `+` into spaces).
     */
    fun decodeUriPath(href: String): String {
        if (!href.contains('%')) return href
        return runCatching {
            URLDecoder.decode(href.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(href)
    }

    /**
     * Resolves an EPUB image `src` relative to the containing XHTML resource `baseHref`,
     * preserving literal `+` characters and normalizing `..` / `.` segments.
     */
    fun resolveRelativeHref(baseHref: String, rawSrc: String): String {
        val src = rawSrc.trim()
        if (src.isEmpty() || src.startsWith("data:", ignoreCase = true)
            || src.startsWith("http://", ignoreCase = true)
            || src.startsWith("https://", ignoreCase = true)
        ) {
            return src
        }
        val cleanSrc = decodeUriPath(src.substringBefore('#').substringBefore('?')).replace('\\', '/')
        val cleanBase = decodeUriPath(baseHref.substringBefore('#').substringBefore('?')).replace('\\', '/')
        val segments = ArrayDeque<String>()
        if (!cleanSrc.startsWith("/")) {
            val baseDir = cleanBase.substringBeforeLast('/', "")
            if (baseDir.isNotEmpty()) {
                baseDir.split('/').forEach { seg ->
                    if (seg.isNotEmpty() && seg != ".") segments.addLast(seg)
                }
            }
        }
        for (seg in cleanSrc.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> continue
                seg == ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(seg)
            }
        }
        return segments.joinToString("/")
    }

    /**
     * Decodes an inline `data:image/...;base64,...` URI into raw image bytes, or null if invalid.
     */
    fun decodeDataImageUri(href: String): ByteArray? {
        if (!href.startsWith("data:image/", ignoreCase = true)) return null
        val commaIdx = href.indexOf(',')
        if (commaIdx <= 0 || commaIdx >= href.lastIndex) return null
        val meta = href.substring(0, commaIdx)
        if (!meta.contains(";base64", ignoreCase = true)) return null
        val payload = href.substring(commaIdx + 1).filterNot { it.isWhitespace() }
        if (payload.isEmpty()) return null
        return payload.decodeBase64()?.toByteArray()
    }
}
