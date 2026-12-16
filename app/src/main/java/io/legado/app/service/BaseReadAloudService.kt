@file:Suppress("DEPRECATION")

package io.legado.app.service

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.annotation.CallSuper
import androidx.core.app.NotificationCompat
import androidx.core.view.setPadding
import androidx.lifecycle.lifecycleScope
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Status
import io.legado.app.help.MediaHelp
import io.legado.app.help.bgm.BgmPlaybackController
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.glide.ImageLoader
import io.legado.app.help.readaloud.readAloudNotificationAverageColor
import io.legado.app.help.readaloud.readAloudNotificationCardBackground
import io.legado.app.help.readaloud.readAloudNotificationCardBottomColor
import io.legado.app.help.readaloud.readAloudNotificationCardColor
import io.legado.app.help.readaloud.readAloudNotificationCoverThumbnail
import io.legado.app.help.readaloud.readAloudNotificationProgressSpan
import io.legado.app.lib.permission.Permissions
import io.legado.app.lib.permission.PermissionsCompat
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadAloudPosition
import io.legado.app.model.ReadAloudUiState
import io.legado.app.model.ReadBook
import io.legado.app.receiver.MediaButtonReceiver
import io.legado.app.ui.book.audio.AudioPlayActivity
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.utils.LogUtils
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.broadcastPendingIntent
import io.legado.app.utils.dpToPx
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.navigationBarHeight
import io.legado.app.utils.observeEvent
import io.legado.app.utils.observeSharedPreferences
import io.legado.app.utils.postEvent
import io.legado.app.utils.putPrefInt
import io.legado.app.utils.toDurationTime
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import splitties.systemservices.audioManager
import splitties.systemservices.notificationManager
import splitties.systemservices.powerManager
import splitties.systemservices.telephonyManager
import splitties.systemservices.wifiManager
import kotlin.math.abs

/**
 * 章节定时额度判定（纯函数，便于直接断言行为而不是断言源码文本）。
 *
 * 只有引擎自然读完（syncView=false）且本章真的推出过音频（[chapterAdvanced]）才消耗一章：
 * 用户显式跳章不消耗；额度已用完不消耗；空章/朗读列表为空等「没出声就换章」不消耗。
 */
internal fun decideChapterConsumption(
    syncView: Boolean,
    timeChapter: Int,
    chapterAdvanced: Boolean
): Boolean = !syncView && timeChapter > 0 && chapterAdvanced

/**
 * 朗读服务
 */
abstract class BaseReadAloudService : BaseService(),
    AudioManager.OnAudioFocusChangeListener {
    private var bgmController: BgmPlaybackController? = null

    companion object {
        /** 这些状态在播放线程（IO）写、在主线程读，必须 @Volatile 才能及时可见。 */
        @Volatile
        @JvmStatic
        var isRun = false
            private set

        @Volatile
        @JvmStatic
        var pause = true
            private set

        @Volatile
        @JvmStatic
        var loading = false
            private set

        @Volatile
        @JvmStatic
        var timeMinute: Int = 0
            private set

        /**
         * 按章节定时：剩余章数，0=未启用。与 [timeMinute] 互斥（设定任一种即清另一种）。
         * 只在引擎自然读完一章（`nextChapter(syncView = false)`）时递减，用户显式跳章不消耗；
         * 归零时停止朗读且**不再推进到下一章**（即停在读完的那一章末尾）。
         */
        @Volatile
        @JvmStatic
        var timeChapter: Int = 0
            private set

        /** 章节定时的档位（本章/3章/5章）：面板、听书页弹窗与选择器共用，防止三处漂移。 */
        val chapterTimerOptions: IntArray = intArrayOf(1, 3, 5)

        /** 章节定时剩余章数文案；未启用返回 null（调用方回退分钟显示）。 */
        fun chapterTimerRemainingText(): String? =
            timeChapter.takeIf { it > 0 }?.let { appCtx.getString(R.string.timer_chapter, it) }

        /** 章节定时的档位文案（选择器/快捷档共用）。 */
        fun chapterTimerOptionText(count: Int): String =
            if (count <= 1) {
                appCtx.getString(R.string.timer_chapter_current)
            } else {
                appCtx.getString(R.string.timer_chapter_m, count)
            }

        @JvmStatic
        var runningClass: Class<*>? = null
            private set

        @Volatile
        var readAloudProgress: ReadAloudProgress? = null
            private set

        fun publishReadAloudProgress(progress: ReadAloudProgress) {
            readAloudProgress = progress
            postEvent(EventBus.READ_ALOUD_PROGRESS, progress)
        }

        fun isPlay(): Boolean {
            return isRun && !pause
        }

        private const val TAG = "BaseReadAloudService"
        private const val MIN_READ_ALOUD_PRELOAD_LENGTH = 300
    }

    private val useWakeLock = appCtx.getPrefBoolean(PreferKey.readAloudWakeLock, false)
    private val wakeLock by lazy {
        powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "legado:ReadAloudService")
            .apply {
                this.setReferenceCounted(false)
            }
    }
    private val wifiLock by lazy {
        @Suppress("DEPRECATION")
        wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "legado:ReadAloudService")
            ?.apply {
                setReferenceCounted(false)
            }
    }
    private val mFocusRequest: AudioFocusRequestCompat by lazy {
        MediaHelp.buildAudioFocusRequestCompat(this)
    }
    private val mediaSessionCompat by lazy {
        MediaSessionCompat(this, "readAloud")
    }
    private val phoneStateListener by lazy {
        ReadAloudPhoneStateListener()
    }
    /**
     * 朗读引擎光标：contentList（读出单元序列）、nowSpeak（当前单元下标）、
     * readAloudNumber（单元内位置映射的章节绝对位置）、textChapter、pageIndex、
     * currentChapterIndex、paragraphStartPos（当前单元内部偏移）。
     * 所有权契约：这组状态是引擎私有的位置光标，只能由引擎自己的推进方法
     * （prepareReadAloudChapter / moveToNextParagraph / prevP / nextP / seek 系列）读写，
     * 对外唯一出口是 publishAloudPosition / publishParagraphProgress 两个发布点。
     * UI 与阅读模型不得直接读写其中任何一个字段。
     */
    internal var contentList = emptyList<String>()
    internal var nowSpeak: Int = 0
    internal var readAloudNumber: Int = 0

    /**
     * 本章实际播放起点（[prepareReadAloudChapter] 记录）。
     * 换章时与 [readAloudNumber] 比较，判断本章是否真的推出过音频：
     * 空章、朗读列表为空、合成失败时两者相等，这种换章不得消耗章节定时额度。
     */
    private var chapterStartNumber: Int = 0
    internal var textChapter: TextChapter? = null
    internal var pageIndex = 0

    /**
     * 统一朗读会话的当前章节身份：BookChapter.index。
     * TTS 与书源音频都以它为共同章节身份；正文 TextChapter 只负责显示与字幕映射，
     * 不再决定音频当前正在播放哪一章。
     */
    internal var currentChapterIndex: Int = -1

    /**
     * 会话章节身份是否可以在正文 TextChapter 未就绪时建立。
     * 书源音频（SourceAudio）覆盖为 true：当前章节只认 BookChapter.index，
     * 正文未加载 / 未完成排版 / 无正文时也能启动播放；
     * TTS / HTTP TTS 必须等正文排版完成才能朗读，保持原前置条件。
     */
    protected open val sessionChapterCanStartWithoutText: Boolean get() = false
    private var needResumeOnAudioFocusGain = false
    private var needResumeOnCallStateIdle = false
    private var registeredPhoneStateListener = false
    private var dsJob: Job? = null
    private var upNotificationJob: Coroutine<*>? = null
    private var cover: Bitmap =
        BitmapFactory.decodeResource(appCtx.resources, R.drawable.icon_read_book)
    private var notificationCardCover: Bitmap? = null
    private var notificationCardBgCollapsed: Bitmap? = null
    private var notificationCardBgExpanded: Bitmap? = null
    private var notificationCardTopColor: Int = 0xFF2A2320.toInt()
    private var notificationCoverSmall: Bitmap? = null
    private var notificationCoverLarge: Bitmap? = null
    @Volatile
    private var lastProgressNotifyAt = 0L
    private var floatingWindowManager: WindowManager? = null
    private var floatingParams: WindowManager.LayoutParams? = null
    private var floatingView: View? = null
    private var floatingCoverView: ImageView? = null
    private var floatingSpeakerView: TextView? = null
    private var floatingPlayPauseView: ImageView? = null
    private var floatingLoadingAnimator: ObjectAnimator? = null
    private var floatingCoverAnimator: ObjectAnimator? = null
    private var appFloatingActivity: Activity? = null
    private var readAloudDialogFloatingHost: ReadAloudFloatingHost? = null
    private enum class FloatingHostMode {
        NONE,
        APPLICATION_PANEL,
        DESKTOP_OVERLAY,
    }

    private var floatingHostMode = FloatingHostMode.NONE
    private data class FloatingAvoidanceBounds(
        val topOnScreen: Int,
        val bottomOnScreen: Int,
    )

    private val avoidanceBounds = mutableMapOf<String, FloatingAvoidanceBounds>()
    private var dragBaseYOnScreen: Int? = null
    private var rebuildFloatingJob: Job? = null
    private val isDesktopFloating: Boolean
        get() = floatingHostMode == FloatingHostMode.DESKTOP_OVERLAY
    private val floatingHeight get() = 50.dpToPx()
    private val floatingMinY get() = 24.dpToPx()
    private val appFloatingLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) {
            appFloatingActivity = activity
            if (activity is AudioPlayActivity) {
                removeReadAloudFloatingWindow()
                upReadAloudNotification()
                return
            }
            if (activity is ReadBookActivity && !ReadAloudUiState.readerMenuVisible) {
                removeReadAloudFloatingWindow()
                upReadAloudNotification()
                return
            }
            if (AppConfig.readAloudHideFloatingWindow) {
                removeReadAloudFloatingWindow()
                upReadAloudNotification()
                return
            }
            // 回退设置：关闭“朗读悬浮窗在阅读界面外显示”后，应用内非阅读界面不显示悬浮窗
            if (!AppConfig.readAloudFloatingOutsideReader &&
                activity !is ReadBookActivity && activity !is AudioPlayActivity
            ) {
                removeReadAloudFloatingWindow()
                upReadAloudNotification()
                return
            }
            if (AppConfig.readAloudFloatOnDesktop && canDrawFloatingWindow()) {
                if (!isDesktopFloating) {
                    removeAppReadAloudFloatingWindow()
                    showReadAloudFloatingWindow()
                }
            } else {
                showReadAloudFloatingWindow()
            }
        }
        override fun onActivityPaused(activity: Activity) {
            if (appFloatingActivity === activity) {
                removeAppReadAloudFloatingWindow()
                appFloatingActivity = null
            }
        }
        override fun onActivityStopped(activity: Activity) {
            if (isRun &&
                (activity is AudioPlayActivity || activity is ReadBookActivity) &&
                canDrawFloatingWindow()
            ) {
                showReadAloudFloatingWindow()
            }
        }
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            if (appFloatingActivity === activity) {
                removeAppReadAloudFloatingWindow()
                appFloatingActivity = null
            }
        }
    }
    var pageChanged = false
    private var toLast = false
    var paragraphStartPos = 0

    /**
     * 页间分段：true=跨页的段从页边界裂成真正的两个朗读单元（边界绝对准，段间有停顿）；
     * false=整段传给 TTS，翻页时机由朗读位置过界自然触发。
     *
     * 【预测换页 · 预留挂载点】未来可在此开关关闭时按“文字量比例预估音频时刻”翻页：
     * TTS 返回整段音频时长 T、单元内页边界在字符占比 r 处 → 引擎按播放进度
     * 在 T×r 时刻发布前进位置事件（经 upTtsProgress/postReadAloudTextPosition 输出），
     * 翻页与否仍由 UI 侧跟随规则判定。约束：预测只允许影响位置事件的发布时机，
     * 不得新增显示进度写点、不得绕过位置事件直改 UI。
     */
    var pageSplit = false
        private set
    @Volatile
    private var readAloudStartRequest = 0L

    @Volatile
    private var preparedReadAloudStartRequest = -1L
    private val readAloudPrepareMutex = Mutex()

    internal fun minReadAloudPreloadLength(): Int {
        return MIN_READ_ALOUD_PRELOAD_LENGTH
    }

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY == intent.action) {
                pauseReadAloud()
            }
        }
    }

    private fun canDrawFloatingWindow(): Boolean {
        return !AppConfig.readAloudHideFloatingWindow &&
                AppConfig.readAloudFloatOnDesktop &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this))
    }

    private fun showReadAloudFloatingWindow() {
        if (!isMainThread()) {
            lifecycleScope.launch(Main) {
                showReadAloudFloatingWindow()
            }
            return
        }
        // 回退设置：关闭“朗读悬浮窗在阅读界面外显示”后，应用内前台是非阅读界面时不显示；
        // 前台无 Activity（已退到桌面）时仍由“悬浮到桌面”独立决定，不受此开关影响
        val foreground = appFloatingActivity
        if (!AppConfig.readAloudFloatingOutsideReader &&
            foreground != null && foreground !is ReadBookActivity && foreground !is AudioPlayActivity
        ) {
            removeReadAloudFloatingWindow()
            upReadAloudNotification()
            return
        }
        if (AppConfig.readAloudHideFloatingWindow) {
            removeReadAloudFloatingWindow()
            upReadAloudNotification()
            return
        }
        if (appFloatingActivity is AudioPlayActivity) {
            removeReadAloudFloatingWindow()
            upReadAloudNotification()
            return
        }
        val activeReader = ReadBookActivity.activeActivity()
        val reader = appFloatingActivity as? ReadBookActivity ?: activeReader
        if (activeReader != null && !ReadAloudUiState.readerMenuVisible) {
            removeReadAloudFloatingWindow()
            upReadAloudNotification()
            return
        }
        if (floatingView != null) {
            if (!isDesktopFloating && reader == null) {
                removeReadAloudFloatingWindow()
                upReadAloudNotification()
            } else if (!isDesktopFloating && reader != null) {
                ensureAppReadAloudFloatingHost(resolveAppReadAloudFloatingHost(reader))
            }
            return
        }
        if (canDrawFloatingWindow()) {
            showDesktopReadAloudFloatingWindow()
        } else if (reader != null) {
            showAppReadAloudFloatingWindow(reader)
        } else {
            removeReadAloudFloatingWindow()
            upReadAloudNotification()
        }
    }

    private fun showDesktopReadAloudFloatingWindow() {
        runCatching {
            val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            val view = createReadAloudFloatingView()
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                floatingHeight,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    WindowManager.LayoutParams.TYPE_PHONE
                },
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.START or Gravity.TOP
                x = readAloudFloatingX()
                y = readAloudDesktopFloatingY()
            }
            windowManager.addView(view, params)
            floatingWindowManager = windowManager
            floatingParams = params
            floatingView = view
            floatingHostMode = FloatingHostMode.DESKTOP_OVERLAY
            onReadAloudFloatingAttached(view)
        }.onFailure {
            AppLog.put("显示朗读悬浮窗失败\n${it.localizedMessage}", it)
        }
    }

    private fun showAppReadAloudFloatingWindow(activity: ReadBookActivity) {
        runCatching {
            val view = createReadAloudFloatingView()
            addAppReadAloudFloatingWindow(
                resolveAppReadAloudFloatingHost(activity),
                view,
            )
            onReadAloudFloatingAttached(view)
        }.onFailure {
            clearReadAloudFloatingRefs()
            AppLog.put("显示App内朗读悬浮窗失败\n${it.localizedMessage}", it)
        }
    }

    private fun resolveAppReadAloudFloatingHost(
        activity: ReadBookActivity,
    ): ReadAloudFloatingHost {
        readAloudDialogFloatingHost?.let { return it }
        val token = activity.window?.decorView?.windowToken
            ?: error("ReadBookActivity window token is unavailable for the read-aloud panel")
        return ReadAloudFloatingHost(activity.windowManager, token)
    }

    private fun addAppReadAloudFloatingWindow(
        host: ReadAloudFloatingHost,
        view: View,
    ) {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            floatingHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.START or Gravity.TOP
            x = readAloudFloatingX()
            y = readAloudFloatingY()
            token = host.token
            title = "ReadAloudFloating"
        }
        host.windowManager.addView(view, params)
        floatingWindowManager = host.windowManager
        floatingParams = params
        floatingView = view
        floatingHostMode = FloatingHostMode.APPLICATION_PANEL
    }

    private fun ensureAppReadAloudFloatingHost(host: ReadAloudFloatingHost) {
        val view = floatingView ?: return
        if (floatingParams?.token == host.token) return
        detachFloatingView(view)
        try {
            addAppReadAloudFloatingWindow(host, view)
            onReadAloudFloatingAttached(view)
        } catch (error: Throwable) {
            clearReadAloudFloatingRefs()
            throw error
        }
    }

    private fun detachFloatingView(view: View) {
        val windowManager = checkNotNull(floatingWindowManager) {
            "Floating WindowManager is missing while a read-aloud panel is attached"
        }
        windowManager.removeView(view)
        floatingWindowManager = null
        floatingParams = null
        floatingHostMode = FloatingHostMode.NONE
    }

    private fun onReadAloudFloatingAttached(view: View) {
        updateReadAloudFloatingVisibility(true)
        updateReadAloudFloatingCover()
        updateReadAloudFloatingPlayState()
        applyReadAloudFloatingAvoidance()
    }

    /**
     * 当前段落说话人标签（如「秦守 · 沉稳青年」）。
     * 由具体引擎覆写；返回 null 时浮动窗不显示该行，不占空间。
     */
    open fun currentSpeakerLabel(): String? = null

    /** 点击说话人标签：默认无动作，引擎可覆写（例如打开角色/音色编辑）。 */
    open fun onSpeakerLabelClick() = Unit

    protected fun refreshFloatingSpeakerLabel() {
        val view = floatingSpeakerView ?: return
        val label = runCatching { currentSpeakerLabel() }.getOrNull()
        if (label.isNullOrBlank()) {
            view.visibility = View.GONE
        } else {
            view.text = label
            view.visibility = View.VISIBLE
        }
    }

    private fun createReadAloudFloatingView(): View {
        val height = floatingHeight
        val coverSize = 40.dpToPx()
        val iconSize = 36.dpToPx()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(5.dpToPx(), 0, 8.dpToPx(), 0)
            background = GradientDrawable().apply {
                cornerRadius = height / 2f
                setColor(Color.argb(214, 92, 128, 130))
                setStroke(1.dpToPx(), Color.argb(72, 255, 255, 255))
            }
        }
        floatingCoverView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
                clipToOutline = true
            }
            contentDescription = getString(R.string.continue_read)
            setOnClickListener { openReadAloudBook() }
        }
        container.addView(floatingCoverView, LinearLayout.LayoutParams(coverSize, coverSize))
        floatingSpeakerView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
            setOnClickListener { onSpeakerLabelClick() }
        }
        container.addView(
            floatingSpeakerView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0f).apply {
                width = 96.dpToPx()
                marginStart = 8.dpToPx()
            }
        )
        floatingPlayPauseView = ImageView(this).apply {
            setPadding(8.dpToPx())
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(58, 255, 255, 255))
                setStroke(2.dpToPx(), Color.argb(84, 255, 255, 255))
            }
            contentDescription = getString(R.string.read_aloud_pause_resume)
            setOnClickListener {
                if (pause) {
                    ReadAloud.resume(this@BaseReadAloudService)
                } else {
                    ReadAloud.pause(this@BaseReadAloudService)
                }
            }
        }
        container.addView(
            floatingPlayPauseView,
            LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginStart = 10.dpToPx()
                marginEnd = 8.dpToPx()
            }
        )
        val closeView = ImageView(this).apply {
            setImageResource(R.drawable.ic_close_x)
            setColorFilter(Color.WHITE)
            setPadding(8.dpToPx())
            contentDescription = getString(R.string.stop)
            setOnClickListener {
                postEvent(EventBus.CLOSE_READ_ALOUD_DIALOG, true)
                ReadAloud.stop(this@BaseReadAloudService)
            }
        }
        container.addView(closeView, LinearLayout.LayoutParams(iconSize, iconSize))
        return ReadAloudFloatingLayout(this).apply {
            addView(
                container,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, height)
            )
            if (!canDrawFloatingWindow()) {
                translationZ = 32.dpToPx().toFloat()
            }
        }
    }

    private fun updateReadAloudFloatingCover() {
        refreshFloatingSpeakerLabel()
        if (!isMainThread()) {
            lifecycleScope.launch(Main) {
                updateReadAloudFloatingCover()
            }
            return
        }
        floatingCoverView?.setImageDrawable(BitmapDrawable(resources, cover))
    }

    private fun updateReadAloudFloatingPlayState() {
        if (!isMainThread()) {
            lifecycleScope.launch(Main) {
                updateReadAloudFloatingPlayState()
            }
            return
        }
        floatingPlayPauseView?.setImageResource(
            when {
                loading -> R.drawable.ic_refresh_black_24dp
                pause -> R.drawable.ic_play_24dp
                else -> R.drawable.ic_pause_24dp
            }
        )
        updateFloatingLoadingAnimation()
        updateFloatingCoverAnimation()
    }

    private fun updateFloatingLoadingAnimation() {
        val view = floatingPlayPauseView ?: return
        if (loading) {
            if (floatingLoadingAnimator?.isStarted == true) return
            floatingLoadingAnimator?.cancel()
            floatingLoadingAnimator = ObjectAnimator.ofFloat(view, View.ROTATION, 0f, 360f).apply {
                duration = 900
                repeatCount = ObjectAnimator.INFINITE
                interpolator = LinearInterpolator()
                start()
            }
        } else {
            floatingLoadingAnimator?.cancel()
            floatingLoadingAnimator = null
            view.rotation = 0f
        }
    }

    private fun updateFloatingCoverAnimation(restart: Boolean = false) {
        val view = floatingCoverView ?: return
        if (AppConfig.readAloudCoverRotation && isPlay() && !loading) {
            if (!restart && floatingCoverAnimator?.isStarted == true) return
            floatingCoverAnimator?.cancel()
            val startRotation = view.rotation
            floatingCoverAnimator = ObjectAnimator.ofFloat(
                view,
                View.ROTATION,
                startRotation,
                startRotation + 360f
            ).apply {
                duration = AppConfig.readAloudCoverRotationDuration.toLong()
                repeatCount = ObjectAnimator.INFINITE
                interpolator = LinearInterpolator()
                start()
            }
        } else {
            floatingCoverAnimator?.cancel()
            floatingCoverAnimator = null
            view.rotation = 0f
        }
    }

    private fun removeReadAloudFloatingWindow() {
        if (!isMainThread()) {
            lifecycleScope.launch(Main) {
                removeReadAloudFloatingWindow()
            }
            return
        }
        floatingView?.let(::detachFloatingView)
        clearReadAloudFloatingRefs()
    }

    private fun clearReadAloudFloatingRefs() {
        floatingLoadingAnimator?.cancel()
        floatingLoadingAnimator = null
        floatingCoverAnimator?.cancel()
        floatingCoverAnimator = null
        floatingPlayPauseView?.rotation = 0f
        floatingCoverView?.rotation = 0f
        floatingView = null
        floatingParams = null
        floatingWindowManager = null
        floatingHostMode = FloatingHostMode.NONE
        avoidanceBounds.clear()
        dragBaseYOnScreen = null
        floatingCoverView = null
        floatingPlayPauseView = null
        updateReadAloudFloatingVisibility(false)
    }

    private fun updateReadAloudFloatingVisibility(visible: Boolean) {
        if (ReadAloudUiState.readAloudFloatingVisible == visible) return
        ReadAloudUiState.setReadAloudFloatingVisible(visible)
        postEvent(EventBus.READ_ALOUD_FLOATING_VISIBILITY, visible)
    }

    private fun removeAppReadAloudFloatingWindow() {
        if (isDesktopFloating) {
            return
        }
        removeReadAloudFloatingWindow()
    }

    private fun openReadAloudBook() {
        ReadAloud.openAudioPlayActivity(this)
    }

    private fun isMainThread(): Boolean {
        return Looper.myLooper() == Looper.getMainLooper()
    }

    private fun defaultReadAloudFloatingX() = 18.dpToPx()

    private fun defaultReadAloudFloatingY(): Int {
        return (floatingUsableHeight() - 220.dpToPx()).coerceAtLeast(72.dpToPx())
    }

    private fun readAloudFloatingX(): Int {
        return appCtx.getPrefInt(PreferKey.readAloudFloatX, defaultReadAloudFloatingX())
            .coerceAtLeast(0)
    }

    private fun readAloudFloatingY(): Int {
        return coerceReadAloudFloatingY(
            appCtx.getPrefInt(PreferKey.readAloudFloatY, defaultReadAloudFloatingY())
        )
    }

    private fun readAloudDesktopFloatingY(): Int {
        return coerceReadAloudDesktopFloatingY(screenYToDesktopY(readAloudFloatingY()))
    }

    private fun floatingUsableHeight(): Int {
        return resources.displayMetrics.heightPixels.coerceAtLeast(120.dpToPx())
    }

    private fun coerceReadAloudFloatingY(y: Int): Int {
        val maxY = (floatingUsableHeight() - floatingHeight - 10.dpToPx())
            .coerceAtLeast(floatingMinY)
        return y.coerceIn(floatingMinY, maxY)
    }

    private fun coerceReadAloudDesktopFloatingY(y: Int): Int {
        val maxY = screenYToDesktopY(floatingUsableHeight() - floatingHeight - 10.dpToPx())
            .coerceAtLeast(floatingMinY)
        return y.coerceIn(floatingMinY, maxY)
    }

    private fun screenYToDesktopY(y: Int): Int {
        return y - navigationBarHeight
    }

    private fun desktopYToScreenY(y: Int): Int {
        return y + navigationBarHeight
    }

    private fun updateReadAloudFloatingPosition(view: View, x: Int, y: Int) {
        val fixedX = x.coerceAtLeast(0)
        val params = checkNotNull(floatingParams) {
            "Floating layout params are missing while moving the read-aloud panel"
        }
        val manager = checkNotNull(floatingWindowManager) {
            "Floating WindowManager is missing while moving the read-aloud panel"
        }
        val requestedScreenY = if (isDesktopFloating) desktopYToScreenY(y) else y
        dragBaseYOnScreen = coerceReadAloudFloatingY(requestedScreenY)
        params.x = fixedX
        params.y = resolveFloatingWindowY(view)
        manager.updateViewLayout(view, params)
    }

    private fun saveReadAloudFloatingPosition(x: Int, y: Int) {
        appCtx.putPrefInt(PreferKey.readAloudFloatX, x.coerceAtLeast(0))
        val fallbackScreenY = if (isDesktopFloating) desktopYToScreenY(y) else y
        appCtx.putPrefInt(
            PreferKey.readAloudFloatY,
            dragBaseYOnScreen ?: coerceReadAloudFloatingY(fallbackScreenY),
        )
        dragBaseYOnScreen = null
        applyReadAloudFloatingAvoidance()
    }

    private inner class ReadAloudFloatingLayout(context: Context) : FrameLayout(context) {
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var dragging = false

        init {
            isClickable = true
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val params = checkNotNull(floatingParams) {
                        "Floating layout params are missing when dragging starts"
                    }
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragging = false
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (kotlin.math.abs(dx) > 6.dpToPx() || kotlin.math.abs(dy) > 6.dpToPx()) {
                        dragging = true
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    return dragging
                }
            }
            return dragging
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!dragging) return super.onTouchEvent(event)
            when (event.action) {
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    updateReadAloudFloatingPosition(this, initialX + dx, initialY + dy)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val params = checkNotNull(floatingParams) {
                        "Floating layout params are missing when dragging ends"
                    }
                    saveReadAloudFloatingPosition(
                        params.x,
                        params.y,
                    )
                    dragging = false
                }
            }
            return true
        }
    }

    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        readAloudProgress = null
        isRun = true
        pause = false
        runningClass = this::class.java
        observeLiveBus()
        initMediaSession()
        initBroadcastReceiver()
        initPhoneStateListener()
        bgmController = BgmPlaybackController(this)
        application.registerActivityLifecycleCallbacks(appFloatingLifecycleCallbacks)
        appFloatingActivity = ReadBookActivity.activeActivity()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        // 按章节定时是会话内一次性设定（不持久化）：服务每次启动都从关闭开始。
        timeChapter = 0
        setTimer(AppConfig.ttsTimer)
        showReadAloudFloatingWindow()
        if (AppConfig.ttsTimer > 0) {
            toastOnUi("朗读定时 ${AppConfig.ttsTimer} 分钟")
        }
        execute {
            ImageLoader
                .loadBitmap(this@BaseReadAloudService, ReadBook.book?.getDisplayCover())
                .submit()
                .get()
        }.onSuccess {
            if (it.width > 16 && it.height > 16) {
                cover = it
                updateReadAloudFloatingCover()
                upReadAloudNotification()
            }
        }
    }

    fun observeLiveBus() {
        observeEvent<Bundle>(EventBus.READ_ALOUD_PLAY) {
            val play = it.getBoolean("play")
            val pageIndex = it.getInt("pageIndex")
            val startPos = it.getInt("startPos")
            requestReadAloud(play, pageIndex, startPos)
        }
        observeEvent<ReadAloudFloatingObstruction>(EventBus.READ_ALOUD_FLOATING_AVOIDANCE) {
            onReadAloudFloatingAvoidance(it)
        }
        observeEvent<ReadAloudDialogFloatingPresentation>(
            EventBus.READ_ALOUD_DIALOG_FLOATING_PRESENTATION
        ) {
            readAloudDialogFloatingHost = it.host
            showReadAloudFloatingWindow()
        }
        observeEvent<Boolean>(EventBus.READ_BOOK_ACTIVITY_ACTIVE) {
            if (it) {
                appFloatingActivity = ReadBookActivity.activeActivity() ?: appFloatingActivity
                showReadAloudFloatingWindow()
            } else {
                avoidanceBounds.clear()
                dragBaseYOnScreen = null
                applyReadAloudFloatingAvoidance()
            }
        }
        observeEvent<Boolean>(EventBus.READ_MAIN_MENU_VISIBILITY) {
            showReadAloudFloatingWindow()
        }
        observeSharedPreferences { _, key ->
            when (key) {
                PreferKey.bgmSettings,
                PreferKey.bgmEnabled,
                PreferKey.bgmVolume,
                PreferKey.bgmRepeatMode -> {
                    bgmController?.reloadSettings()
                }
                PreferKey.ignoreAudioFocus,
                PreferKey.pauseReadAloudWhilePhoneCalls -> {
                    initPhoneStateListener()
                }
                PreferKey.readAloudFloatOnDesktop -> {
                    rebuildReadAloudFloatingWindow()
                    postEvent(PreferKey.readAloudFloatOnDesktop, "")
                }
                PreferKey.readAloudHideFloatingWindow -> {
                    rebuildReadAloudFloatingWindow()
                    upReadAloudNotification()
                    postEvent(PreferKey.readAloudHideFloatingWindow, "")
                }
                PreferKey.readAloudFloatingOutsideReader -> {
                    rebuildReadAloudFloatingWindow()
                    postEvent(PreferKey.readAloudFloatingOutsideReader, "")
                }
                PreferKey.readAloudCoverRotation -> {
                    updateFloatingCoverAnimation()
                    postEvent(PreferKey.readAloudCoverRotation, "")
                }
                PreferKey.readAloudCoverRotationDuration -> {
                    updateFloatingCoverAnimation(restart = true)
                    postEvent(PreferKey.readAloudCoverRotationDuration, "")
                }
            }
        }
    }

    private fun requestReadAloud(play: Boolean, pageIndex: Int, startPos: Int) {
        val request = ++readAloudStartRequest
        preparedReadAloudStartRequest = -1L
        // Stop callbacks and playback owned by the previous target before preparing the new one.
        playStop()
        newReadAloud(request, play, pageIndex, startPos)
    }

    private fun rebuildReadAloudFloatingWindow() {
        removeReadAloudFloatingWindow()
        showReadAloudFloatingWindow()
    }

    private fun rebuildReadAloudFloatingWindowDelay() {
        rebuildFloatingJob?.cancel()
        rebuildFloatingJob = lifecycleScope.launch(Main) {
            delay(300)
            rebuildReadAloudFloatingWindow()
        }
    }

    @CallSuper
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rebuildReadAloudFloatingWindowDelay()
    }

    private fun onReadAloudFloatingAvoidance(obstruction: ReadAloudFloatingObstruction) {
        if (obstruction.source.isBlank()) {
            return
        }
        if (obstruction.active) {
            // SK 定制（审查修复）：bounds 来自外部上报（旋转/窗口切换/异常 insets 时可为非法区间），
            // 抛 IllegalArgumentException 会直接崩溃朗读服务；改为记录并跳过该避让源。
            //
            // 注意不能在此 return：本函数末尾的 applyReadAloudFloatingAvoidance() 是唯一调用点，
            // 早退会跳过它；且该 source 上一轮留下的合法区间不会被清除，悬浮窗会被一个
            // 已经不存在的遮挡区持续挤走。故非法时清除陈旧项后继续走到末尾统一后处理。
            if (obstruction.topOnScreen < 0 ||
                obstruction.bottomOnScreen <= obstruction.topOnScreen
            ) {
                AppLog.put(
                    "朗读悬浮窗避让源 bounds 非法，忽略: " +
                        "[${obstruction.topOnScreen}, ${obstruction.bottomOnScreen}]"
                )
                avoidanceBounds.remove(obstruction.source)
            } else {
                avoidanceBounds[obstruction.source] = FloatingAvoidanceBounds(
                    obstruction.topOnScreen,
                    obstruction.bottomOnScreen,
                )
            }
        } else {
            avoidanceBounds.remove(obstruction.source)
        }
        applyReadAloudFloatingAvoidance()
    }

    private fun applyReadAloudFloatingAvoidance() {
        val view = floatingView ?: return
        val params = checkNotNull(floatingParams) {
            "Floating layout params are missing while applying read-aloud avoidance"
        }
        val manager = checkNotNull(floatingWindowManager) {
            "Floating WindowManager is missing while applying read-aloud avoidance"
        }
        val targetY = resolveFloatingWindowY(view)
        if (params.y != targetY) {
            params.y = targetY
            manager.updateViewLayout(view, params)
        }
    }

    private fun resolveFloatingWindowY(view: View): Int {
        val height = view.height.takeIf { it > 0 } ?: floatingHeight
        val targetScreenY = resolveFloatingScreenY(height)
        return if (isDesktopFloating) screenYToDesktopY(targetScreenY) else targetScreenY
    }

    private fun resolveFloatingScreenY(height: Int): Int {
        val gap = 10.dpToPx()
        val minY = floatingMinY
        val maxY = (floatingUsableHeight() - height - gap).coerceAtLeast(minY)
        val baseY = (dragBaseYOnScreen ?: readAloudFloatingY()).coerceIn(minY, maxY)
        val candidates = linkedSetOf(baseY)
        avoidanceBounds.values.forEach { bounds ->
            candidates += (bounds.topOnScreen - height - gap).coerceIn(minY, maxY)
            candidates += (bounds.bottomOnScreen + gap).coerceIn(minY, maxY)
        }
        return candidates
            .asSequence()
            .filter { candidate ->
                avoidanceBounds.values.none { bounds ->
                    candidate + height + gap > bounds.topOnScreen &&
                        candidate < bounds.bottomOnScreen + gap
                }
            }
            .minByOrNull { candidate -> abs(candidate - baseY) }
            // SK 定制（审查修复）：避让区覆盖全部可用区间时原 error() 会崩溃朗读服务；
            // 改为记录并回退到基准位置。
            ?: run {
                AppLog.put("朗读悬浮窗无可用避让位置，回退到基准位置")
                baseY.coerceIn(minY, maxY)
            }
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLocks()
        isRun = false
        pause = true
        loading = false
        // ⚠️ 定时状态必须随会话一起清掉：分钟定时有 AppConfig.ttsTimer 兜底显示，
        // 而按章节定时没有持久化默认值，残留的 timeChapter 会让下次打开面板仍显示
        // 「还剩 N 章」而实际并无倒计时（已实机复现）。这里清零并通知界面。
        clearChapterTimer()
        if (runningClass == this::class.java) {
            runningClass = null
            readAloudProgress = null
            ReadAloud.clearAloudPosition()
        }
        abandonFocus()
        bgmController?.release()
        bgmController = null
        unregisterReceiver(broadcastReceiver)
        postEvent(EventBus.ALOUD_STATE, Status.STOP)
        removeReadAloudFloatingWindow()
        notificationManager.cancel(NotificationId.ReadAloudService)
        application.unregisterActivityLifecycleCallbacks(appFloatingLifecycleCallbacks)
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_STOPPED)
        mediaSessionCompat.release()
        ReadBook.uploadProgress()
        unregisterPhoneStateListener(phoneStateListener)
        upNotificationJob?.invokeOnCompletion {
            notificationManager.cancel(NotificationId.ReadAloudService)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.play -> requestReadAloud(
                play = intent.getBooleanExtra("play", true),
                pageIndex = intent.getIntExtra("pageIndex", ReadBook.durPageIndex),
                startPos = intent.getIntExtra("startPos", 0),
            )

            IntentAction.pause -> pauseReadAloud()
            IntentAction.resume -> resumeReadAloud()
            IntentAction.upTtsSpeechRate -> upSpeechRate(true)
            IntentAction.refreshTtsRoute -> refreshTtsRoute()
            IntentAction.prevParagraph -> prevP()
            IntentAction.nextParagraph -> nextP()
            IntentAction.seekReadAloudProgress -> seekToReadAloudProgress(
                intent.getIntExtra("chapterIndex", -1),
                intent.getIntExtra("position", -1),
                intent.getBooleanExtra("syncView", false)
            )
            IntentAction.seekReadAloudTextPosition -> seekToReadAloudTextPosition(
                intent.getIntExtra("chapterIndex", -1),
                intent.getIntExtra("chapterPosition", -1)
            )
            IntentAction.setSpeed -> setPlaybackSpeed(intent.getFloatExtra("speed", Float.NaN))
            IntentAction.prev -> prevChapter(intent.getBooleanExtra("syncView", false))
            IntentAction.next -> nextChapter(intent.getBooleanExtra("syncView", false))
            IntentAction.addTimer -> addTimer()
            IntentAction.setTimer -> setTimer(intent.getIntExtra("minute", 0))
            IntentAction.setChapterTimer -> setChapterTimer(
                intent.getIntExtra("chapterCount", 0)
            )
            IntentAction.stop -> stopSelf()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun newReadAloud(
        request: Long,
        play: Boolean,
        pageIndex: Int,
        startPos: Int,
    ) {
        // SK 定制（重放上游 68c06ed3）：串行准备 + 主线程确认令牌。
        // 章节准备会改共享播放字段（contentList/nowSpeak/readAloudNumber/pageIndex…），
        // 旧请求必须退出后新请求才能准备；否则两个请求的 prepare 在 IO 线程池上交错
        // 写同一组字段，play() 消费到的是混合游标——表现为双击/从本页听多跳段落。
        execute {
            readAloudPrepareMutex.withLock {
                if (request != readAloudStartRequest) return@withLock
                val textChapter = ReadBook.curTextChapter
                var preparedText = false
                if (!sessionChapterCanStartWithoutText) {
                    if (textChapter == null ||
                        !prepareReadAloudChapter(textChapter, pageIndex, startPos)
                    ) {
                        cancelReadAloudStart(request)
                        return@withLock
                    }
                    preparedText = true
                } else {
                    // 书源音频：会话章节身份先由统一阅读目标（ReadBook.durChapterIndex）确定，
                    // 正文 TextChapter 只在 index 与该目标相同时用于段落/LRC 准备，绝不反向决定当前章节。
                    currentChapterIndex = ReadBook.durChapterIndex
                    textChapter?.takeIf { tc ->
                        tc.chapter.index == currentChapterIndex &&
                            tc.isCompleted && tc.pageSize > 0
                    }?.let { tc ->
                        if (!prepareReadAloudChapter(tc, pageIndex, startPos)) {
                            cancelReadAloudStart(request)
                            return@withLock
                        }
                        preparedText = true
                    }
                }
                // 与 requestReadAloud 的令牌递增同在主线程，中间没有挂起点：
                // 令牌复检、写回与 play() 必须构成一个原子临界区。
                withContext(Main) {
                    if (request != readAloudStartRequest) return@withContext
                    preparedReadAloudStartRequest = request
                    if (preparedText) publishParagraphProgress()
                    publishPreparedAloudPosition()
                    if (play) play() else pageChanged = true
                }
            }
        }.onError {
            cancelReadAloudStart(request)
            AppLog.put("启动朗读出错\n${it.localizedMessage}", it, true)
        }
    }

    // SK 定制（重放上游 68c06ed3）：与令牌递增同在主线程，避免过期请求清掉新请求状态。
    private suspend fun cancelReadAloudStart(request: Long) = withContext(Main) {
        if (request != readAloudStartRequest) return@withContext
        preparedReadAloudStartRequest = -1L
        ReadAloud.cancelPositionSwitch()
    }

    private fun prepareReadAloudChapter(
        chapter: TextChapter,
        pageIndex: Int,
        startPos: Int
    ): Boolean {
        textChapter = chapter
        currentChapterIndex = chapter.chapter.index
        if (!chapter.isCompleted) {
            return false
        }
        if (chapter.pageSize <= 0) {
            stopReadAloudOnInvalidPosition("Read aloud chapter has no page")
            return false
        }
        val safePageIndex = pageIndex.coerceIn(0, chapter.pageSize - 1)
        this@BaseReadAloudService.pageIndex = safePageIndex
        val page = chapter.getPage(safePageIndex)
        if (page == null) {
            stopReadAloudOnInvalidPosition("Read aloud page is null, pageIndex=$safePageIndex")
            return false
        }
        readAloudNumber = chapter.getReadLength(safePageIndex) + startPos.coerceAtLeast(0)
        // 朗读单元只由 pageSplit 有效值决定；滚动模式锁定关闭（无页界概念）。
        pageSplit = ReadBook.pageSplitEnabled()
        contentList = chapter.getNeedReadAloud(0, pageSplit, 0)
            .split("\n")
            .filter { it.isNotEmpty() }
        nowSpeak = chapter.getParagraphNum(readAloudNumber + 1, pageSplit) - 1
        nowSpeak = if (contentList.isEmpty()) {
            0
        } else {
            nowSpeak.coerceIn(0, contentList.lastIndex)
        }
        // The reader resolves the absolute page-start position; the engine must preserve it.
        if (toLast) {
            toLast = false
            readAloudNumber = chapter.getLastParagraphPosition()
            nowSpeak = contentList.lastIndex.coerceAtLeast(0)
        }
        paragraphStartPos = resolveParagraphStartPos(chapter)
        chapterStartNumber = readAloudNumber
        AppLog.putDebug(
            "[朗读] 章节准备 ch:${chapter.chapter.index} page:$safePageIndex startPos:$startPos " +
                "number:$readAloudNumber nowSpeak:$nowSpeak offset:$paragraphStartPos " +
                "byPage:$pageSplit toLast:${chapter.getLastParagraphPosition() == readAloudNumber}"
        )
        // 进度发布移到 newReadAloud 的主线程确认块，与令牌写回同一临界区。
        return true
    }

    /**
     * [paragraphStartPos] 必须始终是 contentList[nowSpeak] 的内部偏移，绝不能是页内偏移。
     * 朗读单元只由 pageSplit 决定：按段=整段段落 getParagraphs(false)，
     * 按页=页内段落片段 getParagraphs(true)（与 getNeedReadAloud 的 split("\n") 单元一致）。
     * 两种模式共用同一公式：readAloudNumber 相对所在朗读单元起点的偏移。
     * 跨页段落的页首续读、页中起读都由此保持单元内偏移语义，不会被吞回单元开头。
     */
    private fun resolveParagraphStartPos(chapter: TextChapter): Int {
        val paragraphNum = chapter.getParagraphNum(readAloudNumber + 1, pageSplit)
        val paragraph = chapter.getParagraphs(pageSplit).getOrNull(paragraphNum - 1)
        val offset = paragraph
            ?.let { (readAloudNumber - it.chapterPosition).coerceAtLeast(0) }
            ?: 0
        AppLog.putDebug(
            "[朗读] 起点偏移 mode:${if (pageSplit) "按页" else "按段"} " +
                "number:$readAloudNumber 单元:$paragraphNum 单元首:${paragraph?.chapterPosition ?: -1} " +
                "偏移:$offset"
        )
        return offset
    }

    private fun publishPreparedAloudPosition() {
        val chapterIndex = currentChapterIndex.takeIf { it >= 0 } ?: return
        val chapterPosition = textChapter?.takeIf { it.chapter.index == chapterIndex }?.let {
            readAloudNumber
        } ?: ReadBook.durChapterPos
        ReadAloud.publishAloudPosition(ReadAloudPosition(chapterIndex, chapterPosition))
    }

    @SuppressLint("WakelockTimeout")
    open fun play() {
        acquireWakeLocks()
        isRun = true
        pause = false
        loading = false
        needResumeOnAudioFocusGain = false
        needResumeOnCallStateIdle = false
        upReadAloudNotification()
        showReadAloudFloatingWindow()
        updateReadAloudFloatingPlayState()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        postEvent(EventBus.ALOUD_STATE, Status.PLAY)
        bgmController?.onPlaybackStarted()
    }

    abstract fun playStop()

    /**
     * 引擎路由参数刷新（运行时语速/音量/音调或选角路由变更后由 ReadAloud.refreshTtsRoute 触发）。
     * 默认无动作；按引擎路由参数合成音频的服务（如 V2 脚本引擎）覆写以热更新当前段落。
     */
    open fun refreshTtsRoute() = Unit

    @CallSuper
    open fun pauseReadAloud(abandonFocus: Boolean = true) {
        releaseWakeLocks()
        pause = true
        loading = false
        if (abandonFocus) {
            abandonFocus()
        }
        upReadAloudNotification()
        updateReadAloudFloatingPlayState()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PAUSED)
        postEvent(EventBus.ALOUD_STATE, Status.PAUSE)
        bgmController?.onPlaybackPaused()
        ReadBook.uploadProgress()
        doDs()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLocks() {
        if (!useWakeLock) return
        if (!wakeLock.isHeld) {
            wakeLock.acquire()
        }
        wifiLock?.let {
            if (!it.isHeld) {
                it.acquire()
            }
        }
    }

    private fun releaseWakeLocks() {
        if (!useWakeLock) return
        if (wakeLock.isHeld) {
            wakeLock.release()
        }
        wifiLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
    }

    protected fun stopReadAloudOnInvalidPosition(
        message: String,
        refundChapter: Boolean = false,
        toast: Boolean = false
    ) {
        AppLog.putDebug(message)
        // 切章提前失败时额度已扣：必须先归还，否则会留下「还剩 N 章」却永远无声。
        if (refundChapter && timeChapter > 0) {
            timeChapter++
            postEvent(EventBus.READ_ALOUD_DS_CHAPTER, timeChapter)
            upReadAloudNotification()
        }
        AppLog.put(message, toast = toast)
        lifecycleScope.launch(Main) {
            stopSelf()
        }
    }

    @SuppressLint("WakelockTimeout")
    @CallSuper
    open fun resumeReadAloud() {
        resumeReadAloudInternal()
    }

    private fun resumeReadAloudInternal() {
        pause = false
        loading = false
        needResumeOnAudioFocusGain = false
        needResumeOnCallStateIdle = false
        upReadAloudNotification()
        showReadAloudFloatingWindow()
        updateReadAloudFloatingPlayState()
        upMediaSessionPlaybackState(PlaybackStateCompat.STATE_PLAYING)
        postEvent(EventBus.ALOUD_STATE, Status.PLAY)
        bgmController?.onPlaybackStarted()
    }

    abstract fun upSpeechRate(reset: Boolean = false)

    fun upTtsProgress(progress: Int, syncView: Boolean = false) {
        publishParagraphProgress()
        postReadAloudTextPosition(progress, syncView)
    }

    protected fun postReadAloudTextPosition(progress: Int, syncView: Boolean = false) {
        if (preparedReadAloudStartRequest != readAloudStartRequest) return
        val chapterIndex = currentChapterIndex.takeIf { it >= 0 } ?: ReadBook.durChapterIndex
        val position = ReadAloudPosition(chapterIndex, progress)
        // 引擎只发布朗读位置，绝不直写显示进度（durChapterPos）。
        // 显示是否跟随、何时翻页，全部由 UI 侧跟随规则
        // （ReadBookActivity.shouldFollowAloudAdvance）基于位置事件现算判定；
        // 用户显式传送（syncView，如拖动进度条）由观察者直接走原语B对齐。
        ReadAloud.publishAloudPosition(position, syncView)
    }

    private fun publishParagraphProgress() {
        val chapter = textChapter ?: return
        if (contentList.isEmpty() || nowSpeak !in contentList.indices) {
            return
        }
        publishReadAloudProgress(
            ReadAloudProgress(
                chapterIndex = chapter.chapter.index,
                position = nowSpeak,
                total = contentList.size,
                kind = ReadAloudProgress.Kind.PARAGRAPH,
            )
        )
        upReadAloudProgressNotification(300L)
    }

    protected open fun seekToReadAloudProgress(
        chapterIndex: Int,
        position: Int,
        syncView: Boolean = false,
    ) {
        val chapter = textChapter ?: run {
            stopReadAloudOnInvalidPosition("Read aloud seek failed: chapter is missing")
            return
        }
        if (chapter.chapter.index != chapterIndex) {
            AppLog.putDebug(
                "Ignore stale read aloud seek: requestedChapter=$chapterIndex, " +
                        "currentChapter=${chapter.chapter.index}"
            )
            publishParagraphProgress()
            return
        }
        if (position !in contentList.indices) {
            stopReadAloudOnInvalidPosition(
                "Read aloud seek paragraph is out of range: " +
                        "paragraph=$position, total=${contentList.size}"
            )
            return
        }
        val paragraphs = chapter.getParagraphs(pageSplit)
        val paragraph = paragraphs.getOrNull(position) ?: run {
            stopReadAloudOnInvalidPosition(
                "Read aloud paragraph mapping is inconsistent: " +
                        "content=${contentList.size}, layout=${paragraphs.size}, " +
                        "paragraph=$position"
            )
            return
        }
        val targetPageIndex = chapter.getPageIndexByCharIndex(paragraph.chapterPosition)
        if (targetPageIndex !in 0 until chapter.pageSize) {
            stopReadAloudOnInvalidPosition(
                "Read aloud seek page is invalid: page=$targetPageIndex, " +
                        "paragraph=$position"
            )
            return
        }

        val resumeAfterSeek = !pause
        playStop()
        nowSpeak = position
        readAloudNumber = paragraph.chapterPosition
        paragraphStartPos = 0
        pageIndex = targetPageIndex
        AppLog.putDebug(
            "Read aloud seek: chapter=$chapterIndex, paragraph=$position, " +
                    "chapterPosition=$readAloudNumber, page=$pageIndex"
        )
        upTtsProgress(readAloudNumber + 1, syncView)
        if (resumeAfterSeek) {
            play()
        }
    }

    protected open fun seekToReadAloudTextPosition(
        chapterIndex: Int,
        chapterPosition: Int
    ) {
        val chapter = textChapter ?: run {
            stopReadAloudOnInvalidPosition("Read aloud text seek failed: chapter is missing")
            return
        }
        if (chapter.chapter.index != chapterIndex) {
            AppLog.putDebug(
                "Ignore stale read aloud text seek: requestedChapter=$chapterIndex, " +
                        "currentChapter=${chapter.chapter.index}"
            )
            publishParagraphProgress()
            return
        }
        val paragraphs = chapter.getParagraphs(pageSplit)
        val position = paragraphs.indexOfFirst { chapterPosition in it.chapterIndices }
        if (position !in contentList.indices) {
            stopReadAloudOnInvalidPosition(
                "Read aloud text seek mapping is inconsistent: chapterPosition=$chapterPosition, " +
                        "paragraph=$position, content=${contentList.size}, layout=${paragraphs.size}"
            )
            return
        }
        seekToReadAloudProgress(chapterIndex, position)
    }

    protected open fun setPlaybackSpeed(speed: Float) {
        stopReadAloudOnInvalidPosition(
            "Read aloud engine does not support direct playback speed: ${this::class.java.name}"
        )
    }

    protected fun upReadAloudLoading(loading: Boolean) {
        if (!isRun || pause || BaseReadAloudService.loading == loading) {
            return
        }
        BaseReadAloudService.loading = loading
        upReadAloudNotification()
        updateReadAloudFloatingPlayState()
        postEvent(EventBus.ALOUD_STATE, if (loading) Status.LOADING else Status.PLAY)
    }

    private fun prevP() {
        if (nowSpeak > 0) {
            playStop()
            do {
                nowSpeak--
                readAloudNumber -= contentList[nowSpeak].length + 1 + paragraphStartPos
                paragraphStartPos = 0
            } while (nowSpeak > 0 && contentList[nowSpeak].matches(AppPattern.notReadAloudRegex))
            textChapter?.let {
                if (pageSplit) {
                    val paragraphs = it.getParagraphs(true)
                    // SK 定制（审查修复 M4）：contentList 与 getParagraphs 索引可能错位，
                    // paragraphs[nowSpeak] 越界会抛 IndexOutOfBoundsException，用 getOrNull 防御；
                    // 段落不存在时 getOrNull==null，null==false 不成立，安全跳过。
                    if (paragraphs.getOrNull(nowSpeak)?.isParagraphEnd == false) readAloudNumber++
                }
                // SK 定制（审查修复 M3）：补 pageIndex > 0 下界，避免 pageIndex 变 -1 导致停读。
                if (pageIndex > 0 && readAloudNumber < it.getReadLength(pageIndex)) {
                    pageIndex--
                }
            }
            upTtsProgress(readAloudNumber + 1)
            play()
        } else {
            advanceToPrevChapter(toLast = true)
        }
    }

    private fun nextP() {
        if (nowSpeak < contentList.size - 1) {
            playStop()
            readAloudNumber += contentList[nowSpeak].length.plus(1) - paragraphStartPos
            paragraphStartPos = 0
            nowSpeak++
            textChapter?.let {
                if (pageSplit) {
                    val paragraphs = it.getParagraphs(true)
                    // SK 定制（审查修复 M4）：同 prevP，getOrNull 防御越界；
                    // 段落不存在时 null==false 不成立，安全跳过。
                    if (paragraphs.getOrNull(nowSpeak)?.isParagraphEnd == false) readAloudNumber--
                }
                if (pageIndex + 1 < it.pageSize
                    && readAloudNumber >= it.getReadLength(pageIndex + 1)
                ) {
                    pageIndex++
                }
            }
            upTtsProgress(readAloudNumber + 1)
            play()
        } else {
            nextChapter()
        }
    }

    private fun setTimer(minute: Int) {
        timeMinute = minute
        // 两种定时互斥：设定分钟定时即清空章节定时，避免两个倒计时同时生效。
        clearChapterTimer()
        doDs()
    }

    /**
     * 按章节定时：引擎自然读完 [count] 章后停止（当前章算第 1 章）。count<=0 等价于关闭。
     * 与分钟定时互斥；本模式无周期任务，递减发生在 [nextChapter] 的自然推进点。
     */
    private fun setChapterTimer(count: Int) {
        timeMinute = 0
        timeChapter = count.coerceAtLeast(0)
        // doDs 收口：取消分钟倒计时 job、把滑条重置为 0（timeMinute=0）并刷新通知。
        // 通知标题在 doDs 内读取 timeChapter，因此上面必须先赋值。
        doDs()
        postEvent(EventBus.READ_ALOUD_DS_CHAPTER, timeChapter)
    }

    private fun clearChapterTimer() {
        if (timeChapter == 0) return
        timeChapter = 0
        postEvent(EventBus.READ_ALOUD_DS_CHAPTER, 0)
    }

    private fun addTimer() {
        if (timeMinute == 180) {
            timeMinute = 0
        } else {
            timeMinute += 10
            if (timeMinute > 180) timeMinute = 180
        }
        // 通知栏“+10 分钟”按钮同属分钟定时：与 setTimer 一致地清空章节定时。
        clearChapterTimer()
        doDs()
    }

    /**
     * 定时
     */
    @Synchronized
    private fun doDs() {
        postEvent(EventBus.READ_ALOUD_DS, timeMinute)
        upReadAloudNotification()
        dsJob?.cancel()
        if (timeMinute <= 0) {
            return
        }
        dsJob = lifecycleScope.launch {
            while (isActive) {
                delay(60000)
                if (!pause) {
                    if (timeMinute > 0) {
                        timeMinute--
                    }
                    if (timeMinute == 0) {
                        ReadAloud.stop(this@BaseReadAloudService)
                        postEvent(EventBus.READ_ALOUD_DS, timeMinute)
                        break
                    }
                }
                postEvent(EventBus.READ_ALOUD_DS, timeMinute)
                upReadAloudNotification()
            }
        }
    }

    /**
     * 请求音频焦点
     * @return 音频焦点
     */
    fun requestFocus(): Boolean {
        if (AppConfig.ignoreAudioFocus) {
            return true
        }
        val requestFocus = MediaHelp.requestFocus(mFocusRequest)
        if (!requestFocus) {
            pauseReadAloud(false)
            toastOnUi("未获取到音频焦点")
        }
        return requestFocus
    }

    /**
     * 放弃音频焦点
     */
    private fun abandonFocus() {
        AudioManagerCompat.abandonAudioFocusRequest(audioManager, mFocusRequest)
    }

    /**
     * 更新媒体状态
     */
    private fun upMediaSessionPlaybackState(state: Int) {
        mediaSessionCompat.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(MediaHelp.MEDIA_SESSION_ACTIONS)
                .setState(state, nowSpeak.toLong(), 1f)
                // 为系统媒体控件添加定时按钮
                .addCustomAction(
                    "ACTION_ADD_TIMER",
                    getString(R.string.set_timer),
                    R.drawable.ic_time_add_24dp
                )
                .build()
        )
    }

    /**
     * 初始化MediaSession, 注册多媒体按钮
     */
    @SuppressLint("UnspecifiedImmutableFlag")
    private fun initMediaSession() {
        mediaSessionCompat.setFlags(
            MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
        )
        mediaSessionCompat.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                // 通知栏/锁屏等传输控制直接执行；蓝牙映射只作用于真实媒体键（广播/onMediaButtonEvent）
                resumeReadAloud()
            }

            override fun onPause() {
                pauseReadAloud()
            }

            override fun onSkipToNext() {
                if (MediaButtonReceiver.handleReaderMediaKey(
                        this@BaseReadAloudService,
                        KeyEvent.KEYCODE_MEDIA_NEXT
                    )
                ) return
                nextP()
            }

            override fun onSkipToPrevious() {
                if (MediaButtonReceiver.handleReaderMediaKey(
                        this@BaseReadAloudService,
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    )
                ) return
                prevP()
            }

            override fun onStop() {
                stopSelf()
            }

            override fun onFastForward() {
                if (!MediaButtonReceiver.handleReaderMediaKey(
                        this@BaseReadAloudService,
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                    )
                ) {
                    super.onFastForward()
                }
            }

            override fun onRewind() {
                if (!MediaButtonReceiver.handleReaderMediaKey(
                        this@BaseReadAloudService,
                        KeyEvent.KEYCODE_MEDIA_REWIND
                    )
                ) {
                    super.onRewind()
                }
            }

            override fun onCustomAction(action: String, extras: Bundle?) {
                if (action == "ACTION_ADD_TIMER") addTimer()
            }

            override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                return MediaButtonReceiver.handleIntent(
                    this@BaseReadAloudService, mediaButtonEvent
                )
            }
        })
        mediaSessionCompat.setMediaButtonReceiver(
            broadcastPendingIntent<MediaButtonReceiver>(Intent.ACTION_MEDIA_BUTTON)
        )
        mediaSessionCompat.isActive = true
    }

    /**
     * 通知栏/媒体控件的状态标题。分钟与章节定时互斥，仍按顺序判定（先分钟后章节）。
     */
    private fun aloudStatusTitle(): String = when {
        loading -> getString(R.string.loading)
        pause -> getString(R.string.read_aloud_pause)
        timeMinute > 0 -> getString(R.string.read_aloud_timer, timeMinute)
        timeChapter > 0 -> getString(R.string.read_aloud_timer_chapter, timeChapter)
        else -> getString(R.string.read_aloud_t)
    }

    private fun upMediaMetadata() {
        var nTitle: String = aloudStatusTitle()
        nTitle += ": ${ReadBook.book?.name}"
        // 章节标题可能已随暂停被卸载，回退到书名，避免系统媒体通知出现字面 "null" (issue #3)
        val metadataTitle = currentReadAloudChapterTitle()?.takeIf { it.isNotBlank() }
            ?: ReadBook.book?.name?.takeIf { it.isNotBlank() }
            ?: getString(R.string.read_aloud_s)
        val metadata = MediaMetadataCompat.Builder()
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ART, cover)
            .putText(MediaMetadataCompat.METADATA_KEY_TITLE, metadataTitle)
            .putText(MediaMetadataCompat.METADATA_KEY_ARTIST, nTitle)
            .putText(
                MediaMetadataCompat.METADATA_KEY_ALBUM,
                ReadBook.book?.author?.takeIf { it.isNotBlank() } ?: ""
            )
//            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, nowSpeak.toLong())
            .build()
        mediaSessionCompat.setMetadata(metadata)
    }

    /**
     * 注册多媒体按钮监听
     */
    private fun initBroadcastReceiver() {
        val intentFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        registerReceiver(broadcastReceiver, intentFilter)
    }

    /**
     * 音频焦点变化
     */
    override fun onAudioFocusChange(focusChange: Int) {
        if (AppConfig.ignoreAudioFocus) {
            AppLog.put("忽略音频焦点处理(TTS)")
            return
        }
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (needResumeOnAudioFocusGain) {
                    AppLog.put("音频焦点获得,继续朗读")
                    resumeReadAloud()
                } else {
                    AppLog.put("音频焦点获得")
                }
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                AppLog.put("音频焦点丢失,暂停朗读")
                pauseReadAloud()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                AppLog.put("音频焦点暂时丢失并会很快再次获得,暂停朗读")
                if (!pause) {
                    needResumeOnAudioFocusGain = true
                    pauseReadAloud(false)
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // 短暂丢失焦点，这种情况是被其他应用申请了短暂的焦点希望其他声音能压低音量（或者关闭声音）凸显这个声音（比如短信提示音），
                AppLog.put("音频焦点短暂丢失,不做处理")
            }
        }
    }

    private fun upReadAloudNotification() {
        upNotificationJob = execute {
            try {
                upMediaMetadata()
                val notification = createNotification()
                notificationManager.notify(NotificationId.ReadAloudService, notification.build())
            } catch (e: Exception) {
                AppLog.put("创建朗读通知出错,${e.localizedMessage}", e, true)
            }
        }
    }

    /** 进度刷新只需重建通知卡片，不重发 MediaMetadata（避免反复向系统传封面位图）。 */
    protected fun upReadAloudProgressNotification(minIntervalMs: Long = 500L) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastProgressNotifyAt < minIntervalMs) return
        lastProgressNotifyAt = now
        upNotificationJob = execute {
            try {
                val notification = createNotification()
                notificationManager.notify(NotificationId.ReadAloudService, notification.build())
            } catch (e: Exception) {
                AppLog.put("创建朗读通知出错,${e.localizedMessage}", e, true)
            }
        }
    }

    private fun createNotification(): NotificationCompat.Builder {
        var nTitle: String = aloudStatusTitle()
        nTitle += ": ${ReadBook.book?.name}"
        var nSubtitle = currentReadAloudChapterTitle()
        if (nSubtitle.isNullOrBlank())
            nSubtitle = getString(R.string.read_aloud_s)
        ensureNotificationBitmaps()
        val contentIntent = activityPendingIntent<AudioPlayActivity>("readAloudPlayer") {
            putExtra("bookUrl", ReadBook.book?.bookUrl)
            putExtra("readAloudSession", true)
        }
        val builder = NotificationCompat
            .Builder(this, AppConst.channelIdReadAloud)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setColor(notificationCardTopColor)
            .setColorized(true)
            .setSmallIcon(R.drawable.ic_status_bar_r)
            .setSubText(getString(R.string.read_aloud))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(nTitle)
            .setContentText(nSubtitle)
            .setContentIntent(contentIntent)
            .setVibrate(null)
            .setSound(null)
            .setLights(0, 0, 0)
        builder.setCustomContentView(
            buildReadAloudRemoteViews(
                R.layout.notification_read_aloud_collapsed,
                title = nSubtitle,
                subtitle = nTitle,
                contentIntent = contentIntent,
                expanded = false,
            )
        )
        builder.setCustomBigContentView(
            buildReadAloudRemoteViews(
                R.layout.notification_read_aloud_expanded,
                title = nSubtitle,
                subtitle = nTitle,
                contentIntent = contentIntent,
                expanded = true,
            )
        )
        return builder
    }

    private fun ensureNotificationBitmaps() {
        if (notificationCardCover === cover) return
        val average = readAloudNotificationAverageColor(cover) ?: 0xFF2A2320.toInt()
        val top = readAloudNotificationCardColor(average)
        val bottom = readAloudNotificationCardBottomColor(top)
        notificationCardTopColor = top
        notificationCardBgCollapsed = readAloudNotificationCardBackground(top, bottom, 120, 16, 4f)
        notificationCardBgExpanded = readAloudNotificationCardBackground(top, bottom, 120, 46, 6f)
        notificationCoverSmall = readAloudNotificationCoverThumbnail(cover, 72, 18f)
        notificationCoverLarge = readAloudNotificationCoverThumbnail(cover, 96, 22f)
        notificationCardCover = cover
    }

    private fun buildReadAloudRemoteViews(
        layoutId: Int,
        title: String,
        subtitle: String,
        contentIntent: PendingIntent?,
        expanded: Boolean,
    ): RemoteViews {
        val views = RemoteViews(packageName, layoutId)
        views.setTextViewText(R.id.tv_notification_title, title)
        views.setTextViewText(R.id.tv_notification_subtitle, subtitle)
        views.setImageViewBitmap(
            R.id.iv_notification_bg,
            if (expanded) notificationCardBgExpanded else notificationCardBgCollapsed
        )
        views.setImageViewBitmap(
            R.id.iv_notification_cover,
            if (expanded) notificationCoverLarge else notificationCoverSmall
        )
        contentIntent?.let { views.setOnClickPendingIntent(R.id.notification_root, it) }
        val playPauseIcon = if (pause) R.drawable.ic_play_24dp else R.drawable.ic_pause_24dp
        val playPauseAction = if (pause) IntentAction.resume else IntentAction.pause
        views.setImageViewResource(R.id.iv_notification_play_pause, playPauseIcon)
        views.setContentDescription(
            R.id.iv_notification_play_pause,
            getString(if (pause) R.string.resume else R.string.pause)
        )
        aloudServicePendingIntent(playPauseAction)?.let {
            views.setOnClickPendingIntent(R.id.iv_notification_play_pause, it)
        }
        if (expanded) {
            aloudServicePendingIntent(IntentAction.prev)?.let {
                views.setOnClickPendingIntent(R.id.iv_notification_prev, it)
            }
            aloudServicePendingIntent(IntentAction.next)?.let {
                views.setOnClickPendingIntent(R.id.iv_notification_next, it)
            }
            aloudServicePendingIntent(IntentAction.addTimer)?.let {
                views.setOnClickPendingIntent(R.id.iv_notification_timer, it)
            }
        }
        bindNotificationProgress(views, expanded)
        return views
    }

    private fun currentNotificationProgress(): ReadAloudProgress? {
        val progress = readAloudProgress ?: return null
        val chapterIndex = currentChapterIndex
        if (chapterIndex >= 0 && progress.chapterIndex != chapterIndex) return null
        return progress
    }

    private fun bindNotificationProgress(views: RemoteViews, expanded: Boolean) {
        val progress = currentNotificationProgress()
        val span = readAloudNotificationProgressSpan(progress)
        if (span != null) {
            views.setProgressBar(R.id.pb_notification_progress, span.max, span.progress, false)
        } else {
            views.setProgressBar(R.id.pb_notification_progress, 1, 0, false)
        }
        if (!expanded) return
        when (progress?.kind) {
            ReadAloudProgress.Kind.PARAGRAPH -> {
                views.setTextViewText(
                    R.id.tv_notification_progress_left,
                    getString(R.string.read_aloud_paragraph_progress, progress.position + 1)
                )
                views.setTextViewText(
                    R.id.tv_notification_progress_right,
                    getString(R.string.read_aloud_notification_paragraph_total, progress.total)
                )
            }
            ReadAloudProgress.Kind.TIME -> {
                views.setTextViewText(
                    R.id.tv_notification_progress_left,
                    progress.position.toDurationTime()
                )
                views.setTextViewText(
                    R.id.tv_notification_progress_right,
                    progress.total.toDurationTime()
                )
            }
            null -> {
                if (sessionChapterCanStartWithoutText) {
                    val pending = getString(R.string.read_aloud_time_pending)
                    views.setTextViewText(R.id.tv_notification_progress_left, pending)
                    views.setTextViewText(R.id.tv_notification_progress_right, pending)
                } else {
                    views.setTextViewText(
                        R.id.tv_notification_progress_left,
                        getString(R.string.read_aloud_paragraph_pending)
                    )
                    views.setTextViewText(
                        R.id.tv_notification_progress_right,
                        getString(R.string.read_aloud_notification_paragraph_total_pending)
                    )
                }
            }
        }
    }

    /**
     * 更新通知
     */
    override fun startForegroundNotification() {
        execute {
            try {
                upMediaMetadata()
                val notification = createNotification()
                startForeground(NotificationId.ReadAloudService, notification.build())
            } catch (e: Exception) {
                AppLog.put("创建朗读通知出错,${e.localizedMessage}", e, true)
                //创建通知出错不结束服务就会崩溃,服务必须绑定通知
                stopSelf()
            }
        }
    }

    abstract fun aloudServicePendingIntent(actionStr: String): PendingIntent?

    /**
     * 上一章。syncView=true 表示用户显式传送（对话框/通知栏/线控/媒体控件）：
     * 跳章后显示视角同步到目标章，等效自动触发“回原进度”。
     */
    open fun prevChapter(syncView: Boolean = false) {
        resumeReadAloudInternal()
        advanceToPrevChapter(toLast = false, syncView = syncView)
    }

    /**
     * 下一章。syncView 语义同 [prevChapter]；引擎读到章尾自动推进时不带 syncView，
     * 视角是否跟随由 [advanceToNextChapter] 内的派生判定决定。
     */
    open fun nextChapter(syncView: Boolean = false) {
        ReadBook.upReadTime()
        // 按章节定时：只有引擎自然读完（syncView=false）且本章真的推出过音频才消耗一章；
        // 用户显式跳章（对话框/通知栏/线控，syncView=true）不消耗；
        // 空章或朗读列表为空的换章同样不消耗，否则用户会白掉一章额度。
        val consumesChapter = decideChapterConsumption(syncView, timeChapter, chapterAdvancedAloud())
        if (!syncView && timeChapter > 0 && !consumesChapter) {
            AppLog.putDebug("[朗读] 本章无音频推进，不消耗章节定时额度（剩余 $timeChapter 章）")
        }
        if (consumesChapter) {
            timeChapter--
            // 立刻把本章起点推到当前位置：同一章被连续判两次时不会重复扣额度。
            chapterStartNumber = readAloudNumber
            onChapterConsumed()
            postEvent(EventBus.READ_ALOUD_DS_CHAPTER, timeChapter)
            upReadAloudNotification()
            if (timeChapter == 0) {
                // 目标章已读完：停在章尾，不进入下一章。
                AppLog.putDebug("[朗读] 按章节定时结束，停止朗读")
                ReadAloud.stop(this)
                return
            }
        }
        AppLog.putDebug("${currentReadAloudChapterTitle()} 朗读结束跳转下一章并朗读")
        resumeReadAloudInternal()
        val advanced = advanceToNextChapter(syncView)
        if (!advanced && consumesChapter) {
            // 跨章推进失败：归还刚消耗的额度，并把停止原因显式暴露出来，不留下「还剩 N 章」却永远无声。
            timeChapter++
            postEvent(EventBus.READ_ALOUD_DS_CHAPTER, timeChapter)
            upReadAloudNotification()
            AppLog.put("[朗读] 跨章推进失败，已归还本章定时额度（剩余 $timeChapter 章）", toast = true)
        }
    }

    /**
     * 本章是否真的推进过朗读。空章、朗读列表为空、合成失败时 [readAloudNumber]
     * 仍停在章首（[chapterStartNumber]），这种「没出声就换章」不计入章节定时。
     * 书源音频没有段落游标，由子类改成按播放进度判定。
     */
    protected open fun chapterAdvancedAloud(): Boolean = readAloudNumber > chapterStartNumber

    /**
     * 额度已结算的收口：子类若用自己的一套起点（如书源音频的播放进度）必须在这里复位，
     * 否则同一章被连续判两次时会重复扣一章。默认无状态可清。
     */
    protected open fun onChapterConsumed() = Unit

    /**
     * 统一推进到上一章。
     * 视角跟随是派生判定，不是存储状态：用户显式传送（syncView），
     * 或显示章仍等于朗读章（一直在跟随），显示章节一起切；
     * 显示章在别处（用户翻走了）→ 只切朗读，显示不动。
     * 书源音频（sessionChapterCanStartWithoutText）：以 BookChapter.index 立即推进，
     * 不等待正文 TextChapter；上一章正文已预加载完成时，moveToPrevChapter 的正文链路
     * 会经 curPageChanged 接管启动（附带段落进度）；预加载未完成时音频立即以
     * 统一阅读目标（ReadBook.durChapterIndex）推进并播放。TTS / HTTP TTS 保持正文前置逻辑。
     */
    private fun advanceToPrevChapter(toLast: Boolean, syncView: Boolean = false) {
        this.toLast = toLast
        val followDisplay = syncView || ReadBook.durChapterIndex == currentChapterIndex
        if (!followDisplay) {
            switchReadAloudChapterKeepingViewByOffset(-1, toLast)
        } else if (sessionChapterCanStartWithoutText) {
            val prevTextReady = ReadBook.prevTextChapter?.isCompleted == true
            if (!ReadBook.moveToPrevChapter(true, toLast = toLast, fromReadAloud = true)) {
                return
            }
            if (!prevTextReady) {
                currentChapterIndex = ReadBook.durChapterIndex
                nowSpeak = 0
                play()
            }
        } else {
            ReadBook.moveToPrevChapter(true, toLast = toLast, fromReadAloud = true)
        }
    }

    /**
     * 统一推进到下一章，语义同 [advanceToPrevChapter]。
     * @return 是否真的切到了下一章；false 表示已就地停止（调用方需据此归还定时额度）。
     */
    private fun advanceToNextChapter(syncView: Boolean = false): Boolean {
        val followDisplay = syncView || ReadBook.durChapterIndex == currentChapterIndex
        if (!followDisplay) {
            switchReadAloudChapterKeepingViewByOffset(1, toLast = false)
        } else if (sessionChapterCanStartWithoutText) {
            val nextTextReady = ReadBook.nextTextChapter?.isCompleted == true
            if (!ReadBook.moveToNextChapter(true, fromReadAloud = true)) {
                stopReadAloudOnInvalidPosition("Read aloud can not move to next chapter")
                return false
            }
            if (!nextTextReady) {
                currentChapterIndex = ReadBook.durChapterIndex
                nowSpeak = 0
                play()
            }
        } else {
            if (!ReadBook.moveToNextChapter(true, fromReadAloud = true)) {
                stopReadAloudOnInvalidPosition("Read aloud can not move to next chapter")
                return false
            }
        }
        return true
    }

    private fun currentReadAloudChapterTitle(): String? {
        return textChapter?.title ?: ReadBook.curTextChapter?.title
    }

    private fun switchReadAloudChapterKeepingViewByOffset(offset: Int, toLast: Boolean) {
        val sourceIndex = currentChapterIndex.takeIf { it >= 0 } ?: run {
            stopReadAloudOnInvalidPosition("Detached read aloud chapter is missing")
            return
        }
        switchReadAloudChapterKeepingView(sourceIndex + offset, toLast)
    }

    /**
     * 视角在别的章时只切朗读章节，显示不动（视角保持用户当前页）。
     */
    private fun switchReadAloudChapterKeepingView(targetIndex: Int, toLast: Boolean) {
        if (targetIndex !in 0 until ReadBook.simulatedChapterSize) {
            this.toLast = false
            stopReadAloudOnInvalidPosition(
                "Read aloud detach switch target out of range, index=$targetIndex"
            )
            return
        }
        AppLog.putDebug(
            "[朗读] 视角保持切章 ${currentChapterIndex}→$targetIndex toLast:$toLast " +
                "显示章:${ReadBook.durChapterIndex}"
        )
        playStop()
        upReadAloudLoading(true)
        if (sessionChapterCanStartWithoutText) {
            // 书源音频：切章只认 BookChapter.index，不依赖正文 TextChapter，
            // 直接以目标章节建立会话身份并播放；段落进度随之复位，避免旧章节映射串位。
            currentChapterIndex = targetIndex
            this@BaseReadAloudService.toLast = toLast
            nowSpeak = 0
            lifecycleScope.launch(Main) {
                play()
            }
            return
        }
        execute(executeContext = IO) {
            val chapter = ReadBook.loadTextChapterForReadAloud(targetIndex, lifecycleScope)
                ?: run {
                    stopReadAloudOnInvalidPosition("Read aloud chapter not found, index=$targetIndex")
                    return@execute
                }
            this@BaseReadAloudService.toLast = toLast
            val startPageIndex = if (toLast) chapter.lastIndex else 0
            if (!prepareReadAloudChapter(chapter, startPageIndex, 0)) {
                // 静默 return 会让服务活着、额度已扣、却永远没有声音；必须暴露原因。
                stopReadAloudOnInvalidPosition(
                    "Read aloud chapter not prepared, index=$targetIndex",
                    refundChapter = true,
                    toast = true
                )
                return@execute
            }
            upTtsProgress(readAloudNumber + 1)
            launch(Main) {
                play()
            }
        }.onError {
            AppLog.put("切换朗读章节出错\n${it.localizedMessage}", it, true)
            stopReadAloudOnInvalidPosition("Switch read aloud chapter failed, index=$targetIndex")
        }
    }

    private fun initPhoneStateListener() {
        val needRegister = AppConfig.pauseReadAloudWhilePhoneCalls
        if (needRegister && registeredPhoneStateListener) {
            return
        }
        if (needRegister) {
            registerPhoneStateListener(phoneStateListener)
        } else {
            unregisterPhoneStateListener(phoneStateListener)
        }
    }

    private fun unregisterPhoneStateListener(l: PhoneStateListener) {
        if (registeredPhoneStateListener) {
            withReadPhoneStatePermission {
                telephonyManager.listen(l, PhoneStateListener.LISTEN_NONE)
                registeredPhoneStateListener = false
            }
        }
    }

    private fun registerPhoneStateListener(l: PhoneStateListener) {
        withReadPhoneStatePermission {
            telephonyManager.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
            registeredPhoneStateListener = true
        }
    }

    private fun withReadPhoneStatePermission(block: () -> Unit) {
        try {
            block.invoke()
        } catch (_: SecurityException) {
            PermissionsCompat.Builder()
                .addPermissions(Permissions.READ_PHONE_STATE)
                .rationale(R.string.read_aloud_read_phone_state_permission_rationale)
                .onGranted {
                    try {
                        block.invoke()
                    } catch (_: SecurityException) {
                        LogUtils.d(TAG, "Grant read phone state permission fail.")
                    }
                }
                .request()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    inner class ReadAloudPhoneStateListener : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            super.onCallStateChanged(state, phoneNumber)
            when (state) {
                TelephonyManager.CALL_STATE_IDLE -> {
                    if (needResumeOnCallStateIdle) {
                        AppLog.put("来电结束,继续朗读")
                        resumeReadAloud()
                    } else {
                        AppLog.put("来电结束")
                    }
                }

                TelephonyManager.CALL_STATE_RINGING -> {
                    if (!pause) {
                        AppLog.put("来电响铃,暂停朗读")
                        needResumeOnCallStateIdle = true
                        pauseReadAloud()
                    } else {
                        AppLog.put("来电响铃")
                    }
                }

                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    AppLog.put("来电接听,不做处理")
                }
            }
        }
    }

}
