package io.legado.app.help.bgm

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.legado.app.constant.AppLog
import io.legado.app.constant.LogModule

/**
 * 听书背景音乐播放器（移植自上游 PR20 的 e4d19491）。
 *
 * 三条硬约束：
 * - 第二 ExoPlayer 旁路混音，`setAudioAttributes(..., false)` 不抢音频焦点，焦点仍归朗读服务；
 * - 不注册 ACTION_AUDIO_BECOMING_NOISY，拔耳机由朗读服务统一处理并回调 [onPlaybackPaused]；
 * - 连续失败 [FAILURE_BUDGET] 次整段停，避免坏曲目反复重试刷日志。
 *
 * 节拍只跟朗读服务的 play/pause（段间隙不停 BGM）：本仓三引擎没有「真实出声」回调，
 * 按句子淡入淡出会与 TTS 合成时序打架。
 */
class BgmPlaybackController(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var player: ExoPlayer? = null
    private var settings: BgmSettings = BgmSettingsStore.read()
    private var queueSignature: List<String>? = null
    private var consecutiveFailures = 0
    private var currentVolume = 0f
    private var fadeRunnable: Runnable? = null

    /** 朗读开始 / 恢复 */
    fun onPlaybackStarted() {
        settings = BgmSettingsStore.read()
        if (!settings.enabled) {
            release()
            return
        }
        if (settings.tracks.isEmpty()) {
            log("BGM 未选择曲目，跳过播放")
            return
        }
        mainHandler.post {
            val p = ensurePlayer() ?: return@post
            p.playWhenReady = true
            p.play()
            fadeTo(settings.volume)
        }
    }

    /** 朗读暂停 */
    fun onPlaybackPaused() {
        mainHandler.post {
            player ?: return@post
            fadeTo(0f)
            mainHandler.postDelayed({ player?.pause() }, FADE_TOTAL_MS + 40)
        }
    }

    /** 设置变化（朗读服务转发 pref 变更） */
    fun reloadSettings() {
        mainHandler.post {
            val wasPlaying = player?.isPlaying == true
            settings = BgmSettingsStore.read()
            if (!settings.enabled) {
                release()
                return@post
            }
            if (!wasPlaying) return@post
            if (queueSignature != settings.tracks) {
                // 曲目变了：整队列重建
                releasePlayer()
                val fresh = ensurePlayer() ?: return@post
                fresh.playWhenReady = true
                fresh.play()
                fadeTo(settings.volume)
                return@post
            }
            val p = ensurePlayer() ?: return@post
            p.playWhenReady = true
            p.play()
            fadeTo(settings.volume)
        }
    }

    fun release() {
        mainHandler.post { releasePlayer() }
    }

    private fun releasePlayer() {
        fadeRunnable?.let { mainHandler.removeCallbacks(it) }
        fadeRunnable = null
        player?.release()
        player = null
        queueSignature = null
        currentVolume = 0f
    }

    private fun ensurePlayer(): ExoPlayer? {
        player?.let { return it }
        val tracks = settings.tracks
        if (tracks.isEmpty()) return null
        val newPlayer = ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                false
            )
            when (settings.repeatMode) {
                BgmRepeatMode.ONE -> {
                    repeatMode = Player.REPEAT_MODE_ONE
                    shuffleModeEnabled = false
                }

                BgmRepeatMode.SHUFFLE -> {
                    repeatMode = Player.REPEAT_MODE_ALL
                    shuffleModeEnabled = true
                }

                BgmRepeatMode.LIST -> {
                    repeatMode = Player.REPEAT_MODE_ALL
                    shuffleModeEnabled = false
                }
            }
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        consecutiveFailures = 0
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    consecutiveFailures++
                    log("BGM 播放出错(${consecutiveFailures}):${error.localizedMessage}")
                    if (consecutiveFailures >= FAILURE_BUDGET) {
                        log("BGM 连续失败 $FAILURE_BUDGET 次，停止背景音乐")
                        releasePlayer()
                    }
                }
            })
            volume = 0f
        }
        newPlayer.setMediaItems(tracks.map { MediaItem.fromUri(it) })
        newPlayer.prepare()
        player = newPlayer
        queueSignature = tracks
        return newPlayer
    }

    private fun fadeTo(target: Float) {
        val p = player ?: return
        fadeRunnable?.let { mainHandler.removeCallbacks(it) }
        fadeRunnable = null
        val from = currentVolume
        if (from == target) {
            p.volume = target
            return
        }
        var step = 0
        val runnable = object : Runnable {
            override fun run() {
                step++
                currentVolume = from + (target - from) * step / FADE_STEPS
                player?.volume = currentVolume
                if (step < FADE_STEPS && player != null) {
                    mainHandler.postDelayed(this, FADE_STEP_MS)
                }
            }
        }
        fadeRunnable = runnable
        mainHandler.postDelayed(runnable, FADE_STEP_MS)
    }

    private fun log(message: String) {
        AppLog.put(message, module = LogModule.READ_ALOUD)
    }

    companion object {
        private const val FADE_STEPS = 20
        private const val FADE_STEP_MS = 20L
        private const val FADE_TOTAL_MS = FADE_STEPS * FADE_STEP_MS
        private const val FAILURE_BUDGET = 3
    }
}
