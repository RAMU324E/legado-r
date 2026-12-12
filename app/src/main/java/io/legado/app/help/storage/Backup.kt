package io.legado.app.help.storage

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDav
import io.legado.app.help.DirectLinkUpload
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ThemeConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.model.BookCover
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.LogUtils
import io.legado.app.utils.compress.ZipUtils
import io.legado.app.utils.createFolderIfNotExist
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.externalFiles
import io.legado.app.utils.getFile
import io.legado.app.utils.getSharedPreferences
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.normalizeFileName
import io.legado.app.utils.openOutputStream
import io.legado.app.utils.outputStream
import io.legado.app.utils.writeToOutputStream
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 备份
 */
object Backup {

    val backupPath: String by lazy {
        appCtx.filesDir.getFile("backup").createFolderIfNotExist().absolutePath
    }
    val zipFilePath = "${appCtx.externalFiles.absolutePath}${File.separator}tmp_backup.zip"

    private const val TAG = "Backup"
    private const val MAX_LOCAL_AUTO_BACKUPS = 7
    private val autoBackupNameRegex = Regex("^backup\\d{4}-\\d{2}-\\d{2}.*\\.zip$", RegexOption.IGNORE_CASE)

    private val mutex = Mutex()

    private val backupFileNames by lazy {
        arrayOf(
            "bookshelf.json",
            "bookmark.json",
            "bookGroup.json",
            "bookSource.json",
            "rssSources.json",
            "rssStar.json",
            "replaceRule.json",
            "readRecord.json",
            "searchHistory.json",
            "sourceSub.json",
            "txtTocRule.json",
            "httpTTS.json",
            "keyboardAssists.json",
            "dictRule.json",
            "servers.json",
            DirectLinkUpload.ruleFileName,
            ReadBookConfig.configFileName,
            ReadBookConfig.shareConfigFileName,
            ThemeConfig.configFileName,
            BookCover.configFileName,
            "config.xml"
        )
    }

    private fun getNowZipFileName(): String {
        val backupDate = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            .format(Date(System.currentTimeMillis()))
        val deviceName = AppConfig.webDavDeviceName
        return if (deviceName?.isNotBlank() == true) {
            "backup${backupDate}-${deviceName}.zip"
        } else {
            "backup${backupDate}.zip"
        }.normalizeFileName()
    }

    private fun shouldBackup(): Boolean {
        val lastBackup = LocalConfig.lastBackup
        return lastBackup + TimeUnit.DAYS.toMillis(1) < System.currentTimeMillis()
    }

    fun autoBack(context: Context) {
        val appContext = context.applicationContext
        if (shouldBackup()) {
            Coroutine.async {
                mutex.withLock {
                    if (shouldBackup()) {
                        val backupZipFileName = getNowZipFileName()
                        if (!AppWebDav.hasBackUp(backupZipFileName)) {
                            backup(appContext, AppConfig.backupPath)
                        } else {
                            LocalConfig.lastBackup = System.currentTimeMillis()
                        }
                    }
                }
            }.onError {
                AppLog.put("自动备份失败\n${it.localizedMessage}")
            }
        }
    }

    suspend fun backupLocked(context: Context, path: String?) {
        val appContext = context.applicationContext
        mutex.withLock {
            withContext(IO) {
                backup(appContext, path)
            }
        }
    }

    private suspend fun backup(context: Context, path: String?) {
        LogUtils.d(TAG, "开始备份 path:$path")
        LocalConfig.lastBackup = System.currentTimeMillis()
        val aes = BackupAES()
        FileUtils.delete(backupPath)
        val books = appDb.bookDao.all
        writeListToJson(books, "bookshelf.json", backupPath)
        val hasCustomCovers = copyCustomCoversToBackup(books, backupPath)
        writeListToJson(appDb.bookmarkDao.all, "bookmark.json", backupPath)
        writeListToJson(appDb.bookGroupDao.all, "bookGroup.json", backupPath)
        writeListToJson(appDb.bookSourceDao.all, "bookSource.json", backupPath)
        writeListToJson(appDb.rssSourceDao.all, "rssSources.json", backupPath)
        writeListToJson(appDb.rssStarDao.all, "rssStar.json", backupPath)
        writeListToJson(appDb.replaceRuleDao.all, "replaceRule.json", backupPath)
        writeListToJson(appDb.readRecordDao.all, "readRecord.json", backupPath)
        writeListToJson(appDb.searchKeywordDao.all, "searchHistory.json", backupPath)
        writeListToJson(appDb.ruleSubDao.all, "sourceSub.json", backupPath)
        writeListToJson(appDb.txtTocRuleDao.all, "txtTocRule.json", backupPath)
        GSON.toJson(appDb.httpTTSDao.all).let { json ->
            aes.runCatching {
                encryptBase64(json)
            }.getOrDefault(json).let {
                FileUtils.createFileIfNotExist(backupPath + File.separator + "httpTTS.json")
                    .writeText(it)
            }
        }
        writeListToJson(appDb.keyboardAssistsDao.all, "keyboardAssists.json", backupPath)
        writeListToJson(appDb.dictRuleDao.all, "dictRule.json", backupPath)
        GSON.toJson(appDb.serverDao.all).let { json ->
            aes.runCatching {
                encryptBase64(json)
            }.getOrDefault(json).let {
                FileUtils.createFileIfNotExist(backupPath + File.separator + "servers.json")
                    .writeText(it)
            }
        }
        currentCoroutineContext().ensureActive()
        GSON.toJson(ReadBookConfig.configList).let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + ReadBookConfig.configFileName)
                .writeText(it)
        }
        GSON.toJson(ReadBookConfig.shareConfig).let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + ReadBookConfig.shareConfigFileName)
                .writeText(it)
        }
        GSON.toJson(ThemeConfig.configList).let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + ThemeConfig.configFileName)
                .writeText(it)
        }
        DirectLinkUpload.getConfig()?.let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + DirectLinkUpload.ruleFileName)
                .writeText(GSON.toJson(it))
        }
        BookCover.getConfig()?.let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + BookCover.configFileName)
                .writeText(GSON.toJson(it))
        }
        currentCoroutineContext().ensureActive()
        appCtx.getSharedPreferences(backupPath, "config")?.let { sp ->
            val edit = sp.edit()
            appCtx.defaultSharedPreferences.all.forEach { (key, value) ->
                if (BackupConfig.keyIsNotIgnore(key)) {
                    when (key) {
                        PreferKey.webDavPassword -> {
                            edit.putString(key, aes.runCatching {
                                encryptBase64(value.toString())
                            }.getOrDefault(value.toString()))
                        }

                        else -> when (value) {
                            is Int -> edit.putInt(key, value)
                            is Boolean -> edit.putBoolean(key, value)
                            is Long -> edit.putLong(key, value)
                            is Float -> edit.putFloat(key, value)
                            is String -> edit.putString(key, value)
                        }
                    }
                }
            }
            edit.commit()
        }
        currentCoroutineContext().ensureActive()
        val zipFileName = getNowZipFileName()
        val paths = arrayListOf(*backupFileNames)
        for (i in 0 until paths.size) {
            paths[i] = backupPath + File.separator + paths[i]
        }
        if (hasCustomCovers) {
            paths.add(backupPath + File.separator + "covers")
        }
        FileUtils.delete(zipFilePath)
        FileUtils.delete(zipFilePath.replace("tmp_", ""))
        val backupFileName = if (AppConfig.onlyLatestBackup) {
            "backup.zip"
        } else {
            zipFileName
        }
        if (ZipUtils.zipFiles(paths, zipFilePath)) {
            when {
                path.isNullOrBlank() -> {
                    val dir = context.getExternalFilesDir(null)!!
                    copyBackup(dir, backupFileName)
                    if (!AppConfig.onlyLatestBackup) {
                        pruneOldLocalBackups(dir, backupFileName)
                    }
                }

                path.isContentScheme() -> {
                    val treeUri = path.toUri()
                    copyBackup(context, treeUri, backupFileName)
                    if (!AppConfig.onlyLatestBackup) {
                        pruneOldLocalBackups(context, treeUri, backupFileName)
                    }
                }

                else -> {
                    val dir = File(path)
                    copyBackup(dir, backupFileName)
                    if (!AppConfig.onlyLatestBackup) {
                        pruneOldLocalBackups(dir, backupFileName)
                    }
                }
            }
            try {
                AppWebDav.backUpWebDav(zipFileName)
            } catch (e: Exception) {
                AppLog.put("上传备份至webdav失败\n$e", e)
            }
        }
        FileUtils.delete(backupPath)
        FileUtils.delete(zipFilePath)
        currentCoroutineContext().ensureActive()
        ReadBookConfig.getAllPicBgStr().map {
            if (it.contains(File.separator)) {
                File(it)
            } else {
                appCtx.externalFiles.getFile("bg", it)
            }
        }.let {
            AppWebDav.upBgs(it.toTypedArray())
        }
    }

    private fun copyCustomCoversToBackup(books: List<Book>, backupRoot: String): Boolean {
        val coversDir = File(appCtx.externalFiles, "covers")
        if (!coversDir.isDirectory) return false
        val coversCanonical = runCatching { coversDir.canonicalFile }.getOrNull() ?: return false
        val backupCoversDir = File(backupRoot, "covers")
        val copiedNames = hashSetOf<String>()
        books.forEach { book ->
            val customCover = book.customCoverUrl?.takeIf { it.isNotBlank() } ?: return@forEach
            if (customCover.startsWith("http://", ignoreCase = true) ||
                customCover.startsWith("https://", ignoreCase = true) ||
                customCover.startsWith("content://", ignoreCase = true)
            ) {
                return@forEach
            }
            val rawFile = File(customCover)
            val candidate = if (rawFile.isFile) {
                rawFile
            } else {
                val fallbackName = extractCoverFileName(customCover) ?: return@forEach
                File(coversDir, fallbackName)
            }
            if (!candidate.isFile) return@forEach
            val candidateCanonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return@forEach
            if (candidateCanonical.parentFile != coversCanonical) return@forEach
            val fileName = candidateCanonical.name
            if (!copiedNames.add(fileName)) return@forEach
            runCatching {
                if (!backupCoversDir.exists()) {
                    backupCoversDir.mkdirs()
                }
                candidateCanonical.copyTo(File(backupCoversDir, fileName), overwrite = true)
            }.onFailure {
                AppLog.put("备份自定义封面失败: $fileName\n${it.localizedMessage}", it)
            }
        }
        return copiedNames.isNotEmpty()
    }

    private fun extractCoverFileName(customCover: String): String? {
        val normalized = customCover.replace('\\', '/')
        val marker = "/covers/"
        val idx = normalized.lastIndexOf(marker)
        val fileName = when {
            idx >= 0 -> normalized.substring(idx + marker.length)
            normalized.startsWith("covers/") -> normalized.removePrefix("covers/")
            else -> return null
        }
        if (fileName.isBlank() || fileName.contains('/') || fileName == "." || fileName == "..") {
            return null
        }
        return fileName
    }

    private suspend fun writeListToJson(list: List<Any>, fileName: String, path: String) {
        currentCoroutineContext().ensureActive()
        withContext(IO) {
            if (list.isNotEmpty()) {
                LogUtils.d(TAG, "阅读备份 $fileName 列表大小 ${list.size}")
                val file = FileUtils.createFileIfNotExist(path + File.separator + fileName)
                file.outputStream().buffered().use {
                    GSON.writeToOutputStream(it, list)
                }
                LogUtils.d(TAG, "阅读备份 $fileName 写入大小 ${file.length()}")
            } else {
                LogUtils.d(TAG, "阅读备份 $fileName 列表为空")
            }
        }
    }

    @Throws(Exception::class)
    @Suppress("SameParameterValue")
    private fun copyBackup(context: Context, uri: Uri, fileName: String) {
        val treeDoc = DocumentFile.fromTreeUri(context, uri)!!
        treeDoc.findFile(fileName)?.delete()
        val fileDoc = treeDoc.createFile("", fileName)
            ?: throw NoStackTraceException("创建文件失败")
        val outputS = fileDoc.openOutputStream()
            ?: throw NoStackTraceException("打开OutputStream失败")
        outputS.use {
            FileInputStream(zipFilePath).use { inputS ->
                inputS.copyTo(outputS)
            }
        }
    }

    @Throws(Exception::class)
    @Suppress("SameParameterValue")
    private fun copyBackup(rootFile: File, fileName: String) {
        FileInputStream(File(zipFilePath)).use { inputS ->
            val file = FileUtils.createFileIfNotExist(rootFile, fileName)
            FileOutputStream(file).use { outputS ->
                inputS.copyTo(outputS)
            }
        }
    }

    private fun pruneOldLocalBackups(rootDir: File, keepFileName: String) {
        runCatching {
            val backups = rootDir.listFiles { file ->
                file.isFile && autoBackupNameRegex.matches(file.name)
            }?.sortedWith(
                compareByDescending<File> { it.lastModified() }
                    .thenByDescending { it.name }
            ) ?: return
            if (backups.size > MAX_LOCAL_AUTO_BACKUPS) {
                backups.drop(MAX_LOCAL_AUTO_BACKUPS)
                    .filterNot { it.name == keepFileName }
                    .forEach { it.delete() }
            }
        }
    }

    private fun pruneOldLocalBackups(context: Context, uri: Uri, keepFileName: String) {
        runCatching {
            val treeDoc = DocumentFile.fromTreeUri(context, uri) ?: return
            val backups = treeDoc.listFiles()
                .filter { it.isFile && autoBackupNameRegex.matches(it.name.orEmpty()) }
                .sortedWith(
                    compareByDescending<DocumentFile> { it.lastModified() }
                        .thenByDescending { it.name.orEmpty() }
                )
            if (backups.size > MAX_LOCAL_AUTO_BACKUPS) {
                backups.drop(MAX_LOCAL_AUTO_BACKUPS)
                    .filterNot { it.name == keepFileName }
                    .forEach { it.delete() }
            }
        }
    }

    fun clearCache() {
        FileUtils.delete(backupPath)
        FileUtils.delete(zipFilePath)
    }
}
