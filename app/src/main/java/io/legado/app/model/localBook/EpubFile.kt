package io.legado.app.model.localBook

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.RubyText
import io.legado.app.utils.FileUtils
import io.legado.app.utils.HtmlFormatter
import io.legado.app.utils.isXml
import io.legado.app.utils.printOnDebug
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.domain.Resource
import me.ag2s.epublib.domain.TOCReference
import me.ag2s.epublib.epub.EpubReader
import me.ag2s.epublib.util.zip.AndroidZipFile
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.Elements
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset

class EpubFile(var book: Book) {

    companion object : BaseLocalBookParse {
        private var eFile: EpubFile? = null

        @Synchronized
        private fun getEFile(book: Book): EpubFile {
            if (eFile == null || eFile?.book?.bookUrl != book.bookUrl) {
                eFile?.close()
                eFile = EpubFile(book)
                //对于Epub文件默认不启用替换
                //io.legado.app.data.entities.Book getUseReplaceRule
                return eFile!!
            }
            eFile?.book = book
            return eFile!!
        }

        @Synchronized
        override fun getChapterList(book: Book): ArrayList<BookChapter> {
            return getEFile(book).getChapterList()
        }

        @Synchronized
        override fun getContent(book: Book, chapter: BookChapter): String? {
            return getEFile(book).getContent(chapter)
        }

        @Synchronized
        override fun getImage(
            book: Book,
            href: String
        ): InputStream? {
            return getEFile(book).getImage(href)
        }

        @Synchronized
        override fun upBookInfo(book: Book) {
            return getEFile(book).upBookInfo()
        }

        @Synchronized
        fun clear() {
            eFile?.close()
            eFile = null
        }
    }

    private var mCharset: Charset = Charsets.UTF_8

    private fun resourceCharset(res: Resource): Charset {
        val encoding = res.inputEncoding
        if (encoding.isNullOrBlank()) return mCharset
        return runCatching { Charset.forName(encoding) }.getOrDefault(Charsets.UTF_8)
    }

    fun close() {
        val zip = androidZipFile
        androidZipFile = null
        val pfd = fileDescriptor
        fileDescriptor = null
        if (zip != null) {
            runCatching { zip.close() }
        } else {
            runCatching { pfd?.close() }
        }
        epubBook = null
        epubBookContents = null
    }

    /**
     *持有引用，避免被回收
     */
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var androidZipFile: AndroidZipFile? = null
    private var epubBook: EpubBook? = null
        get() {
            if (field == null || fileDescriptor == null) {
                field = readEpub()
            }
            return field
        }
    private var epubBookContents: List<Resource>? = null
        get() {
            if (field == null || fileDescriptor == null) {
                field = epubBook?.contents
            }
            return field
        }

    init {
        upBookCover(true)
    }

    /**
     * 重写epub文件解析代码，直接读出压缩包文件生成Resources给epublib，这样的好处是可以逐一修改某些文件的格式错误
     */
    private fun readEpub(): EpubBook? {
        return kotlin.runCatching {
            //ContentScheme拷贝到私有文件夹采用懒加载防止OOM
            //val zipFile = BookHelp.getEpubFile(book)
            BookHelp.getBookPFD(book)?.let { pfd ->
                var zipFile: AndroidZipFile? = null
                try {
                    zipFile = AndroidZipFile(pfd, book.originName)
                    val parsed = EpubReader().readEpubLazy(zipFile, "utf-8")
                    val prevZip = androidZipFile
                    val prevPfd = fileDescriptor
                    androidZipFile = zipFile
                    fileDescriptor = pfd
                    if (prevZip != null) {
                        runCatching { prevZip.close() }
                    } else if (prevPfd != null) {
                        runCatching { prevPfd.close() }
                    }
                    parsed
                } catch (t: Throwable) {
                    if (zipFile != null) {
                        runCatching { zipFile.close() }
                    } else {
                        runCatching { pfd.close() }
                    }
                    throw t
                }
            }
        }.onFailure {
            AppLog.put("读取Epub文件失败\n${it.localizedMessage}", it)
            it.printOnDebug()
        }.getOrThrow()
    }

    private fun getContent(chapter: BookChapter): String? {
        if (chapter.isVolume && chapter.url.startsWith("skip:")) {
            return ""
        }
        /*获取当前章节文本*/
        val contents = epubBookContents ?: return null
        val nextChapterFirstResourceHref = chapter.getVariable("nextUrl").substringBeforeLast("#")
        val currentChapterFirstResourceHref = chapter.url.substringBeforeLast("#")
        val splitStart = chapter.getVariable("splitStart").toIntOrNull()
        val splitEnd = chapter.getVariable("splitEnd").toIntOrNull()
        val isLastChapter = nextChapterFirstResourceHref.isBlank()
        val startFragmentId = chapter.startFragmentId
        val endFragmentId = chapter.endFragmentId
        val elements = Elements()
        val externalDocCache = HashMap<String, Element?>()
        val externalDocLoader: (String) -> Element? = { resolvedHref ->
            val key = EpubDomHelper.decodeUriPath(resolvedHref)
                .replace('\\', '/')
                .trimStart('/')
            if (externalDocCache.containsKey(key)) {
                externalDocCache[key]
            } else {
                val loaded = loadExternalBody(key)
                externalDocCache[key] = loaded
                loaded
            }
        }
        var findChapterFirstSource = false
        val includeNextChapterResource = !endFragmentId.isNullOrBlank()
        /*一些书籍依靠href索引的resource会包含多个章节，需要依靠fragmentId来截取到当前章节的内容*/
        /*注:这里较大增加了内容加载的时间，所以首次获取内容后可存储到本地cache，减少重复加载*/
        for (res in contents) {
            if (!findChapterFirstSource) {
                if (currentChapterFirstResourceHref != res.href) continue
                findChapterFirstSource = true
                // 第一个xhtml文件：仅当下一章仍在同一文件内时才传入 endFragmentId
                val firstEndFragmentId = if (!isLastChapter && res.href == nextChapterFirstResourceHref) {
                    endFragmentId
                } else {
                    null
                }
                elements.add(
                    getBody(
                        res,
                        startFragmentId,
                        firstEndFragmentId,
                        splitStart,
                        splitEnd,
                        externalDocLoader,
                    )
                )
                // 二次拆章仅读取当前单个资源，或者已经遍历到下一章节的内容时停止
                if (splitStart != null || (!isLastChapter && res.href == nextChapterFirstResourceHref)) break
                continue
            }
            if (nextChapterFirstResourceHref != res.href) {
                // 其余部分
                elements.add(getBody(res, null, null, externalDocLoader = externalDocLoader))
            } else {
                // 下一章节的第一个xhtml
                if (includeNextChapterResource) {
                    //有Fragment 则添加到上一章节
                    elements.add(getBody(res, null, endFragmentId, externalDocLoader = externalDocLoader))
                }
                break
            }
        }
        //title标签中的内容不需要显示在正文中，去除
        elements.select("title").remove()
        elements.select("[style~=(?i)(?:^|;)\\s*display\\s*:\\s*none\\s*(?:;|\$)]").remove()
        elements.select("img[src=\"cover.jpeg\"]").forEachIndexed { i, it ->
            if (i > 0) it.remove()
        }
        elements.select("img").forEach {
            if (it.attributesSize() <= 1) {
                return@forEach
            }
            val src = it.attr("src")
            it.clearAttributes()
            it.attr("src", src)
        }
        val tag = Book.rubyTag
        if (book.getDelTag(tag)) {
            elements.select("rp, rt").remove()
        } else {
            elements.select("ruby").forEach { rubyElement ->
                if (rubyElement.parent() == null) {
                    return@forEach
                }
                val encoded = EpubDomHelper.encodeRubyElement(rubyElement)
                if (encoded.isNotEmpty()) {
                    rubyElement.replaceWith(TextNode(encoded))
                }
            }
        }
        val html = elements.outerHtml()
        return EpubDomHelper.unescapeTextKeepingImgTags(HtmlFormatter.formatKeepImg(html))
    }

    private fun loadExternalBody(resolvedHref: String): Element? {
        val resources = epubBook?.resources ?: return null
        val normalizedHref = resolvedHref.replace('\\', '/').trimStart('/')
        val res = resources.getByHref(normalizedHref)
            ?: resources.all.firstOrNull {
                EpubDomHelper.decodeUriPath(it.href)
                    .replace('\\', '/')
                    .trimStart('/')
                    .equals(normalizedHref, ignoreCase = true)
            }
            ?: return null
        if (!isHtmlResource(res)) return null
        return runCatching {
            Jsoup.parse(String(res.data, resourceCharset(res))).body().apply {
                select("script, style").remove()
            }
        }.getOrNull()
    }

    private fun isHtmlResource(res: Resource): Boolean {
        val mt = res.mediaType?.name?.trim()
        if (!mt.isNullOrEmpty()) {
            if (mt.startsWith("image/", ignoreCase = true)) return false
            return mt.contains("htm", ignoreCase = true) || mt.contains("xml", ignoreCase = true)
        }
        val ext = res.href.substringBefore('#').substringBefore('?')
            .substringAfterLast('.', "")
            .lowercase()
        return ext == "xhtml" || ext == "html" || ext == "htm" || ext == "xml"
    }

    private fun getBody(
        res: Resource,
        startFragmentId: String?,
        endFragmentId: String?,
        splitStart: Int? = null,
        splitEnd: Int? = null,
        externalDocLoader: ((String) -> Element?)? = null,
    ): Element {
        // Jsoup可能会修复不规范的xhtml文件 解析处理后再获取
        val fullBody = Jsoup.parse(String(res.data, resourceCharset(res))).body()
        fullBody.select("script, style").remove()

        /**
         * 仅在确认为封面/扉页且正文无大段文字时替换为 cover.jpeg，
         * 避免路径中恰好包含 cover（如 discovery.xhtml）的正文章节被误替换。
         */
        if (startFragmentId.isNullOrBlank()
            && endFragmentId.isNullOrBlank()
            && splitStart == null
            && epubBook?.coverImage != null
            && EpubDomHelper.isCoverPage(res.href, fullBody)
        ) {
            return Jsoup.parseBodyFragment("<img src=\"cover.jpeg\" />")
        }

        val bodyElement = if (splitStart != null && splitEnd != null) {
            EpubDomHelper.extractBlockIndexRange(fullBody, splitStart, splitEnd)
        } else {
            EpubDomHelper.extractBodyRange(fullBody, startFragmentId, endFragmentId)
        }

        /*选择去除正文中的H标签，部分书籍标题与阅读标题重复待优化*/
        val tag = Book.hTag
        if (book.getDelTag(tag)) {
            bodyElement.run {
                select("h1, h2, h3, h4, h5, h6").remove()
                //getElementsMatchingOwnText(chapter.title)?.remove()
            }
        }
        EpubDomHelper.encodeFootnotes(
            doc = bodyElement,
            currentHref = res.href,
            externalDocLoader = externalDocLoader,
            fallbackSameDoc = fullBody.takeIf { it !== bodyElement },
        )
        bodyElement.select("image").forEach {
            val imgHref = it.attr("xlink:href").ifBlank { it.attr("href") }
            it.tagName("img", Parser.NamespaceHtml)
            if (imgHref.isNotBlank()) {
                it.attr("src", imgHref)
            }
        }
        bodyElement.select("img").forEach {
            val rawSrc = it.attr("src").trim()
            if (rawSrc.isEmpty() || rawSrc.startsWith("data:", ignoreCase = true)) {
                return@forEach
            }
            val resolvedHref = EpubDomHelper.resolveRelativeHref(res.href, rawSrc)
            it.attr("src", resolvedHref)
        }
        return bodyElement
    }

    private fun materializeImageStream(res: Resource?): InputStream? {
        return res?.inputStream?.use { ByteArrayInputStream(it.readBytes()) }
    }

    private fun getImage(href: String): InputStream? {
        if (href == "cover.jpeg") {
            return materializeImageStream(
                epubBook?.coverImage ?: epubBook?.let { findFallbackCoverResource(it) }
            )
        }
        if (href.startsWith("data:image/", ignoreCase = true)) {
            val bytes = EpubDomHelper.decodeDataImageUri(href)
            if (bytes != null) return ByteArrayInputStream(bytes)
        }
        val resources = epubBook?.resources ?: return null
        val decoded = EpubDomHelper.decodeUriPath(href)
        val trimmed = decoded.trimStart('/')
        resources.getByHref(decoded)?.let { return materializeImageStream(it) }
        if (trimmed != decoded) {
            resources.getByHref(trimmed)?.let { return materializeImageStream(it) }
        }
        if (href != decoded) {
            resources.getByHref(href)?.let { return materializeImageStream(it) }
        }
        val match = resources.all.firstOrNull { res ->
            val resHref = EpubDomHelper.decodeUriPath(res.href).trimStart('/')
            resHref.equals(trimmed, ignoreCase = true)
        }
        return materializeImageStream(match)
    }

    private fun findFallbackCoverResource(eBook: EpubBook): Resource? {
        // 1. Inspect the first 2 spine HTML pages for an explicit cover image
        val spineHtmls = eBook.contents.orEmpty()
            .filter { it.mediaType.toString().contains("htm", ignoreCase = true) }
            .take(2)
        for ((idx, res) in spineHtmls.withIndex()) {
            val body = runCatching {
                Jsoup.parse(String(res.data, resourceCharset(res))).body()
            }.getOrNull() ?: continue
            if (idx > 0 && !EpubDomHelper.isCoverPage(res.href, body)) continue
            val imgEl = body.selectFirst("img[src], image[xlink|href], image[href]") ?: continue
            val rawSrc = imgEl.attr("src")
                .ifBlank { imgEl.attr("xlink:href") }
                .ifBlank { imgEl.attr("href") }
                .trim()
            if (rawSrc.isEmpty() || rawSrc.startsWith("data:", ignoreCase = true)) continue
            val resolved = EpubDomHelper.resolveRelativeHref(res.href, rawSrc).trimStart('/')
            val found = eBook.resources.getByHref(resolved)
                ?: eBook.resources.all.firstOrNull {
                    EpubDomHelper.decodeUriPath(it.href).trimStart('/').equals(resolved, ignoreCase = true)
                }
            if (found != null) return found
        }
        // 2. Fallback to any image resource named like "cover"
        return eBook.resources.all.firstOrNull { res ->
            val mt = res.mediaType?.name.orEmpty()
            val fileName = res.href.substringAfterLast('/').lowercase()
            mt.startsWith("image/", ignoreCase = true) && fileName.contains("cover")
        }
    }

    private fun upBookCover(fastCheck: Boolean = false) {
        try {
            epubBook?.let { eBook ->
                if (book.coverUrl.isNullOrEmpty()) {
                    book.coverUrl = LocalBook.getCoverPath(book)
                }
                if (fastCheck && File(book.coverUrl!!).exists()) {
                    return
                }
                val coverRes = eBook.coverImage ?: findFallbackCoverResource(eBook)
                coverRes?.inputStream?.use { input ->
                    val cover = BitmapFactory.decodeStream(input)
                    if (cover != null) {
                        FileOutputStream(FileUtils.createFileIfNotExist(book.coverUrl!!)).use { out ->
                            cover.compress(Bitmap.CompressFormat.JPEG, 90, out)
                            out.flush()
                        }
                        cover.recycle()
                    }
                } ?: AppLog.putDebug("Epub: 封面获取为空. path: ${book.bookUrl}")
            }
        } catch (e: Exception) {
            AppLog.put("加载书籍封面失败\n${e.localizedMessage}", e)
            e.printOnDebug()
        }
    }

    private fun upBookInfo() {
        if (epubBook == null) {
            close()
            if (eFile === this) {
                eFile = null
            }
            book.intro = "书籍导入异常"
        } else {
            upBookCover()
            val metadata = epubBook!!.metadata
            book.name = metadata.firstTitle
            if (book.name.isEmpty()) {
                book.name = book.originName.replace(".epub", "")
            }

            if (metadata.authors.isNotEmpty()) {
                val author =
                    metadata.authors[0].toString().replace("^, |, $".toRegex(), "")
                book.author = author
            }
            if (metadata.descriptions.isNotEmpty()) {
                val desc = metadata.descriptions[0]
                book.intro = if (desc.isXml()) {
                    Jsoup.parse(metadata.descriptions[0]).text()
                } else {
                    desc
                }
            }
        }
    }

    private fun getChapterList(): ArrayList<BookChapter> {
        val chapterList = ArrayList<BookChapter>()
        epubBook?.let { eBook ->
            val refs = eBook.tableOfContents.tocReferences
            if (refs == null || refs.isEmpty()) {
                AppLog.putDebug("Epub: NCX file parse error, check the file: ${book.bookUrl}")
                val spineReferences = eBook.spine.spineReferences
                var i = 0
                val size = spineReferences.size
                while (i < size) {
                    val resource = spineReferences[i].resource
                    var title = resource.title
                    if (TextUtils.isEmpty(title)) {
                        try {
                            val doc =
                                Jsoup.parse(String(resource.data, resourceCharset(resource)))
                            val elements = doc.getElementsByTag("title")
                            if (elements.isNotEmpty()) {
                                title = elements[0].text()
                            }
                        } catch (e: IOException) {
                            e.printStackTrace()
                        }
                    }
                    val chapter = BookChapter()
                    chapter.index = i
                    chapter.bookUrl = book.bookUrl
                    chapter.url = resource.href
                    if (i == 0 && title.isEmpty()) {
                        chapter.title = "封面"
                    } else {
                        chapter.title = title
                    }
                    chapterList.lastOrNull()?.putVariable("nextUrl", chapter.url)
                    chapterList.add(chapter)
                    i++
                }
            } else {
                lastContentChapter = null
                parseFirstPage(chapterList, refs)
                parseMenu(chapterList, refs, 0)
                deduplicateSameUrlVolumeHeaders(chapterList)
            }
            if (book.getSplitLongChapter()) {
                expandOversizedSingleResourceChapters(chapterList)
            }
            for (i in chapterList.indices) {
                chapterList[i].index = i
            }
        }
        return chapterList
    }

    /**
     * 兼容平级或多层卷标题与首话指向同一 xhtml 的 EPUB（避免 LocalBook LinkedHashSet 因 url 重复吞掉第一话）。
     */
    private fun deduplicateSameUrlVolumeHeaders(chapterList: ArrayList<BookChapter>) {
        if (chapterList.size < 2) return
        var changed = false
        for (i in 0 until chapterList.lastIndex) {
            val cur = chapterList[i]
            val next = chapterList[i + 1]
            if (!cur.url.startsWith("skip:") && !next.url.startsWith("skip:") && cur.url == next.url) {
                cur.isVolume = true
                cur.url = "skip:vol:$i:${cur.url}"
                cur.startFragmentId = null
                cur.endFragmentId = null
                cur.putVariable("nextUrl", "")
                changed = true
            }
        }
        if (changed) {
            var prevContent: BookChapter? = null
            for (ch in chapterList) {
                if (ch.isVolume && ch.url.startsWith("skip:")) continue
                prevContent?.endFragmentId = ch.startFragmentId
                prevContent?.putVariable("nextUrl", ch.url)
                prevContent = ch
            }
            prevContent?.endFragmentId = null
            prevContent?.putVariable("nextUrl", "")
        }
    }

    /**
     * 对超大单 XHTML 章节（如无细目录的合并 EPUB）按正文标题做二次拆章兜底。
     */
    private fun expandOversizedSingleResourceChapters(chapterList: ArrayList<BookChapter>) {
        val contents = epubBookContents ?: return
        if (chapterList.isEmpty()) return

        val hrefCounts = HashMap<String, Int>()
        val spineIndexByHref = HashMap<String, Int>(contents.size)
        contents.forEachIndexed { idx, res -> spineIndexByHref[res.href] = idx }
        for (ch in chapterList) {
            if (ch.isVolume && ch.url.startsWith("skip:")) continue
            val href = ch.url.substringBeforeLast("#")
            hrefCounts[href] = (hrefCounts[href] ?: 0) + 1
        }

        val expanded = ArrayList<BookChapter>(chapterList.size)
        var changed = false
        for (ch in chapterList) {
            if (ch.isVolume
                || !ch.startFragmentId.isNullOrBlank()
                || !ch.endFragmentId.isNullOrBlank()
            ) {
                expanded.add(ch)
                continue
            }
            val href = ch.url.substringBeforeLast("#")
            val nextUrl = ch.getVariable("nextUrl")
            val nextHref = nextUrl.substringBeforeLast("#")
            val spineIdx = spineIndexByHref[href]
            val nextSpineIdx = if (nextHref.isNotBlank()) spineIndexByHref[nextHref] else contents.size
            val spansSingleSpineResource = spineIdx != null && nextSpineIdx != null && (nextSpineIdx - spineIdx) == 1
            if (hrefCounts[href] != 1 || !spansSingleSpineResource) {
                expanded.add(ch)
                continue
            }
            val res = contents[spineIdx]
            if (res.data.size < 45_000) {
                expanded.add(ch)
                continue
            }
            val body = kotlin.runCatching {
                Jsoup.parse(String(res.data, resourceCharset(res))).body().apply {
                    select("script, style").remove()
                }
            }.getOrNull()
            val subChapters = body?.let { EpubDomHelper.detectOversizedSubChapters(it) }.orEmpty()
            if (subChapters.size < 2) {
                expanded.add(ch)
                continue
            }
            changed = true
            subChapters.forEachIndexed { subIdx, sub ->
                val subChapter = BookChapter()
                subChapter.bookUrl = book.bookUrl
                subChapter.title = sub.title
                subChapter.url = "$href#__split_$subIdx"
                subChapter.putVariable("splitStart", sub.startBlockIndex.toString())
                subChapter.putVariable("splitEnd", sub.endBlockIndex.toString())
                if (subIdx == subChapters.lastIndex && nextUrl.isNotBlank()) {
                    subChapter.putVariable("nextUrl", nextUrl)
                } else if (subIdx < subChapters.lastIndex) {
                    subChapter.putVariable("nextUrl", "$href#__split_${subIdx + 1}")
                }
                expanded.add(subChapter)
            }
        }
        if (changed) {
            chapterList.clear()
            chapterList.addAll(expanded)
        }
    }

    /*获取书籍起始页内容。部分书籍第一章之前存在封面，引言，扉页等内容*/
    /*tile获取不同书籍风格杂乱，格式化处理待优化*/
    private var durIndex = 0
    private var lastContentChapter: BookChapter? = null

    private fun findFirstResourceRef(refs: List<TOCReference>?): TOCReference? {
        refs?.forEach { ref ->
            if (ref.resource != null) return ref
            findFirstResourceRef(ref.children)?.let { return it }
        }
        return null
    }

    private fun parseFirstPage(
        chapterList: ArrayList<BookChapter>,
        refs: List<TOCReference>?
    ) {
        val contents = epubBook?.contents
        if (epubBook == null || contents == null || refs == null) return
        val firstRef = findFirstResourceRef(refs) ?: return
        var i = 0
        durIndex = 0
        while (i < contents.size) {
            val content = contents[i]
            if (!content.mediaType.toString().contains("htm", ignoreCase = true)) {
                i++
                continue
            }
            /**
             * 检索到第一章href停止
             * completeHref可能有fragment(#id) 必须去除
             * fix https://github.com/gedoor/legado/issues/1932
             */
            if (firstRef.completeHref.substringBeforeLast("#") == content.href) break
            val chapter = BookChapter()
            var title = EpubDomHelper.cleanTocTitle(content.title)
            if (TextUtils.isEmpty(title)) {
                val elements = Jsoup.parse(
                    String(content.data, resourceCharset(content))
                ).getElementsByTag("title")
                title =
                    if (elements.isNotEmpty() && elements[0].text().isNotBlank())
                        EpubDomHelper.cleanTocTitle(elements[0].text())
                    else
                        "--卷首--"
            }
            chapter.bookUrl = book.bookUrl
            chapter.title = title
            chapter.url = content.href
            chapter.startFragmentId =
                if (content.href.substringAfter("#") == content.href) null
                else content.href.substringAfter("#")

            lastContentChapter?.endFragmentId = chapter.startFragmentId
            lastContentChapter?.putVariable("nextUrl", chapter.url)
            chapterList.add(chapter)
            lastContentChapter = chapter
            durIndex++
            i++
        }
    }

    private fun parseMenu(
        chapterList: ArrayList<BookChapter>,
        refs: List<TOCReference>?,
        level: Int
    ) {
        refs?.forEach { ref ->
            val hasChildren = !ref.children.isNullOrEmpty()
            val cleanTitle = EpubDomHelper.cleanTocTitle(ref.title)
            if (ref.resource != null) {
                val firstChildHref = if (hasChildren) {
                    findFirstResourceRef(ref.children)?.completeHref
                } else {
                    null
                }
                if (hasChildren && firstChildHref == ref.completeHref) {
                    // 卷名与首个子章节指向同一位置，仅作为卷标题展示，不重复正文内容
                    val volumeChapter = BookChapter()
                    volumeChapter.bookUrl = book.bookUrl
                    volumeChapter.title = cleanTitle.ifEmpty { ref.title.orEmpty() }
                    volumeChapter.url = "skip:vol:$durIndex:${ref.completeHref}"
                    volumeChapter.isVolume = true
                    chapterList.add(volumeChapter)
                    durIndex++
                } else {
                    val chapter = BookChapter()
                    chapter.bookUrl = book.bookUrl
                    chapter.title = cleanTitle.ifEmpty { ref.title.orEmpty() }
                    chapter.url = ref.completeHref
                    chapter.startFragmentId = ref.fragmentId
                    chapter.isVolume = hasChildren
                    lastContentChapter?.endFragmentId = chapter.startFragmentId
                    lastContentChapter?.putVariable("nextUrl", chapter.url)
                    chapterList.add(chapter)
                    lastContentChapter = chapter
                    durIndex++
                }
            } else if (hasChildren && cleanTitle.isNotEmpty()) {
                // 无链接的纯卷标题节点，单独建卷章，避免误改上一章的 isVolume
                val volumeChapter = BookChapter()
                volumeChapter.bookUrl = book.bookUrl
                volumeChapter.title = cleanTitle
                volumeChapter.url = "skip:vol:$durIndex"
                volumeChapter.isVolume = true
                chapterList.add(volumeChapter)
                durIndex++
            }
            if (hasChildren) {
                parseMenu(chapterList, ref.children, level + 1)
            }
        }
    }


    protected fun finalize() {
        close()
    }

}
