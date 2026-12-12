package io.legado.app.api.controller

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import androidx.core.graphics.drawable.toBitmap
import com.bumptech.glide.Glide
import io.legado.app.api.ReturnData
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.help.AppWebDav
import io.legado.app.help.CacheManager
import io.legado.app.help.book.BookContent
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isLocal
import io.legado.app.help.config.AppConfig
import io.legado.app.help.glide.ImageLoader
import io.legado.app.model.BookCover
import io.legado.app.model.ImageProvider
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.GSON
import io.legado.app.utils.cnCompare
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import splitties.init.appCtx
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

class WebImageData(
    val bytes: ByteArray,
    val contentType: String
)

object BookController {

    private val defaultCoverCache by lazy { WeakHashMap<Drawable, ByteArray>() }

    private val allowedBookExtensions = setOf(
        "txt", "epub", "umd", "mobi", "azw", "azw3",
        "cbz", "zip", "rar", "7z", "pdf"
    )

    private fun compressBitmap(
        bitmap: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int
    ): ByteArray {
        return ByteArrayOutputStream().use { outputStream ->
            if (!bitmap.compress(format, quality, outputStream)) {
                throw IllegalStateException("图片编码失败")
            }
            outputStream.toByteArray()
        }
    }

    private fun getDefaultCoverBytes(): ByteArray {
        val drawable = BookCover.defaultDrawable
        synchronized(defaultCoverCache) {
            defaultCoverCache[drawable]?.let { return it }
        }
        val ftDefault = Glide.with(appCtx)
            .asBitmap()
            .load(drawable.toBitmap())
            .override(84, 112)
            .centerCrop()
            .submit()
        val bytes = try {
            compressBitmap(ftDefault.get(3, TimeUnit.SECONDS), Bitmap.CompressFormat.JPEG, 82)
        } finally {
            Glide.with(appCtx).clear(ftDefault)
        }
        synchronized(defaultCoverCache) {
            defaultCoverCache[drawable] = bytes
        }
        return bytes
    }

    private fun buildWebChapterPayload(title: String, bookContent: BookContent): Map<String, Any> {
        val paragraphs = ArrayList<Map<String, Any>>(bookContent.textList.size)
        for (i in bookContent.textList.indices) {
            val rubySpans = bookContent.rubyList.getOrNull(i).orEmpty()
                .map { mapOf("s" to it.start, "e" to it.end, "r" to it.ruby) }
            val footnotes = bookContent.footnoteList.getOrNull(i).orEmpty()
            val paraMap = LinkedHashMap<String, Any>(3)
            paraMap["text"] = bookContent.textList[i]
            paraMap["ruby"] = rubySpans
            if (footnotes.isNotEmpty()) {
                paraMap["footnotes"] = footnotes.map {
                    mapOf("s" to it.start, "e" to it.end, "l" to it.label, "c" to it.content)
                }
            }
            paragraphs.add(paraMap)
        }
        return mapOf("title" to title, "paragraphs" to paragraphs)
    }

    /**
     * 书架所有书籍
     */
    val bookshelf: ReturnData
        get() {
            val books = appDb.bookDao.all
            val returnData = ReturnData()
            return if (books.isEmpty()) {
                returnData.setErrorMsg("还没有添加小说")
            } else {
                val data = when (AppConfig.bookshelfSort) {
                    1 -> books.sortedByDescending { it.latestChapterTime }
                    2 -> books.sortedWith { o1, o2 ->
                        o1.name.cnCompare(o2.name)
                    }

                    3 -> books.sortedBy { it.order }
                    else -> books.sortedByDescending { it.durChapterTime }
                }
                returnData.setData(data)
            }
        }

    /**
     * 获取封面
     */
    fun getCover(parameters: Map<String, List<String>>): ReturnData {
        val returnData = ReturnData()
        val coverPath = parameters["path"]?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: return returnData.setErrorMsg("封面路径不能为空")
        val isKnownCover = appDb.bookDao.all.any {
            it.coverUrl == coverPath || it.customCoverUrl == coverPath
        }
        if (!isKnownCover) {
            return returnData.setErrorMsg("无效的封面路径")
        }
        val ftBitmap = ImageLoader.loadBitmap(appCtx, coverPath)
            .override(84, 112)
            .centerCrop()
            .submit()
        return try {
            val bitmap = ftBitmap.get(3, TimeUnit.SECONDS)
            val bytes = compressBitmap(bitmap, Bitmap.CompressFormat.JPEG, 82)
            returnData.setData(WebImageData(bytes, "image/jpeg"))
        } catch (e: Exception) {
            try {
                returnData.setData(WebImageData(getDefaultCoverBytes(), "image/jpeg"))
            } catch (ex: Exception) {
                returnData.setErrorMsg(ex.localizedMessage ?: "getCover error")
            }
        } finally {
            Glide.with(appCtx).clear(ftBitmap)
        }
    }

    /**
     * 获取正文图片
     */
    fun getImg(parameters: Map<String, List<String>>): ReturnData {
        val returnData = ReturnData()
        val bookUrl = parameters["url"]?.firstOrNull()
            ?: return returnData.setErrorMsg("bookUrl为空")
        val src = parameters["path"]?.firstOrNull()
            ?: return returnData.setErrorMsg("图片链接为空")
        val width = (parameters["width"]?.firstOrNull()?.toIntOrNull() ?: 640).coerceIn(120, 2048)
        val targetBook = appDb.bookDao.getBook(bookUrl)
            ?: return returnData.setErrorMsg("bookUrl不对")
        val targetSource = if (targetBook.isLocal) null else appDb.bookSourceDao.getBookSource(targetBook.origin)
        return try {
            val bitmap = runBlocking {
                ImageProvider.cacheImage(targetBook, src, targetSource)
                ImageProvider.getImage(targetBook, src, width)
            }
            if (bitmap.isRecycled) {
                return returnData.setErrorMsg("图片已释放，请重试")
            }
            val usePng = bitmap.hasAlpha()
            val format = if (usePng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (usePng) 100 else 88
            val mime = if (usePng) "image/png" else "image/jpeg"
            val bytes = compressBitmap(bitmap, format, quality)
            returnData.setData(WebImageData(bytes, mime))
        } catch (e: Exception) {
            returnData.setErrorMsg(e.localizedMessage ?: "获取图片失败")
        }
    }

    /**
     * 更新目录
     */
    fun refreshToc(parameters: Map<String, List<String>>): ReturnData {
        val returnData = ReturnData()
        try {
            val bookUrl = parameters["url"]?.firstOrNull()
            if (bookUrl.isNullOrEmpty()) {
                return returnData.setErrorMsg("参数url不能为空，请指定书籍地址")
            }
            val book = appDb.bookDao.getBook(bookUrl)
                ?: return returnData.setErrorMsg("未在数据库找到对应书籍，请先添加")
            if (book.isLocal) {
                val toc = LocalBook.getChapterList(book)
                appDb.bookChapterDao.delByBook(book.bookUrl)
                appDb.bookChapterDao.insert(*toc.toTypedArray())
                appDb.bookDao.update(book)
                return returnData.setData(toc)
            } else {
                val bookSource = appDb.bookSourceDao.getBookSource(book.origin)
                    ?: return returnData.setErrorMsg("未找到对应书源,请换源")
                val toc = runBlocking {
                    if (book.tocUrl.isBlank()) {
                        WebBook.getBookInfoAwait(bookSource, book)
                    }
                    WebBook.getChapterListAwait(bookSource, book).getOrThrow()
                }
                appDb.bookChapterDao.delByBook(book.bookUrl)
                appDb.bookChapterDao.insert(*toc.toTypedArray())
                appDb.bookDao.update(book)
                return returnData.setData(toc)
            }
        } catch (e: Exception) {
            return returnData.setErrorMsg(e.localizedMessage ?: "refresh toc error")
        }
    }

    /**
     * 获取目录
     */
    fun getChapterList(parameters: Map<String, List<String>>): ReturnData {
        val bookUrl = parameters["url"]?.firstOrNull()
        val returnData = ReturnData()
        if (bookUrl.isNullOrEmpty()) {
            return returnData.setErrorMsg("参数url不能为空，请指定书籍地址")
        }
        val chapterList = appDb.bookChapterDao.getChapterList(bookUrl)
        if (chapterList.isEmpty()) {
            return refreshToc(parameters)
        }
        return returnData.setData(chapterList)
    }

    /**
     * 获取正文
     */
    fun getBookContent(parameters: Map<String, List<String>>): ReturnData {
        val bookUrl = parameters["url"]?.firstOrNull()
        val index = parameters["index"]?.firstOrNull()?.toIntOrNull()
        val withRuby = parameters["ruby"]?.firstOrNull() == "1"
        val returnData = ReturnData()
        if (bookUrl.isNullOrEmpty()) {
            return returnData.setErrorMsg("参数url不能为空，请指定书籍地址")
        }
        if (index == null || index < 0) {
            return returnData.setErrorMsg("参数index无效，请指定目录序号")
        }
        val book = appDb.bookDao.getBook(bookUrl)
            ?: return returnData.setErrorMsg("未找到对应书籍")
        val chapter = runBlocking {
            var ch = appDb.bookChapterDao.getChapter(bookUrl, index)
            var retries = 0
            while (ch == null && retries < 3) {
                delay(300)
                ch = appDb.bookChapterDao.getChapter(bookUrl, index)
                retries++
            }
            ch
        } ?: return returnData.setErrorMsg("未找到章节")

        val rawCached: String? = BookHelp.getContent(book, chapter)
        if (rawCached != null) {
            val contentProcessor = ContentProcessor.get(book.name, book.origin)
            val processed = contentProcessor.getContent(book, chapter, rawCached, includeTitle = false)
            return returnData.setData(
                if (withRuby) buildWebChapterPayload(chapter.title, processed) else processed.toString()
            )
        }
        if (book.isLocal) {
            return returnData.setErrorMsg("本地章节内容为空")
        }
        val bookSource = appDb.bookSourceDao.getBookSource(book.origin)
            ?: return returnData.setErrorMsg("未找到书源")
        try {
            val processed = runBlocking {
                val fetched = WebBook.getContentAwait(bookSource, book, chapter)
                val contentProcessor = ContentProcessor.get(book.name, book.origin)
                contentProcessor.getContent(book, chapter, fetched, includeTitle = false)
            }
            returnData.setData(
                if (withRuby) buildWebChapterPayload(chapter.title, processed) else processed.toString()
            )
        } catch (e: Exception) {
            returnData.setErrorMsg(e.stackTraceStr)
        }
        return returnData
    }

    /**
     * 保存书籍
     */
    suspend fun saveBook(postData: String?): ReturnData {
        val returnData = ReturnData()
        GSON.fromJsonObject<Book>(postData).getOrNull()?.let { book ->
            AppWebDav.uploadBookProgress(book)
            book.save()
            return returnData.setData("")
        }
        return returnData.setErrorMsg("格式不对")
    }

    /**
     * 删除书籍
     */
    fun deleteBook(postData: String?): ReturnData {
        val returnData = ReturnData()
        GSON.fromJsonObject<Book>(postData).getOrNull()?.let { book ->
            book.delete()
            return returnData.setData("")
        }
        return returnData.setErrorMsg("格式不对")
    }

    /**
     * 保存进度
     */
    suspend fun saveBookProgress(postData: String?): ReturnData {
        val returnData = ReturnData()
        GSON.fromJsonObject<BookProgress>(postData)
            .onFailure { it.printOnDebug() }
            .getOrNull()?.let { bookProgress ->
                appDb.bookDao.getBook(bookProgress.name, bookProgress.author)?.let { book ->
                    book.durChapterIndex = bookProgress.durChapterIndex
                    book.durChapterPos = bookProgress.durChapterPos
                    book.durChapterTitle = bookProgress.durChapterTitle
                    book.durChapterTime = bookProgress.durChapterTime
                    AppWebDav.uploadBookProgress(bookProgress) {
                        book.syncTime = System.currentTimeMillis()
                    }
                    appDb.bookDao.update(book)
                    ReadBook.book?.let {
                        if (it.name == bookProgress.name &&
                            it.author == bookProgress.author
                        ) {
                            ReadBook.webBookProgress = bookProgress
                        }
                    }
                    return returnData.setData("")
                }
            }
        return returnData.setErrorMsg("格式不对")
    }

    /**
     * 添加本地书籍
     */
    fun addLocalBook(
        parameters: Map<String, List<String>>,
        files: Map<String, String>
    ): ReturnData {
        val returnData = ReturnData()
        val rawName = parameters["fileName"]?.firstOrNull()?.trim()
            ?: return returnData.setErrorMsg("fileName 不能为空")
        if (rawName.isBlank() ||
            rawName.contains('/') ||
            rawName.contains('\\') ||
            rawName.contains('\u0000')
        ) {
            return returnData.setErrorMsg("非法文件名")
        }
        val fileName = File(rawName).name.trim()
        if (fileName.isBlank() || fileName == "." || fileName == "..") {
            return returnData.setErrorMsg("非法文件名")
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext !in allowedBookExtensions) {
            return returnData.setErrorMsg("不支持的文件格式")
        }
        val fileData = files["fileData"]
            ?: return returnData.setErrorMsg("fileData 不能为空")
        kotlin.runCatching {
            val uri = LocalBook.saveBookFile(File(fileData).inputStream(), fileName)
            LocalBook.importFiles(uri)
        }.onFailure {
            return when (it) {
                is SecurityException -> returnData.setErrorMsg("需重新设置书籍保存位置!")
                else -> returnData.setErrorMsg("保存书籍错误\n${it.localizedMessage}")
            }
        }
        return returnData.setData(true)
    }

    /**
     * 保存web阅读界面配置
     */
    fun saveWebReadConfig(postData: String?): ReturnData {
        val returnData = ReturnData()
        postData?.let {
            CacheManager.put("webReadConfig", postData)
        } ?: CacheManager.delete("webReadConfig")
        return returnData.setData("")
    }

    /**
     * 获取web阅读界面配置
     */
    fun getWebReadConfig(): ReturnData {
        val returnData = ReturnData()
        val data = CacheManager.get("webReadConfig")
            ?: return returnData.setErrorMsg("没有配置")
        return returnData.setData(data)
    }

}
