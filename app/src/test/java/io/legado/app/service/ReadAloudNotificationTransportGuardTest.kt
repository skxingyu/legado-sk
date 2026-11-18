package io.legado.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 通知栏媒体控件的**守卫契约**（源码级静态断言）。
 *
 * 2026-11-18 复现：阅读页仍处于 started 时，系统媒体卡片（Android 13+ 的 MediaSession
 * 传输控制）点暂停/继续只发出 `MediaSessionRecord:pause/play`，App 没有任何状态事件，
 * 朗读继续。原因是 `onPause()`/`onPlay()` 先问蓝牙映射，而阅读页把 PLAY_PAUSE 默认映射成
 * `ACTION_NONE` 且 `consumeWhenNone = true`，通知栏指令被当成"已消费"静默吞掉；
 * 阅读页 onStop 后同一按钮就恢复。通知栏/锁屏是显式传输控制，必须直通引擎；
 * 真实媒体键仍走广播接收器，映射行为不变。
 */
class ReadAloudNotificationTransportGuardTest {

    private fun serviceSource(): String {
        val f = File("src/main/java/io/legado/app/service/BaseReadAloudService.kt")
        assertTrue("找不到源文件：${f.absolutePath}", f.exists())
        return f.readText().lineSequence()
            .map { it.trim() }
            .filterNot { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") }
            .joinToString("\n")
    }

    private fun slice(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("未找到起始标记：$startMarker", start >= 0)
        val end = source.indexOf(endMarker, start)
        assertTrue("未找到结束标记：$endMarker", end >= 0)
        return source.substring(start, end + endMarker.length)
    }

    private fun onPlayBody(): String = slice(
        serviceSource(),
        "override fun onPlay() {",
        "override fun onPause() {"
    )

    private fun onPauseBody(): String = slice(
        serviceSource(),
        "override fun onPause() {",
        "override fun onSkipToNext() {"
    )

    private fun initMediaSessionBody(): String = slice(
        serviceSource(),
        "private fun initMediaSession() {",
        "private fun aloudStatusTitle()"
    )

    /** 通知栏/锁屏的播放、暂停不能经过蓝牙映射，必须直接驱动朗读服务。 */
    @Test
    fun notificationTransportControlsBypassBluetoothMapping() {
        val play = onPlayBody()
        assertTrue("onPlay 必须直接恢复朗读：$play", play.contains("resumeReadAloud()"))
        assertFalse("onPlay 不得再问蓝牙映射：$play", play.contains("handleReaderMediaKey"))
        assertFalse("onPlay 不得带条件分支，否则回到被映射吞掉的老路：$play", play.contains("if ("))

        val pause = onPauseBody()
        assertTrue("onPause 必须直接暂停朗读：$pause", pause.contains("pauseReadAloud()"))
        assertFalse("onPause 不得再问蓝牙映射：$pause", pause.contains("handleReaderMediaKey"))
        assertFalse("onPause 不得带条件分支，否则回到被映射吞掉的老路：$pause", pause.contains("if ("))
    }

    /** 真实媒体键必须继续走广播接收器，蓝牙映射不受本次修复影响。 */
    @Test
    fun hardwareMediaKeysStillRouteThroughReceiver() {
        val session = initMediaSessionBody()
        assertTrue(
            "硬件媒体键必须保留 onMediaButtonEvent → MediaButtonReceiver.handleIntent：$session",
            session.contains("override fun onMediaButtonEvent") &&
                    session.contains("MediaButtonReceiver.handleIntent(")
        )
        assertTrue(
            "媒体会话必须保留 MediaButtonReceiver 作为媒体键接收器：$session",
            session.contains("setMediaButtonReceiver(") &&
                    session.contains("Intent.ACTION_MEDIA_BUTTON")
        )
    }
}
