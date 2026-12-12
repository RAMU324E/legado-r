package io.legado.app.help.book

import android.os.Build
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern.spaceRegex
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.exception.RegexTimeoutException
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.utils.ChineseUtils
import io.legado.app.utils.escapeRegex
import io.legado.app.utils.replace
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import splitties.init.appCtx
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.regex.Pattern

class ContentProcessor private constructor(
    private val bookName: String,
    private val bookOrigin: String
) {

    companion object {
        private val processors = ConcurrentHashMap<String, WeakReference<ContentProcessor>>()
        private val isAndroid8 = Build.VERSION.SDK_INT in 26..27

        fun get(book: Book) = get(book.name, book.origin)

        fun get(bookName: String, bookOrigin: String): ContentProcessor {
            val key = bookName + bookOrigin
            val processorWr = processors[key]
            var processor: ContentProcessor? = processorWr?.get()
            if (processor == null) {
                processor = ContentProcessor(bookName, bookOrigin)
                processors[key] = WeakReference(processor)
            }
            return processor
        }

        private fun trimLinesFast(text: String): String {
            val len = text.length
            val sb = StringBuilder(len)
            var lineStart = 0
            while (lineStart <= len) {
                val nl = text.indexOf('\n', lineStart)
                val lineEnd = if (nl == -1) len else nl
                var s = lineStart
                var e = lineEnd
                while (s < e && text[s].isWhitespace()) s++
                while (e > s && text[e - 1].isWhitespace()) e--
                if (e > s) {
                    sb.append(text, s, e)
                }
                if (nl == -1) break
                sb.append('\n')
                lineStart = nl + 1
            }
            return sb.toString()
        }

        fun upReplaceRules() {
            processors.forEach {
                it.value.get()?.upReplaceRules()
            }
        }

    }

    private val titleReplaceRules = CopyOnWriteArrayList<ReplaceRule>()
    private val contentReplaceRules = CopyOnWriteArrayList<ReplaceRule>()
    val removeSameTitleCache = hashSetOf<String>()

    init {
        upReplaceRules()
        upRemoveSameTitle()
    }

    fun upReplaceRules() {
        titleReplaceRules.run {
            clear()
            addAll(appDb.replaceRuleDao.findEnabledByTitleScope(bookName, bookOrigin))
        }
        contentReplaceRules.run {
            clear()
            addAll(appDb.replaceRuleDao.findEnabledByContentScope(bookName, bookOrigin))
        }
    }

    private fun upRemoveSameTitle() {
        val book = appDb.bookDao.getBookByOrigin(bookName, bookOrigin) ?: return
        removeSameTitleCache.clear()
        val files = BookHelp.getChapterFiles(book).filter {
            it.endsWith("nr")
        }
        removeSameTitleCache.addAll(files)
    }

    fun getTitleReplaceRules(): List<ReplaceRule> {
        return titleReplaceRules
    }

    @Suppress("MemberVisibilityCanBePrivate")
    fun getContentReplaceRules(): List<ReplaceRule> {
        return contentReplaceRules
    }

    fun getContent(
        book: Book,
        chapter: BookChapter,
        content: String,
        includeTitle: Boolean = true,
        useReplace: Boolean = true,
        chineseConvert: Boolean = true,
        reSegment: Boolean = true
    ): BookContent {
        var mContent = content
        var sameTitleRemoved = false
        var effectiveReplaceRules: ArrayList<ReplaceRule>? = null
        if (content != "null") {
            //去除重复标题
            val fileName = chapter.getFileName("nr")
            if (chapter.title.isNotBlank() && !removeSameTitleCache.contains(fileName)) try {
                val prefixLen = minOf(mContent.length, book.name.length + chapter.title.length * 2 + 256)
                val contentPrefix = mContent.subSequence(0, prefixLen)
                val name = Pattern.quote(book.name)
                var title = chapter.title.escapeRegex().replace(spaceRegex, "\\\\s*")
                var matcher = Pattern.compile("^(\\s|\\p{P}|${name})*${title}(\\s)*")
                    .matcher(contentPrefix)
                if (matcher.find()) {
                    mContent = mContent.substring(matcher.end())
                    sameTitleRemoved = true
                } else if (useReplace && book.getUseReplaceRule() && titleReplaceRules.isNotEmpty()) {
                    title = Pattern.quote(
                        chapter.getDisplayTitle(
                            titleReplaceRules,
                            chineseConvert = false
                        )
                    )
                    matcher = Pattern.compile("^(\\s|\\p{P}|${name})*${title}(\\s)*")
                        .matcher(contentPrefix)
                    if (matcher.find()) {
                        mContent = mContent.substring(matcher.end())
                        sameTitleRemoved = true
                    }
                }
            } catch (e: Exception) {
                AppLog.put("去除重复标题出错\n${e.localizedMessage}", e)
            }
            if (reSegment && book.getReSegment()) {
                //重新分段
                val masked = FootnoteText.mask(mContent)
                val segmented = ContentHelp.reSegment(masked.text, chapter.title)
                mContent = FootnoteText.unmask(segmented, masked.tokens)
            }
            if (chineseConvert) {
                //简繁转换
                try {
                    when (AppConfig.chineseConverterType) {
                        1 -> mContent = ChineseUtils.t2s(mContent)
                        2 -> mContent = ChineseUtils.s2t(mContent)
                    }
                } catch (_: Exception) {
                    appCtx.toastOnUi("简繁转换出错")
                }
            }
            if (useReplace && book.getUseReplaceRule()) {
                val rules = getContentReplaceRules()
                if (rules.isNotEmpty()) {
                    //替换
                    effectiveReplaceRules = arrayListOf()
                    val masked = FootnoteText.mask(mContent)
                    var workingContent = trimLinesFast(masked.text)
                    rules.forEach { item ->
                        if (item.pattern.isEmpty()) {
                            return@forEach
                        }
                        try {
                            if (item.isRegex) {
                                val tmp = workingContent.replace(
                                    item.regex,
                                    item.replacement,
                                    item.getValidTimeoutMillisecond()
                                )
                                if (tmp !== workingContent && (tmp.length != workingContent.length || tmp != workingContent)) {
                                    effectiveReplaceRules.add(item)
                                    workingContent = tmp
                                }
                            } else if (item.pattern != item.replacement && workingContent.indexOf(item.pattern) >= 0) {
                                workingContent = workingContent.replace(item.pattern, item.replacement)
                                effectiveReplaceRules.add(item)
                            }
                        } catch (e: RegexTimeoutException) {
                            item.isEnabled = false
                            appDb.replaceRuleDao.update(item)
                            workingContent = item.name + e.stackTraceStr
                        } catch (_: CancellationException) {
                        } catch (e: Exception) {
                            AppLog.put("替换净化: 规则 ${item.name}替换出错.\n${workingContent}", e)
                            appCtx.toastOnUi("替换净化: 规则 ${item.name}替换出错")
                        }
                    }
                    mContent = FootnoteText.unmask(workingContent, masked.tokens)
                }
            }
        }
        if (includeTitle) {
            //重新添加标题
            mContent = chapter.getDisplayTitle(
                getTitleReplaceRules(),
                useReplace = useReplace && book.getUseReplaceRule()
            ) + "\n" + mContent
        }
        if (isAndroid8) {
            mContent = mContent.replace('\u00A0', ' ')
        }
        val contents = arrayListOf<String>()
        val rubyList = arrayListOf<List<RubySpan>>()
        val footnoteList = arrayListOf<List<FootnoteSpan>>()
        val indent = ReadBookConfig.paragraphIndent
        val len = mContent.length
        var lineStart = 0
        while (lineStart <= len) {
            val nl = mContent.indexOf('\n', lineStart)
            val lineEnd = if (nl == -1) len else nl
            var s = lineStart
            var e = lineEnd
            while (s < e) {
                val c = mContent[s]
                if (c.code <= 0x20 || c == '　') s++ else break
            }
            while (e > s) {
                val c = mContent[e - 1]
                if (c.code <= 0x20 || c == '　') e-- else break
            }
            if (e > s) {
                val paragraph = mContent.substring(s, e)
                val text = if (contents.isEmpty() && includeTitle) {
                    paragraph
                } else {
                    "$indent$paragraph"
                }
                if (text.indexOf('\uE000') >= 0 || FootnoteText.hasMarkers(text)) {
                    val parsed = FootnoteText.parseCombined(text)
                    contents.add(parsed.text)
                    rubyList.add(parsed.rubySpans)
                    footnoteList.add(parsed.footnoteSpans)
                } else {
                    contents.add(text)
                    rubyList.add(emptyList())
                    footnoteList.add(emptyList())
                }
            }
            if (nl == -1) break
            lineStart = nl + 1
        }
        return BookContent(
            sameTitleRemoved = sameTitleRemoved,
            textList = contents,
            effectiveReplaceRules = effectiveReplaceRules,
            rubyList = rubyList,
            footnoteList = footnoteList,
        )
    }

}
