package io.legado.app.ui.book.read.config

import android.content.SharedPreferences
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import io.legado.app.R
import io.legado.app.base.BasePrefDialogFragment
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.help.IntentHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.lib.dialogs.selector
import io.legado.app.lib.prefs.SwitchPreference
import io.legado.app.lib.prefs.fragment.PreferenceFragment
import io.legado.app.lib.theme.UiStyleHelper
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.service.BaseReadAloudService
import io.legado.app.utils.GSON
import io.legado.app.utils.StringUtils
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.dpToPx
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.postEvent
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.showDialogFragment
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReadAloudConfigDialog : BasePrefDialogFragment() {
    private val readAloudPreferTag = "readAloudPreferTag"

    override fun onStart() {
        super.onStart()
        dialog?.window?.run {
            val bg = requireContext().backgroundColor
            UiStyleHelper.applyZeroBorderSheetWindow(this, bg, dimAmount = 0.24f)
            val attr = attributes
            attr.gravity = Gravity.BOTTOM
            attributes = attr
            if (!AppConfig.isEInkMode) {
                setWindowAnimations(R.style.AppleSheetWindowAnimation)
            }
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, 420.dpToPx())
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val sheetBg = ctx.backgroundColor
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = if (AppConfig.isEInkMode) {
                android.graphics.drawable.ColorDrawable(sheetBg)
            } else {
                UiStyleHelper.createTopRoundedSheetDrawable(sheetBg, 24f)
            }
            val handleBar = UiStyleHelper.createDraggableHandleBar(
                ctx,
                sheetBg,
                this,
                windowProvider = { dialog?.window },
                onDismiss = { dismissAllowingStateLoss() }
            )
            addView(
                handleBar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    28.dpToPx()
                )
            )
            val contentContainer = LinearLayout(ctx).apply {
                id = R.id.tag1
                orientation = LinearLayout.VERTICAL
            }
            addView(
                contentContainer,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        var preferenceFragment = childFragmentManager.findFragmentByTag(readAloudPreferTag)
        if (preferenceFragment == null) preferenceFragment = ReadAloudPreferenceFragment()
        childFragmentManager.beginTransaction()
            .replace(R.id.tag1, preferenceFragment, readAloudPreferTag)
            .commit()
    }

    class ReadAloudPreferenceFragment : PreferenceFragment(),
        SpeakEngineDialog.CallBack,
        SharedPreferences.OnSharedPreferenceChangeListener {

        private val bookReadAloudUseRubyKey = "bookReadAloudUseRuby"

        private suspend fun resolveSpeakEngineSummary(): String {
            val defaultSummary = getString(R.string.system_tts)
            val ttsEngine = ReadAloud.ttsEngine ?: return defaultSummary
            if (StringUtils.isNumeric(ttsEngine)) {
                val id = ttsEngine.toLongOrNull() ?: return defaultSummary
                return withContext(IO) {
                    appDb.httpTTSDao.getName(id)
                } ?: defaultSummary
            }
            return GSON.fromJsonObject<SelectItem<String>>(ttsEngine).getOrNull()?.title
                ?: defaultSummary
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            addPreferencesFromResource(R.xml.pref_config_aloud)
            setupBookRubyPreference()
            upSpeakEngineSummary()
            findPreference<SwitchPreference>(PreferKey.pauseReadAloudWhilePhoneCalls)?.let {
                it.isEnabled = AppConfig.ignoreAudioFocus
            }
        }

        private fun resolveGlobalRubyModeLabel(): String {
            return if (AppConfig.readAloudUseRuby) "优先使用注音" else "始终朗读原文"
        }

        private fun resolveBookRubySummary(): String {
            return when (ReadBook.book?.getReadAloudUseRubyOverride()) {
                null -> "跟随全局（当前：${resolveGlobalRubyModeLabel()}）"
                true -> "优先使用注音"
                false -> "始终朗读原文"
            }
        }

        private fun setupBookRubyPreference() {
            if (ReadBook.book == null) return
            val globalRubyPref = findPreference<SwitchPreference>(PreferKey.readAloudUseRuby) ?: return
            val category = globalRubyPref.parent ?: return
            if (findPreference<Preference>(bookReadAloudUseRubyKey) != null) {
                upBookRubySummary()
                return
            }
            val targetIndex = (0 until category.preferenceCount).firstOrNull {
                category.getPreference(it).key == PreferKey.readAloudUseRuby
            } ?: return
            for (i in 0 until category.preferenceCount) {
                category.getPreference(i).order = if (i <= targetIndex) i else i + 1
            }
            val bookRubyPref = object : Preference(requireContext()) {
                init {
                    layoutResource = R.layout.view_preference
                }

                override fun onBindViewHolder(holder: PreferenceViewHolder) {
                    super.onBindViewHolder(holder)
                    io.legado.app.lib.prefs.Preference.bindView<View>(
                        context, holder, icon, title, summary
                    )
                }
            }.apply {
                key = bookReadAloudUseRubyKey
                title = "本书朗读注音"
                summary = resolveBookRubySummary()
                isPersistent = false
                isIconSpaceReserved = false
                order = targetIndex + 1
            }
            category.addPreference(bookRubyPref)
        }

        private fun upBookRubySummary() {
            findPreference<Preference>(bookReadAloudUseRubyKey)?.summary = resolveBookRubySummary()
        }

        private fun showBookRubySelector() {
            val book = ReadBook.book ?: return
            val items = listOf(
                "跟随全局（当前：${resolveGlobalRubyModeLabel()}）",
                "优先使用注音",
                "始终朗读原文"
            )
            requireContext().selector("本书朗读注音", items) { _, index ->
                val choice: Boolean? = when (index) {
                    0 -> null
                    1 -> true
                    else -> false
                }
                if (book.getReadAloudUseRubyOverride() == choice) {
                    upBookRubySummary()
                    return@selector
                }
                book.setReadAloudUseRuby(choice)
                upBookRubySummary()
                lifecycleScope.launch {
                    withContext(IO + NonCancellable) {
                        appDb.bookDao.update(book)
                    }
                }
                ReadBook.loadContent(false)
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            listView.setEdgeEffectColor(primaryColor)
            listView.clipToPadding = false
            listView.applyNavigationBarPadding(withInitialPadding = true)
        }

        override fun onResume() {
            super.onResume()
            preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
        }

        override fun onPause() {
            preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
            super.onPause()
        }

        override fun onPreferenceTreeClick(preference: Preference): Boolean {
            when (preference.key) {
                bookReadAloudUseRubyKey -> {
                    showBookRubySelector()
                    return true
                }
                PreferKey.ttsEngine -> showDialogFragment(SpeakEngineDialog())
                "sysTtsConfig" -> IntentHelp.openTTSSetting()
            }
            return super.onPreferenceTreeClick(preference)
        }

        override fun onSharedPreferenceChanged(
            sharedPreferences: SharedPreferences?,
            key: String?
        ) {
            when (key) {
                PreferKey.readAloudByPage, PreferKey.streamReadAloudAudio -> {
                    if (BaseReadAloudService.isRun) {
                        postEvent(EventBus.MEDIA_BUTTON, false)
                    }
                }

                PreferKey.readAloudUseRuby -> {
                    upBookRubySummary()
                    if (ReadBook.book != null && ReadBook.book?.getReadAloudUseRubyOverride() == null) {
                        ReadBook.loadContent(false)
                    }
                }

                PreferKey.ignoreAudioFocus -> {
                    findPreference<SwitchPreference>(PreferKey.pauseReadAloudWhilePhoneCalls)?.let {
                        it.isEnabled = AppConfig.ignoreAudioFocus
                    }
                }
            }
        }

        private fun upPreferenceSummary(preference: Preference?, value: String) {
            when (preference) {
                is ListPreference -> {
                    val index = preference.findIndexOfValue(value)
                    preference.summary = if (index >= 0) preference.entries[index] else null
                }

                else -> {
                    preference?.summary = value
                }
            }
        }

        override fun upSpeakEngineSummary() {
            (parentFragment?.parentFragment as? SpeakEngineDialog.CallBack)?.upSpeakEngineSummary()
            lifecycleScope.launch {
                val summary = resolveSpeakEngineSummary()
                if (!isAdded) return@launch
                upPreferenceSummary(
                    findPreference(PreferKey.ttsEngine),
                    summary
                )
            }
        }
    }
}