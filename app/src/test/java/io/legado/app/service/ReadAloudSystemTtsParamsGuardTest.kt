package io.legado.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 系统 TTS 调用参数与 MoRead 对齐的源码守卫：
 * 显式传入 KEY_PARAM_VOLUME=1.0、初始化时 setPitch(1.0) 并 setVoice(defaultVoice)。
 * 缺任一项在 MultiTTS 上可能落到更低的引擎默认音量或不同的默认音色。
 */
class ReadAloudSystemTtsParamsGuardTest {

    private fun serviceSource(): String {
        val f = File("src/main/java/io/legado/app/service/TTSReadAloudService.kt")
        assertTrue("找不到源文件：${f.absolutePath}", f.exists())
        return f.readText()
    }

    @Test
    fun systemTtsSpeakPassesVolumeOne() {
        val source = serviceSource()
        assertTrue(
            "speak 必须带 KEY_PARAM_VOLUME=1.0",
            source.contains("putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f)")
        )
        assertTrue(
            "首个朗读单元必须传 ttsSpeakParams",
            source.contains("speak(text, TextToSpeech.QUEUE_FLUSH, ttsSpeakParams, utteranceId)")
        )
        assertTrue(
            "预加载朗读单元必须传 ttsSpeakParams",
            source.contains("speak(text, TextToSpeech.QUEUE_ADD, ttsSpeakParams, utteranceId(index))")
        )
    }

    @Test
    fun systemTtsInitializesPitchAndDefaultVoice() {
        val source = serviceSource()
        assertTrue("初始化成功必须 setPitch(1f)", source.contains("it.setPitch(1f)"))
        assertTrue("未记住音色时必须 setVoice(defaultVoice)", source.contains("val defaultVoice = tts.defaultVoice") && source.contains("tts.setVoice(defaultVoice)"))
        assertFalse("不得退回 null speak 参数", source.contains("speak(text, TextToSpeech.QUEUE_FLUSH, null"))
    }
}
