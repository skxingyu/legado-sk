package io.legado.app.help.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 朗读记号笔高亮的守卫契约：
 * 1. 统一 25% 透明度的填充色换算；
 * 2. 朗读只画背景标记、不改文字颜色/纸墨混合；
 * 3. 墨水屏不画彩色底块、保留朗读下划线；
 * 4. 两个阅读样式弹窗与 Activity 都接通独立颜色配置。
 */
class ReadAloudHighlightTest {

    @Test
    fun fillColorUsesQuarterAlphaAndKeepsRgb() {
        assertEquals(0x40808080, readAloudHighlightFillColor(0xFF808080.toInt()))
        assertEquals(0x40B0A090, readAloudHighlightFillColor(0x12B0A090))
    }

    @Test
    fun textColumnsNoLongerRecolorReadAloudText() {
        val column = readSource("src/main/java/io/legado/app/ui/book/read/page/entities/column/TextColumn.kt")
        val htmlColumn = readSource("src/main/java/io/legado/app/ui/book/read/page/entities/column/TextHtmlColumn.kt")
        assertFalse("TextColumn 不应再读取 isReadAloud", column.contains("isReadAloud"))
        assertFalse("TextHtmlColumn 不应再读取 isReadAloud", htmlColumn.contains("isReadAloud"))
    }

    @Test
    fun textLineDrawsBackgroundMarkerBeforeTextAndKeepsEInkUnderline() {
        val source = readSource("src/main/java/io/legado/app/ui/book/read/page/entities/TextLine.kt")
        assertTrue(source.contains("if (isReadAloud) {\n            drawReadAloudHighlight(canvas)"))
        assertTrue(source.contains("paint.color = readAloudHighlightFillColor(ReadBookConfig.readAloudHighlightColor)"))
        assertTrue(source.contains("canvas.drawRoundRect("))
        assertTrue(source.contains("if (AppConfig.isEInkMode) return"))
        assertTrue(source.contains("AppConfig.isEInkMode && (isReadAloud || searchResultColumnCount > 0)"))
        val fastDraw = source.substringAfter("private fun fastDrawTextLine")
        assertFalse("快速绘制路径不得再按朗读改文字色", fastDraw.contains("if (isReadAloud)"))
        assertTrue(fastDraw.contains("val textColor = ReadBookConfig.textColor"))
    }

    @Test
    fun readAloudHighlightColorHasIndependentDayNightEInkDefaults() {
        val source = readSource("src/main/java/io/legado/app/help/config/ReadBookConfig.kt")
        assertTrue(source.contains("readAloudHighlightColor: String = \"#808080\""))
        assertTrue(source.contains("readAloudHighlightColorNight: String = \"#B0B0B0\""))
        assertTrue(source.contains("readAloudHighlightColorEInk: String = \"#000000\""))
    }

    @Test
    fun bothStyleDialogsAndActivityWireTheColorPicker() {
        val activity = readSource("src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt")
        val styleDialog = readSource("src/main/java/io/legado/app/ui/book/read/config/ReadStyleDialog.kt")
        val bgDialog = readSource("src/main/java/io/legado/app/ui/book/read/config/BgTextConfigDialog.kt")
        val styleLayout = readSource("src/main/res/layout/dialog_read_book_style.xml")
        val bgLayout = readSource("src/main/res/layout/dialog_read_bg_text.xml")
        assertTrue(activity.contains("READ_ALOUD_HIGHLIGHT_COLOR -> {"))
        assertTrue(activity.contains("setCurReadAloudHighlightColor(color)"))
        assertTrue(styleDialog.contains(".setDialogId(READ_ALOUD_HIGHLIGHT_COLOR)"))
        assertTrue(bgDialog.contains(".setDialogId(READ_ALOUD_HIGHLIGHT_COLOR)"))
        assertTrue(styleLayout.contains("row_read_aloud_highlight_color"))
        assertTrue(bgLayout.contains("tv_read_aloud_highlight_color"))
    }

    private fun readSource(path: String): String {
        val file = File(path)
        assertTrue("找不到 $path（Gradle 单测 CWD 应为模块目录 app/）", file.exists())
        return stripComments(file.readText().replace("\r\n", "\n"))
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            when {
                source.startsWith("\"\"\"", i) -> {
                    out.append("\"\"\""); i += 3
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
}
