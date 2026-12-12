package io.legado.app.model.localBook

import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.exception.EmptyFileException
import io.legado.app.help.DefaultData
import io.legado.app.help.book.isLocalModified
import io.legado.app.help.book.isLocalTxt
import io.legado.app.utils.EncodingDetect
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.StringUtils
import io.legado.app.utils.Utf8BomUtils
import kotlinx.coroutines.CancellationException
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Matcher
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import kotlin.math.min

data class TocPreviewResult(
    val sampleChapterCount: Int,
    val sampleTitles: List<String>,
    val isFullFile: Boolean,
    val errorMsg: String? = null,
)

class TextFile(private var book: Book) {

    @Suppress("ConstPropertyName")
    companion object {
        private val padRegex = "^[\\n\\s]+".toRegex()
        private const val txtBufferSize = 8 * 1024 * 1024
        private const val PREVIEW_SAMPLE_BYTES = 512 * 1024
        private const val PREVIEW_DEFAULT_TIMEOUT_MS = 1500L
        private var textFile: TextFile? = null
        private val previewThreadCounter = AtomicInteger(1)

        private val previewExecutor by lazy {
            ThreadPoolExecutor(
                0,
                4,
                30L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                ThreadFactory { runnable ->
                    Thread(runnable, "txt-toc-preview-${previewThreadCounter.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                }
            )
        }

        private class PreviewAbortedException : RuntimeException()

        private class BoundedCharSequence(
            private val delegate: CharSequence,
            private val deadlineNanos: Long,
        ) : CharSequence {
            private var stepCount = 0

            override val length: Int
                get() = delegate.length

            override fun get(index: Int): Char {
                if ((++stepCount and 0xFFF) == 0) {
                    if (Thread.currentThread().isInterrupted || System.nanoTime() > deadlineNanos) {
                        throw PreviewAbortedException()
                    }
                }
                return delegate[index]
            }

            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
                if (Thread.currentThread().isInterrupted || System.nanoTime() > deadlineNanos) {
                    throw PreviewAbortedException()
                }
                return BoundedCharSequence(delegate.subSequence(startIndex, endIndex), deadlineNanos)
            }

            override fun toString(): String = delegate.toString()
        }

        private fun readFully(
            bis: InputStream,
            buffer: ByteArray,
            offset: Int = 0,
            length: Int = buffer.size - offset
        ): Int {
            var totalRead = 0
            while (totalRead < length) {
                val read = bis.read(buffer, offset + totalRead, length - totalRead)
                if (read == -1) break
                totalRead += read
            }
            return totalRead
        }

        @Synchronized
        private fun getTextFile(book: Book): TextFile {
            if (textFile == null || textFile?.book?.bookUrl != book.bookUrl || book.isLocalModified()) {
                textFile = TextFile(book)
                return textFile!!
            }
            textFile?.book = book
            return textFile!!
        }

        @Synchronized
        @Throws(FileNotFoundException::class)
        fun getChapterList(book: Book): ArrayList<BookChapter> {
            return getTextFile(book).getChapterList()
        }

        @Synchronized
        @Throws(FileNotFoundException::class)
        fun getContent(book: Book, bookChapter: BookChapter): String {
            return getTextFile(book).getContent(bookChapter)
        }

        @Synchronized
        fun clear() {
            textFile = null
        }

        /**
         * Side-effect-free live preview of TXT chapter splitting using up to the first 512KB.
         * Never mutates static cache, [Book] fields, or database state.
         */
        fun previewChapters(
            book: Book,
            ruleRegex: String?,
            maxSamples: Int = 5
        ): TocPreviewResult {
            if (!book.isLocalTxt) {
                return TocPreviewResult(0, emptyList(), false, "仅支持本地 TXT 书籍预览")
            }
            return try {
                val rawBuffer = ByteArray(PREVIEW_SAMPLE_BYTES + 1)
                val bytesRead = LocalBook.getBookInputStream(book).use { bis ->
                    readFully(bis, rawBuffer)
                }
                if (bytesRead <= 0) {
                    return TocPreviewResult(0, emptyList(), true)
                }
                val isFullFile = bytesRead <= PREVIEW_SAMPLE_BYTES
                val sampleBytesLen = min(bytesRead, PREVIEW_SAMPLE_BYTES)
                val detectedCharset = try {
                    val charsetName = book.charset?.takeIf { it.isNotBlank() }
                        ?: EncodingDetect.getEncode(rawBuffer.copyOfRange(0, sampleBytesLen))
                    Charset.forName(charsetName)
                } catch (_: Exception) {
                    Charsets.UTF_8
                }
                val charsetName = detectedCharset.name()
                val isUtf16 = charsetName.startsWith("UTF-16", ignoreCase = true)
                val isUtf32 = charsetName.startsWith("UTF-32", ignoreCase = true)
                val isUtf16Or32 = isUtf16 || isUtf32
                var endOffset = sampleBytesLen
                if (!isFullFile && endOffset > 0) {
                    when {
                        isUtf32 -> endOffset -= endOffset % 4
                        isUtf16 -> endOffset -= endOffset % 2
                        else -> {
                            for (i in endOffset - 1 downTo 1) {
                                if (rawBuffer[i] == 0x0a.toByte()) {
                                    endOffset = i
                                    break
                                }
                            }
                        }
                    }
                }
                var sampleText = String(
                    rawBuffer,
                    0,
                    endOffset.coerceAtLeast(0),
                    detectedCharset
                ).removePrefix("\uFEFF")
                if (!isFullFile && isUtf16Or32) {
                    val lastNewline = sampleText.lastIndexOf('\n')
                    if (lastNewline > 0) {
                        sampleText = sampleText.substring(0, lastNewline)
                    }
                }
                val fallbackCandidates = if (ruleRegex.isNullOrBlank()) {
                    val rules = runCatching { appDb.txtTocRuleDao.enabled }.getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: runCatching { DefaultData.txtTocRules.filter { it.enable } }
                            .getOrDefault(emptyList())
                    rules.map {
                        TxtTocHelper.RuleCandidate(
                            name = it.name,
                            rule = it.rule,
                            id = it.id,
                            serialNumber = it.serialNumber
                        )
                    }
                } else {
                    null
                }
                previewFromText(
                    sampleText = sampleText,
                    ruleRegex = ruleRegex,
                    maxSamples = maxSamples,
                    isFullFile = isFullFile,
                    fallbackCandidates = fallbackCandidates
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } catch (e: Exception) {
                TocPreviewResult(
                    sampleChapterCount = 0,
                    sampleTitles = emptyList(),
                    isFullFile = false,
                    errorMsg = "读取本地文件失败：${e.localizedMessage ?: e.javaClass.simpleName}"
                )
            }
        }

        internal fun previewFromText(
            sampleText: String,
            ruleRegex: String?,
            maxSamples: Int = 5,
            isFullFile: Boolean = true,
            fallbackCandidates: List<TxtTocHelper.RuleCandidate>? = null,
            timeoutMs: Long = PREVIEW_DEFAULT_TIMEOUT_MS
        ): TocPreviewResult {
            val limit = maxSamples.coerceAtLeast(0)
            val normalizedText = sampleText.removePrefix("\uFEFF")
            val explicitPattern = if (!ruleRegex.isNullOrBlank()) {
                try {
                    Pattern.compile(ruleRegex, Pattern.MULTILINE)
                } catch (e: PatternSyntaxException) {
                    val detail = e.description?.takeIf { it.isNotBlank() }
                        ?: e.localizedMessage
                        ?: e.message
                        ?: "无效正则"
                    return TocPreviewResult(
                        sampleChapterCount = 0,
                        sampleTitles = emptyList(),
                        isFullFile = isFullFile,
                        errorMsg = "正则语法错误：$detail"
                    )
                }
            } else {
                if (fallbackCandidates.isNullOrEmpty()) {
                    return TocPreviewResult(0, emptyList(), isFullFile)
                }
                null
            }

            val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMs)

            val task = Callable<TocPreviewResult> {
                try {
                    val pattern = explicitPattern
                        ?: TxtTocHelper.selectBestRule(normalizedText, fallbackCandidates.orEmpty())
                        ?: return@Callable TocPreviewResult(0, emptyList(), isFullFile)

                    val matcher = pattern.matcher(BoundedCharSequence(normalizedText, deadlineNanos))
                    var count = 0
                    val samples = ArrayList<String>(limit)
                    var lastTitle: String? = null
                    var lastMatchEnd = 0
                    while (matcher.find()) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException()
                        }
                        val rawMatch = matcher.group()
                        if (TxtTocHelper.isLikelyProseFalsePositive(rawMatch)) {
                            continue
                        }
                        val cleanedTitle = TxtTocHelper.cleanChapterTitle(rawMatch)
                        if (cleanedTitle.isEmpty()) continue
                        val prevTitle = lastTitle
                        val gap = matcher.start() - lastMatchEnd
                        if (prevTitle != null && gap in 0..8) {
                            val between = normalizedText.substring(lastMatchEnd, matcher.start())
                            if (between.isBlank() &&
                                TxtTocHelper.isDuplicateDoubleHeading(prevTitle, cleanedTitle)
                            ) {
                                lastMatchEnd = matcher.end()
                                continue
                            }
                        }
                        count++
                        if (samples.size < limit) {
                            samples.add(cleanedTitle)
                        }
                        lastTitle = cleanedTitle
                        lastMatchEnd = matcher.end()
                    }
                    TocPreviewResult(
                        sampleChapterCount = count,
                        sampleTitles = samples,
                        isFullFile = isFullFile,
                        errorMsg = null
                    )
                } catch (_: PreviewAbortedException) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedException()
                    }
                    TocPreviewResult(
                        sampleChapterCount = 0,
                        sampleTitles = emptyList(),
                        isFullFile = isFullFile,
                        errorMsg = "正则匹配超时或过于复杂"
                    )
                } catch (_: StackOverflowError) {
                    TocPreviewResult(
                        sampleChapterCount = 0,
                        sampleTitles = emptyList(),
                        isFullFile = isFullFile,
                        errorMsg = "正则匹配超时或过于复杂"
                    )
                }
            }

            var future: Future<TocPreviewResult>? = null
            return try {
                val submitted = previewExecutor.submit(task)
                future = submitted
                submitted.get(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future?.cancel(true)
                TocPreviewResult(
                    sampleChapterCount = 0,
                    sampleTitles = emptyList(),
                    isFullFile = isFullFile,
                    errorMsg = "正则匹配超时或过于复杂"
                )
            } catch (_: RejectedExecutionException) {
                TocPreviewResult(
                    sampleChapterCount = 0,
                    sampleTitles = emptyList(),
                    isFullFile = isFullFile,
                    errorMsg = "正则匹配超时或过于复杂"
                )
            } catch (e: InterruptedException) {
                future?.cancel(true)
                Thread.currentThread().interrupt()
                throw e
            } catch (e: CancellationException) {
                future?.cancel(true)
                throw e
            } catch (e: ExecutionException) {
                if (e.cause is StackOverflowError || e.cause is PreviewAbortedException) {
                    TocPreviewResult(
                        sampleChapterCount = 0,
                        sampleTitles = emptyList(),
                        isFullFile = isFullFile,
                        errorMsg = "正则匹配超时或过于复杂"
                    )
                } else {
                    TocPreviewResult(
                        sampleChapterCount = 0,
                        sampleTitles = emptyList(),
                        isFullFile = isFullFile,
                        errorMsg = "正则匹配失败：${e.cause?.localizedMessage ?: e.localizedMessage ?: "未知错误"}"
                    )
                }
            }
        }

    }

    private val blank: Byte = 0x0a

    //默认从文件中获取数据的长度
    private val bufferSize = 512000

    //没有标题的时候，每个章节的最大长度
    private val maxLengthWithNoToc = 10 * 1024

    //使用正则划分目录，每个章节的最大允许长度
    private val maxLengthWithToc = 102400

    private var charset: Charset = book.fileCharset()

    private var txtBuffer: ByteArray? = null
    private var bufferStart = -1L
    private var bufferEnd = -1L

    private fun skipFully(bis: InputStream, bytesToSkip: Long): Long {
        var remaining = bytesToSkip
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = bis.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = bis.read(scratch, 0, min(remaining, scratch.size.toLong()).toInt())
                if (read == -1) break
                remaining -= read
            }
        }
        return bytesToSkip - remaining
    }

    /**
     * 获取目录
     */
    @Throws(FileNotFoundException::class, SecurityException::class, EmptyFileException::class)
    fun getChapterList(): ArrayList<BookChapter> {
        val modified = book.isLocalModified()
        if (book.charset == null || book.tocUrl.isBlank() || modified) {
            LocalBook.getBookInputStream(book).use { bis ->
                val buffer = ByteArray(bufferSize)
                val length = readFully(bis, buffer)
                if (length <= 0) throw EmptyFileException("Unexpected Empty Txt File")
                if (book.charset.isNullOrBlank() || modified) {
                    book.charset = EncodingDetect.getEncode(buffer.copyOf(length))
                }
                charset = book.fileCharset()
                if (book.tocUrl.isBlank() || modified) {
                    val blockContent = String(buffer, 0, length, charset)
                    book.tocUrl = getTocRule(blockContent)?.pattern() ?: ""
                }
            }
        }
        val (toc, wordCount) = analyze(book.tocUrl.toPattern(Pattern.MULTILINE))
        book.wordCount = StringUtils.wordCountFormat(wordCount)
        toc.forEachIndexed { index, bookChapter ->
            bookChapter.index = index
            bookChapter.bookUrl = book.bookUrl
            bookChapter.url = MD5Utils.md5Encode16(book.originName + index + bookChapter.title)
        }
        return toc
    }

    fun getContent(chapter: BookChapter): String {
        val start = chapter.start ?: return ""
        val end = chapter.end ?: return ""
        if (end <= start) {
            return ""
        }
        val countLong = end - start
        if (countLong > Int.MAX_VALUE) {
            return ""
        }
        val count = countLong.toInt()
        if (count > txtBufferSize) {
            // Single chapter exceeds cache window: read directly without buffering
            val directBuf = ByteArray(count)
            val actualRead = LocalBook.getBookInputStream(book).use { bis ->
                val skipped = skipFully(bis, start)
                if (skipped < start) 0 else readFully(bis, directBuf)
            }
            val rawContent = String(directBuf, 0, actualRead, charset)
            return TxtTocHelper.stripLeadingTitle(rawContent, chapter.title)
                .replace(padRegex, "　　")
        }

        if (txtBuffer == null || start < bufferStart || end > bufferEnd) {
            val alignedStart = txtBufferSize.toLong() * (start / txtBufferSize)
            val newBufferStart = if (end - alignedStart <= txtBufferSize) {
                alignedStart
            } else {
                start
            }
            val tempBuf = ByteArray(txtBufferSize)
            val readLen = LocalBook.getBookInputStream(book).use { bis ->
                val skipped = skipFully(bis, newBufferStart)
                if (skipped < newBufferStart) 0 else readFully(bis, tempBuf)
            }
            bufferStart = newBufferStart
            txtBuffer = if (readLen == txtBufferSize) tempBuf else tempBuf.copyOf(readLen)
            bufferEnd = bufferStart + readLen
        }

        val cached = txtBuffer
        val buffer = if (cached != null && start >= bufferStart && end <= bufferEnd) {
            cached.copyOfRange(
                (start - bufferStart).toInt(),
                (end - bufferStart).toInt()
            )
        } else {
            // Fallback if file was truncated before chapter.end
            val temp = ByteArray(count)
            val actualRead = LocalBook.getBookInputStream(book).use { bis ->
                val skipped = skipFully(bis, start)
                if (skipped < start) 0 else readFully(bis, temp)
            }
            if (actualRead == count) temp else temp.copyOf(actualRead)
        }

        val rawContent = String(buffer, charset)
        return TxtTocHelper.stripLeadingTitle(rawContent, chapter.title)
            .replace(padRegex, "　　")
    }

    /**
     * 按规则解析目录
     */
    private fun analyze(pattern: Pattern?): Pair<ArrayList<BookChapter>, Int> {
        if (pattern == null || pattern.pattern().isNullOrEmpty()) {
            return analyze()
        }
        val toc = arrayListOf<BookChapter>()
        var bookWordCount = 0
        LocalBook.getBookInputStream(book).use { bis ->
            var blockContent: String
            //加载章节
            var curOffset: Long = 0
            //读取的长度
            var length: Int
            var lastChapterWordCount = 0
            var lastRawTitleLength = 0
            val buffer = ByteArray(bufferSize)
            val bomRead = readFully(bis, buffer, 0, 3)
            var bufferStart = bomRead
            if (bomRead == 3 && Utf8BomUtils.hasBom(buffer)) {
                bufferStart = 0
                curOffset = 3
            }
            //获取文件中的数据到buffer，直到没有数据为止
            var eof = false
            while (!eof) {
                val toRead = bufferSize - bufferStart
                val readLen = readFully(bis, buffer, bufferStart, toRead)
                if (readLen < toRead) {
                    eof = true
                }
                if (readLen <= 0 && bufferStart <= 0) {
                    break
                }
                length = readLen
                var end = bufferStart + length
                if (!eof && end == bufferSize) {
                    var newlineCount = 0
                    for (i in bufferStart + length - 1 downTo 1) {
                        if (buffer[i] == blank) {
                            end = i
                            newlineCount++
                            // 保留最后一行到下一块，避免「标题 + 分隔线」刚好跨 512KB 块边界被劈开
                            if (newlineCount >= 2 || i < bufferSize / 2) {
                                break
                            }
                        }
                    }
                }
                //将数据转换成String, 不能超过length
                blockContent = String(buffer, 0, end, charset)
                buffer.copyInto(buffer, 0, end, bufferStart + length)
                bufferStart = bufferStart + length - end
                length = end
                val blockEndOffset = curOffset + length.toLong()
                //当前Block下使过的String的指针
                var seekPos = 0
                //进行正则匹配
                val matcher: Matcher = pattern.matcher(blockContent)
                //如果存在相应章节
                while (matcher.find()) { //获取匹配到的字符在字符串中的起始位置
                    val rawMatch = matcher.group()
                    if (TxtTocHelper.isLikelyProseFalsePositive(rawMatch)) {
                        continue
                    }
                    val chapterStart = matcher.start()
                    //获取章节内容
                    val chapterContent = blockContent.substring(seekPos, chapterStart)
                    val cleanedMatchTitle = TxtTocHelper.cleanChapterTitle(rawMatch)
                    // 跳过盗版站常见的连续重复双标题（含「第300章麻袍加老」紧跟「第三百零二章麻袍加老」），避免目录成倍重复
                    val prevChapter = toc.lastOrNull()
                    if (prevChapter != null
                        && lastChapterWordCount <= prevChapter.title.length + 8
                        && TxtTocHelper.isDuplicateDoubleHeading(prevChapter.title, cleanedMatchTitle)
                        && TxtTocHelper.stripLeadingTitle(chapterContent, prevChapter.title).isBlank()
                    ) {
                        continue
                    }
                    val chapterLength = chapterContent.toByteArray(charset).size.toLong()
                    val lastStart = toc.lastOrNull()?.start ?: curOffset
                    val contentEnd = if (seekPos == 0) curOffset + chapterLength else lastStart + chapterLength
                    if (book.getSplitLongChapter() && contentEnd - lastStart > maxLengthWithToc) {
                        val splitEnd = contentEnd.coerceIn(lastStart, blockEndOffset)
                        toc.lastOrNull()?.let {
                            it.end = it.start
                            it.tag = null
                        }
                        //章节字数太多进行拆分
                        val lastTitle = toc.lastOrNull()?.title
                        val skipTitleBytes = if (lastRawTitleLength > 0) {
                            lastRawTitleLength
                        } else {
                            lastTitle?.toByteArray(charset)?.size ?: 0
                        }
                        val splitStart = (lastStart + skipTitleBytes).coerceAtMost(splitEnd)
                        val (chapters, wordCount) = analyze(splitStart, splitEnd)
                        lastTitle?.let {
                            chapters.forEachIndexed { index, bookChapter ->
                                bookChapter.title = "$lastTitle(${index + 1})"
                            }
                        }
                        toc.addAll(chapters)
                        bookWordCount += wordCount
                        //创建当前章节
                        val curChapter = BookChapter()
                        curChapter.title = cleanedMatchTitle
                        curChapter.start = splitEnd
                        curChapter.end = splitEnd
                        toc.add(curChapter)
                        lastRawTitleLength = rawMatch.toByteArray(charset).size
                        lastChapterWordCount = 0
                    } else if (seekPos == 0 && chapterStart != 0) {
                        /**
                         * 如果 seekPos == 0 && chapterStart != 0 表示当前block处前面有一段内容
                         * 第一种情况一定是序章 第二种情况是上一个章节的内容
                         */
                        if (toc.isEmpty()) { //如果当前没有章节，那么就是序章
                            val qyEnd = (curOffset + chapterLength).coerceIn(curOffset, blockEndOffset)
                            //加入简介
                            if (chapterContent.isNotBlank()) {
                                val qyChapter = BookChapter()
                                qyChapter.title = "前言"
                                qyChapter.start = curOffset
                                qyChapter.end = qyEnd
                                qyChapter.wordCount =
                                    StringUtils.wordCountFormat(chapterContent.length)
                                toc.add(qyChapter)
                                book.intro = if (chapterContent.length <= 500) {
                                    chapterContent
                                } else {
                                    chapterContent.substring(0, 500)
                                }
                            }
                            //创建当前章节
                            val curChapter = BookChapter()
                            curChapter.title = cleanedMatchTitle
                            curChapter.start = qyEnd
                            curChapter.end = qyEnd
                            toc.add(curChapter)
                            lastRawTitleLength = rawMatch.toByteArray(charset).size
                        } else { //否则就block分割之后，上一个章节的剩余内容
                            //获取上一章节
                            val lastChapter = toc.last()
                            lastChapter.isVolume =
                                lastChapterWordCount <= lastChapter.title.length + 8
                                    && TxtTocHelper.stripLeadingTitle(chapterContent, lastChapter.title).isBlank()
                            //将当前段落添加上一章去
                            val newEnd = (lastChapter.end!! + chapterLength)
                                .coerceIn(lastChapter.start!!, blockEndOffset)
                            lastChapter.end = newEnd
                            lastChapterWordCount += chapterContent.length
                            lastChapter.wordCount =
                                StringUtils.wordCountFormat(lastChapterWordCount)
                            //创建当前章节
                            val curChapter = BookChapter()
                            curChapter.title = cleanedMatchTitle
                            curChapter.start = newEnd
                            curChapter.end = newEnd
                            toc.add(curChapter)
                            lastRawTitleLength = rawMatch.toByteArray(charset).size
                        }
                        bookWordCount += chapterContent.length
                        lastChapterWordCount = 0
                    } else {
                        if (toc.isNotEmpty()) { //获取章节内容
                            //获取上一章节
                            val lastChapter = toc.last()
                            lastChapter.isVolume =
                                lastChapterWordCount <= lastChapter.title.length + 8
                                    && TxtTocHelper.stripLeadingTitle(chapterContent, lastChapter.title).isBlank()
                            val baseEnd = if (seekPos == 0) lastChapter.end!! else lastChapter.start!!
                            val newEnd = (baseEnd + chapterLength)
                                .coerceIn(lastChapter.start!!, blockEndOffset)
                            lastChapter.end = newEnd
                            val chapterWords = if (seekPos == 0) {
                                lastChapterWordCount + chapterContent.length
                            } else {
                                chapterContent.length
                            }
                            lastChapter.wordCount =
                                StringUtils.wordCountFormat(chapterWords)
                            //创建当前章节
                            val curChapter = BookChapter()
                            curChapter.title = cleanedMatchTitle
                            curChapter.start = newEnd
                            curChapter.end = newEnd
                            toc.add(curChapter)
                            lastRawTitleLength = rawMatch.toByteArray(charset).size
                        } else { //如果章节不存在则创建章节
                            val curChapter = BookChapter()
                            curChapter.title = cleanedMatchTitle
                            curChapter.start = curOffset
                            curChapter.end = curOffset
                            curChapter.wordCount =
                                StringUtils.wordCountFormat(chapterContent.length)
                            toc.add(curChapter)
                            lastRawTitleLength = rawMatch.toByteArray(charset).size
                        }
                        bookWordCount += chapterContent.length
                        lastChapterWordCount = 0
                    }
                    //设置指针偏移
                    seekPos += chapterContent.length
                }
                val wordCount = blockContent.length - seekPos
                bookWordCount += wordCount
                lastChapterWordCount += wordCount
                //block的偏移点
                curOffset += length.toLong()
                //设置上一章的结尾
                toc.lastOrNull()?.let {
                    if (it.start!! > curOffset) {
                        it.start = curOffset
                    }
                    it.end = maxOf(it.start!!, curOffset)
                    it.wordCount = StringUtils.wordCountFormat(lastChapterWordCount)
                }
            }
            toc.lastOrNull()?.let { chapter ->
                //章节字数太多进行拆分
                if (book.getSplitLongChapter() && chapter.end!! - chapter.start!! > maxLengthWithToc) {
                    val end = chapter.end!!
                    chapter.end = chapter.start
                    chapter.tag = null
                    val lastTitle = chapter.title
                    val skipTitleBytes = if (lastRawTitleLength > 0) {
                        lastRawTitleLength
                    } else {
                        lastTitle.toByteArray(charset).size
                    }
                    val splitStart = (chapter.start!! + skipTitleBytes).coerceAtMost(end)
                    val (chapters, _) = analyze(splitStart, end)
                    chapters.forEachIndexed { index, bookChapter ->
                        bookChapter.title = "$lastTitle(${index + 1})"
                    }
                    toc.addAll(chapters)
                }
            }
        }
        return toc to bookWordCount
    }

    /**
     * 无规则拆分目录
     */
    private fun analyze(
        fileStart: Long = 0L, fileEnd: Long = Long.MAX_VALUE
    ): Pair<ArrayList<BookChapter>, Int> {
        val toc = arrayListOf<BookChapter>()
        var bookWordCount = 0
        LocalBook.getBookInputStream(book).use { bis ->
            //block的个数
            var blockPos = 0
            //加载章节
            var curOffset: Long = 0
            var chapterPos = 0
            //读取的长度
            var length = 0
            var lastChapterWordCount = 0
            var lastRawTitleLength = 0
            val buffer = ByteArray(bufferSize)
            var bufferStart = 0
            if (fileStart == 0L) {
                val bomRead = readFully(bis, buffer, 0, 3)
                if (bomRead == 3 && Utf8BomUtils.hasBom(buffer)) {
                    bufferStart = 0
                    curOffset = 3
                } else {
                    bufferStart = bomRead
                }
            } else {
                skipFully(bis, fileStart)
                curOffset = fileStart
                bufferStart = 0
            }
            //获取文件中的数据到buffer，直到没有数据为止
            while (fileEnd - curOffset - bufferStart > 0 && bis.read(
                    buffer, bufferStart, min(
                        (bufferSize - bufferStart).toLong(), fileEnd - curOffset - bufferStart
                    ).toInt()
                ).also { length = it } > 0
            ) {
                blockPos++
                //章节在buffer的偏移量
                var chapterOffset = 0
                //当前剩余可分配的长度
                length += bufferStart
                var strLength = length
                //分章的位置
                chapterPos = 0
                while (strLength > 0) {
                    chapterPos++
                    //是否长度超过一章
                    if (strLength > maxLengthWithNoToc) { //在buffer中一章的终止点
                        var end = length
                        //寻找换行符作为终止点
                        for (i in chapterOffset + maxLengthWithNoToc until length) {
                            if (buffer[i] == blank) {
                                end = i
                                break
                            }
                        }
                        val content = String(buffer, chapterOffset, end - chapterOffset, charset)
                        bookWordCount += content.length
                        lastChapterWordCount = content.length
                        val chapter = BookChapter()
                        chapter.title = "第${blockPos}章($chapterPos)"
                        chapter.start = toc.lastOrNull()?.end ?: curOffset
                        chapter.end = chapter.start!! + end - chapterOffset
                        chapter.wordCount = StringUtils.wordCountFormat(content.length)
                        toc.add(chapter)
                        //减去已经被分配的长度
                        strLength -= (end - chapterOffset)
                        //设置偏移的位置
                        chapterOffset = end
                    } else {
                        buffer.copyInto(buffer, 0, length - strLength, length)
                        length -= strLength
                        bufferStart = strLength
                        strLength = 0
                    }
                }
                //block的偏移点
                curOffset += length.toLong()
            }
            //设置结尾章节
            val content = String(buffer, 0, bufferStart, charset)
            bookWordCount += content.length
            if (bufferStart > 100 || toc.isEmpty()) {
                val chapter = BookChapter()
                chapter.title = "第${blockPos}章(${chapterPos})"
                chapter.start = toc.lastOrNull()?.end ?: curOffset
                chapter.end = chapter.start!! + bufferStart
                chapter.wordCount = StringUtils.wordCountFormat(content.length)
                toc.add(chapter)
            } else {
                val wordCount = lastChapterWordCount + content.length
                toc.lastOrNull()?.let {
                    it.end = it.end!! + bufferStart
                    it.wordCount = StringUtils.wordCountFormat(wordCount)
                }
            }
        }
        return toc to bookWordCount
    }

    /**
     * 获取合适的目录规则
     */
    private fun getTocRule(content: String): Pattern? {
        val candidates = getTocRules().map {
            TxtTocHelper.RuleCandidate(
                name = it.name,
                rule = it.rule,
                id = it.id,
                serialNumber = it.serialNumber
            )
        }
        return TxtTocHelper.selectBestRule(content, candidates) { candidate, e ->
            AppLog.put("TXT目录规则正则语法错误:${candidate.name}\n$e", e)
        }
    }

    /**
     * 获取启用的目录规则
     */
    private fun getTocRules(): List<TxtTocRule> {
        var rules = appDb.txtTocRuleDao.enabled
        if (appDb.txtTocRuleDao.count == 0) {
            rules = DefaultData.txtTocRules.apply {
                appDb.txtTocRuleDao.insert(*this.toTypedArray())
            }.filter {
                it.enable
            }
        }
        return rules
    }

}