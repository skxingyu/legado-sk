package io.legado.app.ui.book.read

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「点击朗读没反应，多点几次才行」的回归锁。
 *
 * 真机平板 2026-12-07 复现：`contentLoadFinish` 把 `curTextChapter` 换成新实例时
 * `isCompleted=false`（章节含配图，排版窗口实测 2.2 秒、网络慢时更长），
 * `ReadBook.readAloud()` 在这个窗口内静默 return —— 没有服务、没有面板、没有提示。
 * 连点 5 次全部无声，切章重新排版后才恢复。
 *
 * 契约：朗读启动在章节未排版完成时**不得静默丢弃**，必须
 * ① `readAloud` 明确返回 false；② UI 记住起点等 `contentLoadFinish` 重放；
 * ③ 超时给出提示；④ 页面销毁清理待启动请求。
 */
class ReadAloudStartLayoutWaitGuardTest {

    private fun moduleSource(relativePath: String): String {
        val f = File(relativePath)
        assertTrue(
            "找不到 $relativePath（Gradle 单测 CWD 应为模块目录 app/）：${f.absolutePath}",
            f.exists()
        )
        return stripComments(f.readText().replace("\r\n", "\n"))
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            when {
                source.startsWith("\"\"\"", i) -> {
                    out.append("\"\"\"")
                    i += 3
                    while (i < n && !source.startsWith("\"\"\"", i)) {
                        out.append(source[i]); i++
                    }
                    if (i < n) { out.append("\"\"\""); i += 3 }
                }
                c == '"' -> {
                    out.append(c); i++
                    while (i < n && source[i] != '"') {
                        if (source[i] == '\\' && i + 1 < n) {
                            out.append(source[i]).append(source[i + 1]); i += 2
                        } else {
                            out.append(source[i]); i++
                        }
                    }
                    if (i < n) { out.append('"'); i++ }
                }
                source.startsWith("/*", i) -> {
                    i += 2
                    while (i < n && !source.startsWith("*/", i)) {
                        if (source[i] == '\n') out.append('\n')
                        i++
                    }
                    if (i < n) i += 2
                }
                source.startsWith("//", i) -> {
                    while (i < n && source[i] != '\n') i++
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    private fun readAloudBody(): String {
        val source = moduleSource("src/main/java/io/legado/app/model/ReadBook.kt")
        val start = source.indexOf("fun readAloud(")
        assertTrue("ReadBook 必须有 readAloud()", start >= 0)
        val end = source.indexOf("suspend fun loadTextChapterForReadAloud", start)
        assertTrue("未能定位 readAloud() 函数体末尾", end > start)
        return source.substring(start, end)
    }

    /** ① 未排版完成必须返回 false，不能静默什么都不做。 */
    @Test
    fun readAloudReportsUnpreparedChapter() {
        val body = readAloudBody()
        assertTrue(
            "readAloud 必须返回 Boolean 供调用方判断",
            body.contains("): Boolean {")
        )
        assertTrue(
            "未排版完成必须显式 return false",
            body.contains("if (!textChapter.isCompleted) return false")
        )
        assertTrue(
            "已提交播放请求后必须 return true",
            body.contains("return true")
        )
    }

    /** ② 点击入口必须接住 false 并挂起待启动请求。 */
    @Test
    fun startEntryDefersInsteadOfDropping() {
        val source = moduleSource(
            "src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt"
        )
        val start = source.indexOf("private fun setAloudStart(")
        assertTrue("ReadBookActivity 必须有 setAloudStart()", start >= 0)
        val end = source.indexOf("private fun armPendingReadAloudStart(", start)
        assertTrue("未能定位 setAloudStart() 函数体末尾", end > start)
        val body = source.substring(start, end)
        assertTrue(
            "setAloudStart 必须接住 readAloud 的返回值",
            body.contains("val started = ReadBook.readAloud(")
        )
        assertTrue(
            "readAloud 返回 false 时必须推迟启动而不是丢弃",
            body.contains("if (!started)") && body.contains("armPendingReadAloudStart(position)")
        )
    }

    /** ③ 排版完成必须重放；④ 超时必须提示；⑤ 销毁必须清理。 */
    @Test
    fun deferredStartIsReplayedAndBounded() {
        val source = moduleSource(
            "src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt"
        )
        val finish = source.indexOf("override fun contentLoadFinish(")
        assertTrue("未能定位 contentLoadFinish()", finish >= 0)
        val finishBody = source.substring(finish, source.indexOf("override fun upContent(", finish))
        assertTrue(
            "排版完成必须重放待启动的朗读请求",
            finishBody.contains("pendingReadAloudStart?.let") &&
                finishBody.contains("setAloudStart(position)")
        )

        val arm = source.indexOf("private fun armPendingReadAloudStart(")
        assertTrue("必须有 armPendingReadAloudStart()", arm >= 0)
        val armBody = source.substring(arm, source.indexOf("private fun onManualPageChanged(", arm))
        assertTrue(
            "等待必须有超时，不能永久静默",
            armBody.contains("delay(READ_ALOUD_LAYOUT_WAIT_TIMEOUT_MS)")
        )
        assertTrue(
            "超时必须明确提示用户",
            armBody.contains("R.string.read_aloud_wait_layout_timeout")
        )

        val destroy = source.indexOf("override fun onDestroy()")
        assertTrue("未能定位 onDestroy()", destroy >= 0)
        val destroyBody = source.substring(destroy, source.indexOf("override fun observeLiveBus", destroy))
        assertTrue(
            "页面销毁必须清理待启动请求",
            destroyBody.contains("pendingReadAloudStartTimeout?.cancel()") &&
                destroyBody.contains("pendingReadAloudStart = null")
        )
    }
}
