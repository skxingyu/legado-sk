package io.legado.app.ui.book.read.config

import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.FragmentManager
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.databinding.DialogVoicePickerBinding
import io.legado.app.help.tts.TtsVoicePreviewers
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.utils.dpToPx
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.setLayout
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.parcelize.Parcelize

/**
 * 音色选择：带搜索与逐行试听。
 *
 * 朗读设置与 AI 选角共用这一个入口——两处用的是同一份引擎发音人目录，操作也只有
 * 「选中 / 试听」两种；各写一套只会让搜索或试听在其中一处缺失。
 * 试听由引擎通过 [TtsVoicePreviewers] 提供，没有实现时明确提示，不静默失效。
 */
class VoicePickerDialog : BaseDialogFragment(R.layout.dialog_voice_picker) {

    interface Callback {
        fun onVoicePicked(voiceId: String)
    }

    @Parcelize
    data class VoiceOption(
        val id: String,
        val label: String,
    ) : Parcelable

    private val binding by viewBinding(DialogVoicePickerBinding::bind)
    private val callback: Callback?
        get() = parentFragment as? Callback ?: requireActivity() as? Callback

    private var engineId: String = ""
    private var voices: ArrayList<VoiceOption> = arrayListOf()

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        arguments?.let {
            engineId = it.getString(ARG_ENGINE_ID).orEmpty()
            binding.tvTitle.text = it.getString(ARG_TITLE).orEmpty()
            @Suppress("DEPRECATION")
            voices = it.getParcelableArrayList(ARG_VOICES) ?: arrayListOf()
        }
        val adapter = VoiceAdapter(requireContext(), voices)
        binding.lvVoices.adapter = adapter
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.filter(s?.toString().orEmpty())
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    override fun onStart() {
        super.onStart()
        setLayout(0.86f, 0.8f)
    }

    private fun pick(voice: VoiceOption) {
        callback?.onVoicePicked(voice.id)
        dismiss()
    }

    private fun preview(voice: VoiceOption) {
        val previewer = TtsVoicePreviewers.active
        if (previewer == null ||
            !previewer.preview(engineId, voice.id, getString(R.string.tts_voice_preview_text))
        ) {
            toastOnUi(R.string.tts_voice_preview_unsupported)
        }
    }

    private inner class VoiceAdapter(
        context: Context,
        private val source: List<VoiceOption>
    ) : ArrayAdapter<VoiceOption>(context, 0, ArrayList(source)) {

        fun filter(query: String) {
            val keyword = query.trim().lowercase()
            setNotifyOnChange(false)
            clear()
            addAll(
                if (keyword.isEmpty()) source
                else source.filter { it.label.lowercase().contains(keyword) }
            )
            notifyDataSetChanged()
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val context = parent.context
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(20.dpToPx(), 0, 12.dpToPx(), 0)
                minimumHeight = 52.dpToPx()
            }
            val voice = getItem(position) ?: return row
            // 行本身负责选中：ListView 的 itemClick 会被行内「试听」按钮吃掉
            row.setOnClickListener { pick(voice) }
            row.addView(
                TextView(context).apply {
                    text = voice.label
                    setTextColor(context.primaryTextColor)
                    textSize = 15f
                    maxLines = 2
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(
                Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                    text = context.getString(R.string.tts_voice_preview)
                    setTextColor(context.accentColor)
                    textSize = 13f
                    minWidth = 0
                    minimumWidth = 0
                    setOnClickListener { preview(voice) }
                }
            )
            return row
        }
    }

    companion object {
        private const val ARG_ENGINE_ID = "engineId"
        private const val ARG_TITLE = "title"
        private const val ARG_VOICES = "voices"

        fun show(
            fragmentManager: FragmentManager,
            engineId: String,
            title: String,
            voices: List<VoiceOption>,
        ) {
            VoicePickerDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_ENGINE_ID, engineId)
                    putString(ARG_TITLE, title)
                    putParcelableArrayList(ARG_VOICES, ArrayList(voices))
                }
            }.show(fragmentManager, "voicePicker")
        }
    }
}
