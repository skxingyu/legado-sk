package io.legado.app.help.bgm

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.putPrefInt
import io.legado.app.utils.putPrefString
import splitties.init.appCtx

/**
 * 听书背景音乐设置（移植自上游 PR20 的 e4d19491）。
 *
 * 只做本地音频文件/URL 队列：曲目列表存 [PreferKey.bgmSettings] 的 JSON，
 * 开关/音量/循环模式各用独立键，便于朗读服务监听热更新。
 */
enum class BgmRepeatMode(val preferenceValue: String) {
    LIST("0"),
    ONE("1"),
    SHUFFLE("2");

    companion object {
        fun fromPreference(value: String?): BgmRepeatMode {
            return entries.firstOrNull { it.preferenceValue == value } ?: LIST
        }
    }
}

data class BgmSettings(
    val enabled: Boolean = false,
    val volume: Float = 0.15f,
    val repeatMode: BgmRepeatMode = BgmRepeatMode.LIST,
    val tracks: List<String> = emptyList()
)

object BgmSettingsStore {

    fun read(): BgmSettings {
        val tracks = appCtx.getPrefString(PreferKey.bgmSettings)
            ?.let { GSON.fromJsonArray<String>(it).getOrNull() }
            .orEmpty()
        return BgmSettings(
            enabled = appCtx.getPrefBoolean(PreferKey.bgmEnabled, false),
            volume = appCtx.getPrefInt(PreferKey.bgmVolume, 15) / 100f,
            repeatMode = BgmRepeatMode.fromPreference(appCtx.getPrefString(PreferKey.bgmRepeatMode)),
            tracks = tracks
        )
    }

    fun write(settings: BgmSettings) {
        appCtx.putPrefBoolean(PreferKey.bgmEnabled, settings.enabled)
        appCtx.putPrefInt(PreferKey.bgmVolume, (settings.volume.coerceIn(0f, 1f) * 100).toInt())
        appCtx.putPrefString(PreferKey.bgmRepeatMode, settings.repeatMode.preferenceValue)
        appCtx.putPrefString(PreferKey.bgmSettings, GSON.toJson(settings.tracks))
    }

    /** SAF 追加曲目：content:// 需持久化读权限，否则重启后读不到 */
    fun addTracks(uris: List<Uri>): Int {
        if (uris.isEmpty()) return 0
        val settings = read()
        val tracks = settings.tracks.toMutableList()
        var added = 0
        uris.forEach { uri ->
            runCatching {
                appCtx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            if (tracks.add(uri.toString())) {
                added++
            }
        }
        if (added > 0) {
            write(settings.copy(tracks = tracks))
        }
        return added
    }

    fun removeTrack(index: Int): BgmSettings {
        val settings = read()
        if (index !in settings.tracks.indices) return settings
        val tracks = settings.tracks.toMutableList()
        val removed = tracks.removeAt(index)
        runCatching {
            appCtx.contentResolver.releasePersistableUriPermission(
                Uri.parse(removed),
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        return settings.copy(tracks = tracks).also(::write)
    }

    fun tracksSummary(): String {
        val tracks = read().tracks
        return if (tracks.isEmpty()) {
            appCtx.getString(R.string.bgm_pick_tracks_summary)
        } else {
            appCtx.getString(R.string.bgm_picked_count, tracks.size)
        }
    }
}
