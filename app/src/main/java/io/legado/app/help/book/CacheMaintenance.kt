package io.legado.app.help.book

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.book.CacheMaintenance.CacheMaintenanceRules.findOrphanSubjects
import io.legado.app.help.book.CacheMaintenance.CacheMaintenanceRules.parseStoredWordCount
import io.legado.app.model.CacheBook
import io.legado.app.model.ReadBook
import io.legado.app.utils.FileUtils
import io.legado.app.utils.StringUtils
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * 缓存维护：孤立章节缓存清理 + 章节字数重算（移植自上游 PR20 的 8fc15e42）。
 *
 * 与上游实现的差异：合法文件集走 [BookHelp.getChapterCacheFileNames] 唯一入口，
 * 不在这里复刻命名规则——缓存文件名规则一改，硬拼的判定就会把正常缓存误判成孤立。
 */
object CacheMaintenance {

    data class OrphanGroup(
        val bookName: String,
        val bookUrl: String,
        val orphanFiles: List<File>,
    )

    data class RecountResult(
        val bookName: String,
        val recountedChapters: Int,
        val unresolvedChapters: Int,
        val bookWordCountUpdated: Boolean,
    )

    /** 扫描/删除期间跳过正在阅读或正在下载的书 */
    private fun isBusy(book: Book): Boolean =
        ReadBook.book?.bookUrl == book.bookUrl || CacheBook.hasActiveBook(book.bookUrl)

    /**
     * 扫描孤立章节缓存。章节列表拉不到的书不产孤立（无法判定）；子目录与
     * cache_manifest.json 豁免，判定只看缓存目录顶层文件。
     */
    suspend fun scanOrphanedGroups(): List<OrphanGroup> {
        val groups = ArrayList<OrphanGroup>()
        for (book in appDb.bookDao.all) {
            currentCoroutineContext().ensureActive()
            if (isBusy(book)) continue
            val chapters = appDb.bookChapterDao.getChapterList(book.bookUrl)
            if (chapters.isEmpty()) continue
            val dir = BookHelp.getCacheDir(book)
            if (!dir.isDirectory) continue
            val legalNames = HashSet<String>()
            chapters.forEach { chapter ->
                legalNames.addAll(BookHelp.getChapterCacheFileNames(book, chapter))
            }
            val entryNames = dir.listFiles { file -> file.isFile }?.map { it.name } ?: continue
            val orphans = findOrphanSubjects(
                entryNames,
                legalNames,
                CacheMaintenanceRules.MANIFEST_SUBJECT,
            )
            if (orphans.isNotEmpty()) {
                groups.add(
                    OrphanGroup(
                        bookName = book.name,
                        bookUrl = book.bookUrl,
                        orphanFiles = orphans.map { File(dir, it) },
                    )
                )
            }
        }
        return groups
    }

    /** 删除孤立文件，返回实际删除数量；删除前再次跳过忙碌的书 */
    suspend fun deleteOrphanedFiles(groups: List<OrphanGroup>): Int {
        var deleted = 0
        for (group in groups) {
            currentCoroutineContext().ensureActive()
            val book = appDb.bookDao.getBook(group.bookUrl) ?: continue
            if (isBusy(book)) continue
            group.orphanFiles.forEach { file ->
                if (file.exists() && FileUtils.delete(file)) {
                    deleted++
                }
            }
        }
        return deleted
    }

    /** 可重算的在线文本书：存在「已缓存但缺字数」的章节 */
    suspend fun scanRecountTargets(): List<Book> {
        val targets = ArrayList<Book>()
        for (book in appDb.bookDao.all) {
            currentCoroutineContext().ensureActive()
            if (book.isLocal || !book.isOnLineTxt) continue
            val chapters = appDb.bookChapterDao.getChapterList(book.bookUrl)
            val missing = chapters.any {
                parseStoredWordCount(it.wordCount) == null && BookHelp.hasContent(book, it)
            }
            if (missing) targets.add(book)
        }
        return targets
    }

    /**
     * 重算一本书：只补「字数为空但已有缓存」的章节，已有字数一律不动（可能来自书源文案）。
     * 整书求和只在每章都能得到可信字数时才回写；章节/整书都只写字数列，
     * 不能用 @Update 全字段写 Book（会覆盖阅读页并发写回的进度）。
     */
    suspend fun recountBook(book: Book): RecountResult {
        val chapters = appDb.bookChapterDao.getChapterList(book.bookUrl).filterNot { it.isVolume }
        val resolved = HashMap<String, Int>()
        var recounted = 0
        var unresolved = 0
        var hasUnparseable = false
        for (chapter in chapters) {
            currentCoroutineContext().ensureActive()
            val raw = chapter.wordCount
            if (!raw.isNullOrBlank()) {
                val stored = parseStoredWordCount(raw)
                if (stored != null) {
                    resolved[chapter.url] = stored
                } else {
                    hasUnparseable = true
                }
                continue
            }
            val content = if (BookHelp.hasContent(book, chapter)) {
                BookHelp.getContent(book, chapter)
            } else {
                null
            }
            if (content.isNullOrEmpty()) {
                unresolved++
                continue
            }
            appDb.bookChapterDao.upWordCount(book.bookUrl, chapter.url, StringUtils.wordCountFormat(content.length))
            resolved[chapter.url] = content.length
            recounted++
        }
        var bookUpdated = false
        if (!hasUnparseable && resolved.size == chapters.size && chapters.isNotEmpty()) {
            val total = resolved.values.sum()
            if (total > 0) {
                appDb.bookDao.upWordCount(book.bookUrl, StringUtils.wordCountFormat(total))
                bookUpdated = true
            }
        }
        return RecountResult(book.name, recounted, unresolved, bookUpdated)
    }

    /** 纯规则：孤立判定与已存字数解析（可单测） */
    object CacheMaintenanceRules {

        const val MANIFEST_SUBJECT = "cache_manifest"

        /** 缓存目录条目不等于该书的任何合法缓存文件名即为孤立；README/manifest 豁免 */
        fun findOrphanSubjects(
            cachedEntryNames: List<String>,
            legalFileNames: Set<String>,
            exemptSubject: String,
        ): List<String> {
            if (legalFileNames.isEmpty()) return emptyList()
            return cachedEntryNames.filter { name ->
                name != exemptSubject &&
                    name.substringBeforeLast('.') != exemptSubject &&
                    name !in legalFileNames
            }
        }

        /** 解析已存字数：只认「N字」「N万字」与纯数字；认不出返回 null，不猜数 */
        fun parseStoredWordCount(raw: String?): Int? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (text.all { it in '0'..'9' }) return text.toIntOrNull()?.takeIf { it > 0 }
            if (text.endsWith("万字")) {
                val value = text.removeSuffix("万字").toDoubleOrNull() ?: return null
                return (value * 10000).toInt().takeIf { it > 0 }
            }
            if (text.endsWith("字")) {
                return text.removeSuffix("字").toIntOrNull()?.takeIf { it > 0 }
            }
            return null
        }
    }
}
