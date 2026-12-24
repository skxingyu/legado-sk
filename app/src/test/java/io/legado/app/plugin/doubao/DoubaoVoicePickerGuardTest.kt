package io.legado.app.plugin.doubao

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 豆包长按选音色与 AI 多角色门控的源码守卫（涉及 app flavor 源集，JVM 单测不加载 Android 依赖）。
 *
 * 1. 引擎选择弹窗长按内置豆包行打开 VoicePickerDialog，保存到独立默认音色层且不热刷新；
 * 2. AI 多角色关闭时豆包不听 AI 旁白/本书绑定，统一用独立音色；
 * 3. AI 多角色关闭时豆包不加载/预取分镜，音色按章快照，下次朗读或跨章生效。
 */
class DoubaoVoicePickerGuardTest {

    private fun source(path: String): String {
        val file = File(path)
        assertTrue("找不到 ${file.absolutePath}（Gradle 单测 CWD 应为模块目录）", file.exists())
        return file.readText().lineSequence()
            .map { it.trim() }
            .filterNot { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") }
            .joinToString("\n")
    }

    private fun slice(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("未找到起始标记：$startMarker", start >= 0)
        val end = source.indexOf(endMarker, start)
        assertTrue("未找到结束标记：$endMarker", end >= 0)
        return source.substring(start, end)
    }

    @Test
    fun `engine selection long press opens doubao voice picker without hot refresh`() {
        val pluginApi = source("src/main/java/io/legado/app/plugin/ReadAloudEnginePlugin.kt")
        assertTrue(pluginApi.contains("val voicePickerDirectory: TtsVoiceDirectory? get() = null"))
        assertTrue(pluginApi.contains("fun savePickedVoice(voiceId: String) = Unit"))

        val dialog = source("src/main/java/io/legado/app/ui/book/read/config/SpeakEngineDialog.kt")
        assertTrue(dialog.contains("VoicePickerDialog.Callback"))
        assertTrue(dialog.contains("pickingVoicePlugin?.savePickedVoice(voiceId)"))
        val longPress = slice(dialog, "cbName.setOnLongClickListener {", "adapter.addHeaderView")
        assertTrue(longPress.contains("plugin.voicePickerDirectory"))
        assertTrue(longPress.contains("VoicePickerDialog.show("))
        assertTrue(longPress.contains("childFragmentManager"))
        assertFalse("选中音色不得触发热刷新", dialog.contains("refreshTtsRoute"))

        val plugin = source("src/app/java/io/legado/app/plugin/doubao/DoubaoEnginePlugin.kt")
        assertTrue(plugin.contains("override val voicePickerDirectory: TtsVoiceDirectory? = DoubaoVoiceDirectory"))
        assertTrue(
            plugin.contains(
                "DoubaoVoices.defaultVoiceId = DoubaoVoices.parseGlobal(voiceId) ?: voiceId"
            )
        )
    }

    @Test
    fun `resolveVoice uses single selected voice when AI casting is off`() {
        val voices = source("src/app/java/io/legado/app/plugin/doubao/DoubaoVoices.kt")
        val resolve = slice(voices, "fun resolveVoice(): String {", "fun resolveBoundVoice()")
        assertTrue(resolve.contains("if (!AiMultiVoiceConfig.enabled)"))
        val offBranch = resolve.substringAfter("if (!AiMultiVoiceConfig.enabled)")
            .substringBefore("}")
        assertTrue(offBranch.contains("selectedDefault ?: fallback"))
        assertTrue(
            "AI 关闭时不得先读取 AI 旁白或本书绑定",
            resolve.indexOf("if (!AiMultiVoiceConfig.enabled)") <
                resolve.indexOf("PreferKey.aiNarratorSpeakerId")
        )
        assertTrue(
            resolve.indexOf("if (!AiMultiVoiceConfig.enabled)") <
                resolve.indexOf("resolveBoundVoice()")
        )
    }

    @Test
    fun `doubao read aloud gates AI casting and snapshots voice per chapter`() {
        val service = source("src/app/java/io/legado/app/plugin/doubao/DoubaoReadAloudService.kt")

        val chunks = slice(service, "private suspend fun buildChunks(", "private fun mergeShortChunks(")
        assertTrue(chunks.contains("val narrator = currentChapterVoice()"))
        assertTrue(chunks.contains("if (!AiMultiVoiceConfig.enabled) return single"))
        assertTrue(
            "关闭 AI 角色后不得加载分镜",
            chunks.indexOf("if (!AiMultiVoiceConfig.enabled) return single") <
                chunks.indexOf("ensureStoryboard()")
        )

        val voiceFor = slice(service, "private suspend fun resolveVoiceFor(", "private fun scheduleStoryboardPrefetch(")
        assertTrue(
            voiceFor.indexOf("if (!AiMultiVoiceConfig.enabled)") <
                voiceFor.indexOf("ensureStoryboard()")
        )
        assertTrue(voiceFor.contains("val fallback = currentChapterVoice()"))

        assertTrue(service.contains("private fun currentChapterVoice(): String"))
        assertTrue(
            slice(service, "private fun currentChapterVoice", "private suspend fun resolveVoiceFor(")
                .contains("chapterVoiceKey == key")
        )
        val play = slice(service, "override fun play() {", "override fun playStop()")
        assertTrue(play.contains("chapterVoiceKey = null"))
        assertTrue(play.contains("chapterVoiceId = null"))
        assertTrue(
            slice(service, "override fun refreshTtsRoute()", "override fun aloudServicePendingIntent(")
                .contains("chapterVoiceKey = null")
        )
        assertTrue(
            service.substringAfter("private fun scheduleStoryboardPrefetch()")
                .substringBefore("storyboardPrefetchJob?.cancel()")
                .contains("if (!AiMultiVoiceConfig.enabled) return")
        )
        assertTrue(
            service.substringAfter("private suspend fun ensureStoryboard()")
                .substringBefore("val book = ReadBook.book")
                .contains("if (!AiMultiVoiceConfig.enabled) return null")
        )
    }
}
