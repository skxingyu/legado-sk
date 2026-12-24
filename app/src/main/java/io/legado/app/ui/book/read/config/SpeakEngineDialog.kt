package io.legado.app.ui.book.read.config

import android.content.Context
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import androidx.appcompat.widget.Toolbar
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.HttpTTS
import io.legado.app.databinding.DialogRecyclerViewBinding
import io.legado.app.databinding.ItemHttpTtsBinding
import io.legado.app.help.IntentHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.decompressed
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.help.tts.TtsEngineImportConflictAction
import io.legado.app.help.tts.TtsEngineImportConflictException
import io.legado.app.help.tts.TtsEngineSetting
import io.legado.app.help.tts.TtsEngineStore
import io.legado.app.help.tts.TtsEngineType
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.applyUiBodyTypefaceDeep
import io.legado.app.lib.theme.primaryColor
import io.legado.app.lib.theme.uiTypeface
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.help.book.isAudio
import io.legado.app.plugin.ReadAloudEngines
import io.legado.app.plugin.ReadAloudEnginePlugin
import io.legado.app.ui.association.ImportHttpTtsDialog
import io.legado.app.ui.config.TtsEngineManageActivity
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.login.SourceLoginActivity
import io.legado.app.ui.widget.text.BevelLabelView
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.applyUiMenuStyle
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.gone
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.setLayout
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * tts引擎管理
 */
class SpeakEngineDialog() : BaseDialogFragment(R.layout.dialog_recycler_view),
    Toolbar.OnMenuItemClickListener, VoicePickerDialog.Callback {

    private val binding by viewBinding(DialogRecyclerViewBinding::bind)
    private val viewModel: SpeakEngineViewModel by viewModels()
    private val adapter by lazy { Adapter(requireContext()) }
    private var ttsEngine: String? = ReadAloud.ttsEngine
    private val sysTtsViews = arrayListOf<RadioButton>()

    /** 插件引擎行（行视图, 插件）：语音包等运行依赖变化后由 [refreshPluginRows] 重算显示状态。 */
    private val pluginRows = arrayListOf<Pair<RadioButton, ReadAloudEnginePlugin>>()
    private val scriptEngineRows = arrayListOf<ScriptEngineRow>()
    private val scriptEngineIds = hashSetOf<String>()
    private var pickingVoicePlugin: ReadAloudEnginePlugin? = null
    private val callBack: CallBack? get() = parentFragment as? CallBack
    private val importDocResult = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            importLocalTtsFile(uri)
        }
    }

    private data class ScriptEngineRow(
        val engineId: String,
        val radioButton: RadioButton,
        val badge: BevelLabelView
    )

    override fun onStart() {
        super.onStart()
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, 0.9f)
    }

    override fun onResume() {
        super.onResume()
        // 覆盖"长按进入管理页导入语音包后返回"的场景：按最新就绪状态重算插件行
        refreshPluginRows()
        refreshScriptEngineRows()
    }

    /**
     * 插件引擎行状态刷新：语音包导入状态变化后重新计算可选性显示——
     * 未就绪置灰、标签附原因、不勾选；就绪后恢复可选。
     */
    private fun refreshPluginRows() {
        pluginRows.forEach { (row, plugin) ->
            val unavailable = plugin.unavailableReason
            row.text = if (unavailable != null) {
                "${plugin.engineLabel}（$unavailable）"
            } else {
                plugin.engineLabel
            }
            row.isChecked = unavailable == null && ttsEngine == plugin.engineId
            row.alpha = if (unavailable == null) 1f else 0.45f
        }
    }

    override fun onVoicePicked(voiceId: String) {
        pickingVoicePlugin?.savePickedVoice(voiceId)
        pickingVoicePlugin = null
    }

    private fun refreshScriptEngineRows() {
        if (scriptEngineRows.isEmpty()) return
        // 一次快照即可：engines() 会整体解析配置并逐引擎查库，不能按行重复调用。
        val engines = TtsEngineStore.engines().associateBy { it.id }
        scriptEngineRows.forEach { row ->
            bindScriptEngineRow(
                row,
                engines[row.engineId]?.takeIf { it.type == TtsEngineType.SCRIPT }
            )
        }
    }

    private fun bindScriptEngineRow(row: ScriptEngineRow, engine: TtsEngineSetting?) {
        row.radioButton.visible(engine != null)
        row.badge.visible(engine != null)
        if (engine == null) return
        row.radioButton.text = engine.name
        row.radioButton.isChecked = engine.enabled &&
                ttsEngine == TtsEngineStore.scriptEngineSelection(engine.id)
        row.radioButton.alpha = if (engine.enabled) 1f else 0.45f
        row.badge.alpha = row.radioButton.alpha
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        initView()
        initMenu()
        initData()
    }

    private fun initView() = binding.run {
        root.applyUiBodyTypefaceDeep(requireContext().uiTypeface())
        toolBar.setBackgroundColor(primaryColor)
        toolBar.setTitle(R.string.speak_engine)
        recyclerView.setEdgeEffectColor(primaryColor)
        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        recyclerView.adapter = adapter
        if (ReadBook.book?.isAudio == true) {
            adapter.addHeaderView {
                ItemHttpTtsBinding.inflate(layoutInflater, recyclerView, false).apply {
                    root.applyUiBodyTypefaceDeep(requireContext().uiTypeface())
                    sysTtsViews.add(cbName)
                    ivEdit.gone()
                    ivMenuDelete.gone()
                    showBadge(tvBadge, "SYS")
                    cbName.setText(R.string.source_audio_engine)
                    cbName.tag = ReadAloud.SOURCE_AUDIO_ENGINE_ID
                    cbName.isChecked = ttsEngine == ReadAloud.SOURCE_AUDIO_ENGINE_ID
                    cbName.setOnClickListener {
                        upTts(ReadAloud.SOURCE_AUDIO_ENGINE_ID)
                    }
                }
            }
        }
        // 内置引擎插件（如百度的"本地百度 TTS"）：由各构建的插件注册表提供，
        // 开源构建注册表为空，此处不渲染任何行。
        // 状态规则：运行依赖未就绪（如未导入语音包）时不可选——置灰、标签附原因、
        // 点击拦截提示；长按仍进入插件管理页（这是语音包导入的唯一入口）。
        ReadAloudEngines.all.forEach { plugin ->
            adapter.addHeaderView {
                ItemHttpTtsBinding.inflate(layoutInflater, recyclerView, false).apply {
                    root.applyUiBodyTypefaceDeep(requireContext().uiTypeface())
                    sysTtsViews.add(cbName)
                    pluginRows.add(cbName to plugin)
                    ivEdit.gone()
                    ivMenuDelete.gone()
                    showBadge(tvBadge, "SYS")
                    cbName.tag = plugin.engineId
                    val unavailable = plugin.unavailableReason
                    cbName.text = if (unavailable != null) {
                        "${plugin.engineLabel}（$unavailable）"
                    } else {
                        plugin.engineLabel
                    }
                    cbName.isChecked = unavailable == null && ttsEngine == plugin.engineId
                    cbName.alpha = if (unavailable == null) 1f else 0.45f
                    cbName.setOnClickListener {
                        val reason = plugin.unavailableReason
                        if (reason == null) {
                            upTts(plugin.engineId)
                        } else {
                            toastOnUi("${plugin.engineLabel}：$reason")
                        }
                    }
                    cbName.setOnLongClickListener {
                        val manageActivity = plugin.manageActivityClass
                        if (manageActivity != null) {
                            startActivity(android.content.Intent(requireContext(), manageActivity))
                            return@setOnLongClickListener true
                        }
                        val directory = plugin.voicePickerDirectory
                            ?: return@setOnLongClickListener false
                        val reason = plugin.unavailableReason
                        if (reason != null) {
                            toastOnUi("${plugin.engineLabel}：$reason")
                            return@setOnLongClickListener true
                        }
                        val options = directory.listVoices().map { voice ->
                            VoicePickerDialog.VoiceOption(voice.id, voice.name.ifBlank { voice.id })
                        }
                        if (options.isEmpty()) {
                            toastOnUi("${plugin.engineLabel}：没有可选音色")
                            return@setOnLongClickListener true
                        }
                        pickingVoicePlugin = plugin
                        VoicePickerDialog.show(
                            childFragmentManager,
                            plugin.engineId,
                            plugin.engineLabel,
                            options
                        )
                        true
                    }
                }
            }
        }
        adapter.addHeaderView {
            ItemHttpTtsBinding.inflate(layoutInflater, recyclerView, false).apply {
                root.applyUiBodyTypefaceDeep(requireContext().uiTypeface())
                sysTtsViews.add(cbName)
                ivEdit.gone()
                ivMenuDelete.gone()
                showBadge(tvBadge, "SYS")
                cbName.text = "系统默认"
                cbName.tag = ""
                cbName.isChecked = ttsEngine == null || ttsEngine!!.isJsonObject()
                        && GSON.fromJsonObject<SelectItem<String>>(ttsEngine)
                    .getOrNull()?.value.isNullOrEmpty()
                cbName.setOnClickListener {
                    upTts(GSON.toJson(SelectItem("系统默认", "")))
                }
                // 长按"系统默认"直接跳到系统 TTS 设置界面（与朗读设置里的"系统TTS设置"一致）
                cbName.setOnLongClickListener {
                    IntentHelp.openTTSSetting()
                    true
                }
            }
        }
        viewModel.sysEngines.forEach { engine ->
            adapter.addHeaderView {
                ItemHttpTtsBinding.inflate(layoutInflater, recyclerView, false).apply {
                    root.applyUiBodyTypefaceDeep(requireContext().uiTypeface())
                    sysTtsViews.add(cbName)
                    ivEdit.gone()
                    ivMenuDelete.gone()
                    showBadge(tvBadge, "SYS")
                    cbName.text = engine.label
                    cbName.tag = engine.name
                    cbName.isChecked = GSON.fromJsonObject<SelectItem<String>>(ttsEngine)
                        .getOrNull()?.value == cbName.tag
                    cbName.setOnClickListener {
                        upTts(GSON.toJson(SelectItem(engine.label, engine.name)))
                    }
                }
            }
        }
        TtsEngineStore.engines()
            .filter { it.type == TtsEngineType.SCRIPT && it.script.isNotBlank() }
            .forEach { addScriptEngineRow(it) }
        tvFooterLeft.setText(R.string.book)
        tvFooterLeft.typeface = requireContext().uiTypeface()
        tvFooterLeft.visible()
        tvFooterLeft.setOnClickListener {
            ReadBook.book?.setTtsEngine(ttsEngine)
            callBack?.upSpeakEngineSummary()
            ReadAloud.upReadAloudClass()
            dismissAllowingStateLoss()
        }
        tvOk.setText(R.string.general)
        tvOk.typeface = requireContext().uiTypeface()
        tvOk.visible()
        tvOk.setOnClickListener {
            if (ttsEngine == ReadAloud.SOURCE_AUDIO_ENGINE_ID) {
                toastOnUi("书源音频只能应用到当前有声书")
                return@setOnClickListener
            }
            ReadBook.book?.setTtsEngine(null)
            AppConfig.ttsEngine = ttsEngine
            callBack?.upSpeakEngineSummary()
            ReadAloud.upReadAloudClass()
            dismissAllowingStateLoss()
        }
        tvCancel.visible()
        tvCancel.typeface = requireContext().uiTypeface()
        tvCancel.setOnClickListener {
            dismissAllowingStateLoss()
        }
        updateGeneralActionState()
    }

    private fun initMenu() = binding.run {
        toolBar.inflateMenu(R.menu.speak_engine)
        toolBar.menu.applyUiMenuStyle(requireContext())
        toolBar.setOnMenuItemClickListener(this@SpeakEngineDialog)
    }

    private fun initData() {
        lifecycleScope.launch {
            appDb.httpTTSDao.flowAll().catch {
                AppLog.put("朗读引擎界面获取数据失败\n${it.localizedMessage}", it)
            }.flowOn(IO).conflate().collect {
                adapter.setItems(it)
            }
        }
    }

    /**
     * 脚本行放在 HTTP 源实际列表之后，避免再以独立管理页制造第二个选择面。
     * footer 的构建回调只捕获 id，始终从存储读取最新快照，避免导入覆盖后的旧对象复活。
     */
    private fun addScriptEngineRow(engine: TtsEngineSetting) {
        val engineId = engine.id
        if (!scriptEngineIds.add(engineId)) return
        adapter.addFooterView {
            ItemHttpTtsBinding.inflate(layoutInflater, binding.recyclerView, false).apply {
                root.applyUiBodyTypefaceDeep(requireContext().uiTypeface())
                sysTtsViews.add(cbName)
                showBadge(tvBadge, "V2")
                ivEdit.gone()
                ivMenuDelete.gone()
                cbName.tag = TtsEngineStore.scriptEngineSelection(engineId)
                val row = ScriptEngineRow(engineId, cbName, tvBadge)
                scriptEngineRows += row
                // footer 行是懒构建的，这里复用创建时的快照，不再逐行回读存储
                bindScriptEngineRow(row, engine)
                cbName.setOnClickListener {
                    val engine = TtsEngineStore.scriptEngineById(engineId)
                        ?: return@setOnClickListener
                    if (engine.enabled) {
                        upTts(TtsEngineStore.scriptEngineSelection(engine.id))
                    } else {
                        toastOnUi("${engine.name}：${getString(R.string.tts_engine_v2_state_disabled)}")
                    }
                }
                cbName.setOnLongClickListener {
                    val engine = TtsEngineStore.scriptEngineById(engineId)
                        ?: return@setOnLongClickListener false
                    startActivity(TtsEngineManageActivity.intent(requireContext(), engine.id))
                    true
                }
            }
        }
    }

    private fun importLocalTtsFile(uri: android.net.Uri) {
        lifecycleScope.launch {
            val source = withContext(IO) {
                runCatching {
                    requireContext().contentResolver.openInputStream(uri)
                        ?.bufferedReader()
                        ?.use { it.readText() }
                }.getOrNull()
            }
            if (source.isNullOrBlank()) {
                toastOnUi(R.string.tts_engine_v2_import_empty)
                return@launch
            }
            if (TtsEngineStore.isScriptEngineImport(source)) {
                importScriptEngineText(source, TtsEngineImportConflictAction.ASK)
            } else {
                // HTTP 源不经过脚本解析或重序列化，保留既有社区格式及选择流程。
                showDialogFragment(ImportHttpTtsDialog(uri.toString()))
            }
        }
    }

    private fun importScriptEngineText(
        text: String,
        action: TtsEngineImportConflictAction
    ) {
        lifecycleScope.launch(IO) {
            runCatching {
                TtsEngineStore.importEngineText(text, action).getOrThrow()
            }.onSuccess { imported ->
                withContext(Main) {
                    imported.forEach { addScriptEngineRow(it) }
                    refreshScriptEngineRows()
                    toastOnUi(getString(R.string.tts_engine_v2_import_success, imported.size))
                }
            }.onFailure { error ->
                if (error is TtsEngineImportConflictException) {
                    val names = error.conflicts.joinToString("\n") {
                        "${it.importedName}（已有：${it.existingName}）"
                    }
                    withContext(Main) {
                        alert(
                            title = getString(R.string.tts_engine_v2_import_conflict_title),
                            message = getString(R.string.tts_engine_v2_import_conflict_msg, names)
                        ) {
                            positiveButton(R.string.tts_engine_v2_import_overwrite) {
                                importScriptEngineText(text, TtsEngineImportConflictAction.OVERWRITE)
                            }
                            negativeButton(R.string.tts_engine_v2_import_keep_both) {
                                importScriptEngineText(text, TtsEngineImportConflictAction.KEEP_BOTH)
                            }
                        }
                    }
                } else {
                    AppLog.put("导入脚本朗读引擎失败\n${error.localizedMessage}", error)
                    withContext(Main) { toastOnUi(error.localizedMessage) }
                }
            }
        }
    }

    private fun showBadge(badge: BevelLabelView, label: String) {
        //恢复原版斜角飘带样式：accent 红底白字，由 BevelLabelView 默认取色，不随主题漂移
        badge.setText(label)
        badge.visible()
    }

    override fun onMenuItemClick(item: MenuItem?): Boolean {
        when (item?.itemId) {
            R.id.menu_clear -> clearCache()
            R.id.menu_add -> showDialogFragment<HttpTtsEditDialog>()
            R.id.menu_default -> viewModel.importDefault()
            R.id.menu_import_local -> importDocResult.launch {
                mode = HandleFileContract.FILE
                allowExtensions = arrayOf("txt", "json", "js")
            }
            R.id.menu_import_net -> importNetTtsAlert()
        }
        return true
    }

    /** 网络导入：弹窗输入引擎 JSON 网址，拉取后按内容分流（脚本引擎 / HTTP 引擎）。 */
    private fun importNetTtsAlert() {
        alert(R.string.advanced_title_input_url) {
            val input = EditText(requireContext()).apply {
                hint = "https://..."
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            customView { input }
            okButton {
                val url = input.text?.toString().orEmpty().trim()
                if (url.isNotEmpty()) importNetTts(url)
            }
            cancelButton()
        }
    }

    private fun importNetTts(url: String) {
        lifecycleScope.launch {
            runCatching {
                withContext(IO) {
                    okHttpClient.newCallResponseBody {
                        if (url.endsWith("#requestWithoutUA")) {
                            url(url.substringBeforeLast("#requestWithoutUA"))
                            header(AppConst.UA_NAME, "null")
                        } else {
                            url(url)
                        }
                    }.decompressed().text()
                }
            }.onSuccess { source ->
                when {
                    source.isNullOrBlank() -> toastOnUi(R.string.tts_engine_v2_import_empty)
                    TtsEngineStore.isScriptEngineImport(source) ->
                        importScriptEngineText(source, TtsEngineImportConflictAction.ASK)
                    else ->
                        // HTTP 源不经过脚本解析或重序列化，保留既有社区格式及选择流程。
                        showDialogFragment(ImportHttpTtsDialog(source))
                }
            }.onFailure { error ->
                AppLog.put("网络导入朗读引擎失败：$url\n${error.localizedMessage}", error)
                toastOnUi(
                    getString(R.string.advanced_title_import_net_failed, error.localizedMessage.orEmpty())
                )
            }
        }
    }

    fun clearCache() {
        execute {
            ReadAloud.upReadAloudClass()
            val ttsFolderPath = "${requireContext().cacheDir.absolutePath}${File.separator}httpTTS${File.separator}"
            FileUtils.listDirsAndFiles(ttsFolderPath)?.forEach {
                FileUtils.delete(it.absolutePath)
            }
            toastOnUi(R.string.clear_cache_success)
        }
    }

    private fun upTts(tts: String) {
        ttsEngine = tts
        // 这三种判定与行无关，逐行重复会让每次点选都把整张引擎表重建十几遍。
        val pluginSelected = ReadAloudEngines.byId(tts) != null
        val scriptSelected = TtsEngineStore.scriptEngineForSelection(tts) != null
        val systemSelectValue = if (pluginSelected || scriptSelected) null else {
            GSON.fromJsonObject<SelectItem<String>>(tts).getOrNull()?.value
        }
        sysTtsViews.forEach {
            val isChecked = when {
                tts == ReadAloud.SOURCE_AUDIO_ENGINE_ID -> it.tag == ReadAloud.SOURCE_AUDIO_ENGINE_ID
                pluginSelected -> it.tag == tts
                scriptSelected -> it.tag == tts
                else -> systemSelectValue == it.tag
            }
            it.isChecked = isChecked
        }
        adapter.notifyItemRangeChanged(adapter.getHeaderCount(), adapter.itemCount)
        updateGeneralActionState()
    }

    private fun updateGeneralActionState() {
        val enabled = ttsEngine != ReadAloud.SOURCE_AUDIO_ENGINE_ID
        binding.tvOk.isEnabled = enabled
        binding.tvOk.alpha = if (enabled) 1f else 0.45f
    }

    inner class Adapter(context: Context) :
        RecyclerAdapter<HttpTTS, ItemHttpTtsBinding>(context) {

        override fun getViewBinding(parent: ViewGroup): ItemHttpTtsBinding {
            return ItemHttpTtsBinding.inflate(inflater, parent, false)
        }

        override fun convert(
            holder: ItemViewHolder,
            binding: ItemHttpTtsBinding,
            item: HttpTTS,
            payloads: MutableList<Any>
        ) {
            binding.apply {
                cbName.text = item.name
                cbName.typeface = context.uiTypeface()
                val isChecked = item.id.toString() == ttsEngine
                cbName.isChecked = isChecked
                showBadge(tvBadge, "HTTP")
            }
        }

        override fun registerListener(holder: ItemViewHolder, binding: ItemHttpTtsBinding) {
            binding.run {
                cbName.setOnClickListener {
                    getItemByLayoutPosition(holder.layoutPosition)?.let { httpTTS ->
                        val id = httpTTS.id.toString()
                        upTts(id)
                        if (!httpTTS.loginUrl.isNullOrBlank()
                            && httpTTS.getLoginInfo().isNullOrBlank()
                        ) {
                            startActivity<SourceLoginActivity> {
                                putExtra("type", "httpTts")
                                putExtra("key", id)
                            }
                        }
                    }
                }
                cbName.setOnLongClickListener {
                    getItemByLayoutPosition(holder.layoutPosition)?.let { httpTTS ->
                        if (!httpTTS.loginUrl.isNullOrBlank()) {
                            val id = httpTTS.id.toString()
                            startActivity<SourceLoginActivity> {
                                putExtra("type", "httpTts")
                                putExtra("key", id)
                            }
                            return@setOnLongClickListener true
                        }
                    }
                    false
                }
                ivEdit.setOnClickListener {
                    val id = getItemByLayoutPosition(holder.layoutPosition)!!.id
                    showDialogFragment(HttpTtsEditDialog(id))
                }
                ivMenuDelete.setOnClickListener {
                    getItemByLayoutPosition(holder.layoutPosition)?.let { httpTTS ->
                        alert(R.string.draw) {
                            setMessage(getString(R.string.sure_del) + "\n" + httpTTS.name)
                            noButton()
                            yesButton {
                                appDb.httpTTSDao.delete(httpTTS)
                            }
                        }
                    }
                }
            }
        }

    }

    interface CallBack {
        fun upSpeakEngineSummary()
    }

}
