package io.legado.app.ui.book.toc.rule

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.databinding.DialogTocRegexBinding
import io.legado.app.databinding.ItemTocRegexBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.UiStyleHelper
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.lib.theme.getPrimaryTextColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.model.localBook.TextFile
import io.legado.app.model.localBook.TocPreviewResult
import io.legado.app.ui.association.ImportTxtTocRuleDialog
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.qrcode.QrCodeResult
import io.legado.app.ui.widget.recycler.ItemTouchCallback
import io.legado.app.ui.widget.recycler.VerticalDivider
import io.legado.app.utils.ACache
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.applyTint
import io.legado.app.utils.dpToPx
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.launch
import io.legado.app.utils.setLayout
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.showHelp
import io.legado.app.utils.splitNotBlank
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * txt目录规则
 */
class TxtTocRuleDialog() : BaseDialogFragment(R.layout.dialog_toc_regex),
    Toolbar.OnMenuItemClickListener,
    TxtTocRuleEditDialog.Callback {

    @JvmOverloads
    constructor(tocRegex: String?, bookUrl: String? = null) : this() {
        arguments = Bundle().apply {
            putString("tocRegex", tocRegex)
            if (!bookUrl.isNullOrBlank()) {
                putString("bookUrl", bookUrl)
            }
        }
    }

    private val importTocRuleKey = "tocRuleUrl"
    private val previewMaxSamples = 5
    private val viewModel: TxtTocRuleViewModel by viewModels()
    private val binding by viewBinding(DialogTocRegexBinding::bind)
    private val adapter by lazy { TocRegexAdapter(requireContext()) }
    var selectedName: String? = null
    private var durRegex: String? = null
    private var bookUrl: String? = null
    private var previewBook: Book? = null
    private var previewBookLoaded = false
    private var previewJob: Job? = null
    private var lastPreviewRegex: String? = null
    private var hasTriggeredInitialPreview = false
    private var tvPreviewSummary: TextView? = null
    private var previewSampleViews: List<TextView> = emptyList()
    private val qrCodeResult = registerForActivityResult(QrCodeResult()) {
        it ?: return@registerForActivityResult
        showDialogFragment(ImportTxtTocRuleDialog(it))
    }
    private val importDoc = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            showDialogFragment(ImportTxtTocRuleDialog(uri.toString()))
        }
    }

    override fun onStart() {
        super.onStart()
        setLayout(0.9f, 0.8f)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.toolBar.setBackgroundColor(primaryColor)
        durRegex = arguments?.getString("tocRegex")
        bookUrl = arguments?.getString("bookUrl")
        binding.toolBar.setTitle(R.string.txt_toc_rule)
        binding.toolBar.inflateMenu(R.menu.txt_toc_rule)
        binding.toolBar.menu.applyTint(requireContext())
        binding.toolBar.setOnMenuItemClickListener(this)
        initView()
        initData()
    }

    override fun onDestroyView() {
        previewJob?.cancel()
        previewJob = null
        tvPreviewSummary = null
        previewSampleViews = emptyList()
        hasTriggeredInitialPreview = false
        lastPreviewRegex = null
        super.onDestroyView()
    }

    private fun initView() = binding.run {
        if (!bookUrl.isNullOrBlank()) {
            setupPreviewBanner()
        }
        recyclerView.addItemDecoration(VerticalDivider(requireContext()))
        recyclerView.adapter = adapter
        val itemTouchCallback = ItemTouchCallback(adapter)
        itemTouchCallback.isCanDrag = true
        ItemTouchHelper(itemTouchCallback).attachToRecyclerView(recyclerView)
        tvCancel.setOnClickListener {
            dismissAllowingStateLoss()
        }
        tvOk.setOnClickListener {
            adapter.getItems().forEach { tocRule ->
                if (selectedName == tocRule.name) {
                    val callBack = activity as? CallBack
                    callBack?.onTocRegexDialogResult(tocRule.rule)
                    dismissAllowingStateLoss()
                    return@setOnClickListener
                }
            }
        }
    }

    private fun previewPrimaryTextColor(): Int {
        if (AppConfig.isEInkMode) return Color.BLACK
        val surfaceColor = UiStyleHelper.tonalSurfaceColor(backgroundColor)
        return requireContext().getPrimaryTextColor(ColorUtils.isColorLight(surfaceColor))
    }

    private fun previewSecondaryTextColor(): Int {
        if (AppConfig.isEInkMode) return Color.BLACK
        return ColorUtils.withAlpha(previewPrimaryTextColor(), 0.72f)
    }

    private fun setupPreviewBanner() {
        val ctx = requireContext()
        val surfaceColor = UiStyleHelper.tonalSurfaceColor(backgroundColor)
        val banner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = UiStyleHelper.createRoundedCardDrawable(
                fillColor = surfaceColor,
                radiusDp = 12f,
                withStroke = true
            )
            val padH = 12.dpToPx()
            val padV = 8.dpToPx()
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(12.dpToPx(), 8.dpToPx(), 12.dpToPx(), 4.dpToPx())
            }
        }

        val summaryView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(previewPrimaryTextColor())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            text = "预览：正在分析前512KB样章..."
        }
        banner.addView(
            summaryView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val secondaryColor = previewSecondaryTextColor()
        val sampleViews = List(previewMaxSamples) { index ->
            TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(secondaryColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = if (index == 0) 4.dpToPx() else 2.dpToPx()
                }
                banner.addView(this, lp)
            }
        }

        tvPreviewSummary = summaryView
        previewSampleViews = sampleViews
        binding.root.addView(banner, 1)
    }

    private fun triggerPreview(ruleRegex: String?, ruleName: String? = null) {
        val url = bookUrl?.takeIf { it.isNotBlank() } ?: return
        val summaryView = tvPreviewSummary ?: return
        previewJob?.cancel()
        lastPreviewRegex = ruleRegex
        val labelPrefix = ruleName?.takeIf { it.isNotBlank() }?.let { "预览「$it」：" } ?: "预览："
        summaryView.setTextColor(previewPrimaryTextColor())
        summaryView.text = "${labelPrefix}正在分析前512KB..."
        previewSampleViews.forEach { it.visibility = View.GONE }

        val cachedBook = previewBook
        val alreadyLoaded = previewBookLoaded
        previewJob = viewLifecycleOwner.lifecycleScope.launch {
            val (loadedBook, result) = runInterruptible(IO) {
                val book = if (alreadyLoaded) {
                    cachedBook
                } else {
                    appDb.bookDao.getBook(url)
                }
                val preview = if (book == null) {
                    TocPreviewResult(0, emptyList(), false, "未找到本地书籍")
                } else {
                    TextFile.previewChapters(book, ruleRegex, maxSamples = previewMaxSamples)
                }
                book to preview
            }
            if (!previewBookLoaded) {
                previewBook = loadedBook
                previewBookLoaded = true
            }
            renderPreviewResult(result, labelPrefix)
        }
    }

    private fun renderPreviewResult(result: TocPreviewResult, labelPrefix: String) {
        val summaryView = tvPreviewSummary ?: return
        if (!result.errorMsg.isNullOrBlank()) {
            val errorColor = when {
                AppConfig.isEInkMode -> previewPrimaryTextColor()
                ColorUtils.isColorLight(backgroundColor) -> Color.parseColor("#C62828")
                else -> Color.parseColor("#EF9A9A")
            }
            summaryView.setTextColor(errorColor)
            summaryView.text = "${labelPrefix}${result.errorMsg}"
            previewSampleViews.forEach { it.visibility = View.GONE }
            return
        }
        summaryView.setTextColor(previewPrimaryTextColor())
        summaryView.text = when {
            result.sampleChapterCount <= 0 -> "${labelPrefix}前512KB 未命中章节（将按字数拆分）"
            result.isFullFile -> "${labelPrefix}前512KB 命中 ${result.sampleChapterCount} 章（全书）"
            else -> "${labelPrefix}前512KB 命中 ${result.sampleChapterCount} 章+"
        }
        previewSampleViews.forEachIndexed { index, tv ->
            val title = result.sampleTitles.getOrNull(index)
            if (title.isNullOrBlank()) {
                tv.visibility = View.GONE
            } else {
                tv.text = "• $title"
                tv.visibility = View.VISIBLE
            }
        }
    }

    private fun initData() {
        viewLifecycleOwner.lifecycleScope.launch {
            appDb.txtTocRuleDao.observeAll().catch {
                AppLog.put("TXT目录规则对话框获取数据失败\n${it.localizedMessage}", it)
            }.flowOn(IO).conflate().collect { tocRules ->
                initSelectedName(tocRules)
                adapter.setItems(tocRules, adapter.diffItemCallBack)
                if (!bookUrl.isNullOrBlank()) {
                    val selectedRule = tocRules.firstOrNull { it.name == selectedName }
                    if (!hasTriggeredInitialPreview) {
                        hasTriggeredInitialPreview = true
                        triggerPreview(selectedRule?.rule ?: durRegex, selectedRule?.name)
                    } else if (selectedRule != null && selectedRule.rule != lastPreviewRegex) {
                        triggerPreview(selectedRule.rule, selectedRule.name)
                    }
                }
            }
        }
    }

    private fun initSelectedName(tocRules: List<TxtTocRule>) {
        if (selectedName == null && durRegex != null) {
            tocRules.forEach {
                if (durRegex == it.rule) {
                    selectedName = it.name
                    return@forEach
                }
            }
            if (selectedName == null) {
                selectedName = ""
            }
        }
    }

    override fun onMenuItemClick(item: MenuItem?): Boolean {
        when (item?.itemId) {
            R.id.menu_add -> showDialogFragment(TxtTocRuleEditDialog())
            R.id.menu_import_local -> importDoc.launch {
                mode = HandleFileContract.FILE
                allowExtensions = arrayOf("txt", "json")
            }

            R.id.menu_import_onLine -> showImportDialog()
            R.id.menu_import_qr -> qrCodeResult.launch()
            R.id.menu_import_default -> viewModel.importDefault()
            R.id.menu_help -> showHelp("txtTocRuleHelp")
        }
        return false
    }

    override fun saveTxtTocRule(txtTocRule: TxtTocRule) {
        viewModel.save(txtTocRule)
    }

    @SuppressLint("InflateParams")
    private fun showImportDialog() {
        val aCache = ACache.get(cacheDir = false)
        val defaultUrl = "https://gitee.com/fisher52/YueDuJson/raw/master/myTxtChapterRule.json"
        val cacheUrls: MutableList<String> = aCache
            .getAsString(importTocRuleKey)
            ?.splitNotBlank(",")
            ?.toMutableList()
            ?: mutableListOf()
        if (!cacheUrls.contains(defaultUrl)) {
            cacheUrls.add(0, defaultUrl)
        }
        requireContext().alert(titleResource = R.string.import_on_line) {
            val alertBinding = DialogEditTextBinding.inflate(layoutInflater).apply {
                editView.hint = "url"
                editView.setFilterValues(cacheUrls)
                editView.delCallBack = {
                    cacheUrls.remove(it)
                    aCache.put(importTocRuleKey, cacheUrls.joinToString(","))
                }
            }
            customView { alertBinding.root }
            okButton {
                val text = alertBinding.editView.text?.toString()
                text?.let {
                    if (it.isAbsUrl() && !cacheUrls.contains(it)) {
                        cacheUrls.add(0, it)
                        aCache.put(importTocRuleKey, cacheUrls.joinToString(","))
                    }
                    showDialogFragment(ImportTxtTocRuleDialog(it))
                }
            }
            cancelButton()
        }
    }

    inner class TocRegexAdapter(context: Context) :
        RecyclerAdapter<TxtTocRule, ItemTocRegexBinding>(context),
        ItemTouchCallback.Callback {

        val diffItemCallBack = object : DiffUtil.ItemCallback<TxtTocRule>() {

            override fun areItemsTheSame(oldItem: TxtTocRule, newItem: TxtTocRule): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: TxtTocRule, newItem: TxtTocRule): Boolean {
                if (oldItem.name != newItem.name) {
                    return false
                }
                if (oldItem.rule != newItem.rule) {
                    return false
                }
                if (oldItem.enable != newItem.enable) {
                    return false
                }
                if (oldItem.example != newItem.example) {
                    return false
                }
                return true
            }

            override fun getChangePayload(oldItem: TxtTocRule, newItem: TxtTocRule): Any? {
                val payload = Bundle()
                if (oldItem.name != newItem.name) {
                    payload.putBoolean("upName", true)
                }
                if (oldItem.enable != newItem.enable) {
                    payload.putBoolean("enabled", newItem.enable)
                }
                if (oldItem.example != newItem.example) {
                    payload.putBoolean("upExample", true)
                }
                if (payload.isEmpty) {
                    return null
                }
                return payload
            }
        }

        override fun getViewBinding(parent: ViewGroup): ItemTocRegexBinding {
            return ItemTocRegexBinding.inflate(inflater, parent, false)
        }

        override fun convert(
            holder: ItemViewHolder,
            binding: ItemTocRegexBinding,
            item: TxtTocRule,
            payloads: MutableList<Any>
        ) {
            binding.apply {
                if (payloads.isEmpty()) {
                    root.setBackgroundColor(context.backgroundColor)
                    rbRegexName.text = item.name
                    titleExample.text = item.example
                    rbRegexName.isChecked = item.name == selectedName
                    swtEnabled.isChecked = item.enable
                } else {
                    for (i in payloads.indices) {
                        val bundle = payloads[i] as Bundle
                        bundle.keySet().forEach {
                            when (it) {
                                "upName" -> rbRegexName.text = item.name
                                "upExample" -> titleExample.text = item.example
                                "enabled" -> swtEnabled.isChecked = item.enable
                                "upSelect" -> rbRegexName.isChecked = item.name == selectedName
                            }
                        }
                    }
                }
            }
        }

        override fun registerListener(holder: ItemViewHolder, binding: ItemTocRegexBinding) {
            binding.apply {
                root.setOnClickListener {
                    getItem(holder.layoutPosition)?.let { rule ->
                        if (selectedName != rule.name) {
                            selectedName = rule.name
                            updateItems(0, itemCount - 1, bundleOf("upSelect" to null))
                        }
                        triggerPreview(rule.rule, rule.name)
                    }
                }
                rbRegexName.setOnUserCheckedChangeListener { isChecked ->
                    if (isChecked) {
                        getItem(holder.layoutPosition)?.let { rule ->
                            selectedName = rule.name
                            updateItems(0, itemCount - 1, bundleOf("upSelect" to null))
                            triggerPreview(rule.rule, rule.name)
                        }
                    }
                }
                swtEnabled.setOnUserCheckedChangeListener { isChecked ->
                    getItem(holder.layoutPosition)?.let {
                        it.enable = isChecked
                        viewModel.update(it)
                    }
                }
                ivEdit.setOnClickListener {
                    showDialogFragment(TxtTocRuleEditDialog(getItem(holder.layoutPosition)?.id))
                }
                ivDelete.setOnClickListener {
                    getItem(holder.layoutPosition)?.let { item ->
                        alert(R.string.draw) {
                            setMessage(getString(R.string.sure_del) + "\n" + item.name)
                            noButton()
                            yesButton {
                                viewModel.del(item)
                            }
                        }
                    }
                }
            }
        }

        private var isMoved = false

        override fun swap(srcPosition: Int, targetPosition: Int): Boolean {
            swapItem(srcPosition, targetPosition)
            isMoved = true
            return super.swap(srcPosition, targetPosition)
        }

        override fun onClearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.onClearView(recyclerView, viewHolder)
            if (isMoved) {
                for ((index, item) in getItems().withIndex()) {
                    item.serialNumber = index + 1
                }
                viewModel.update(*getItems().toTypedArray())
            }
            isMoved = false
        }
    }

    interface CallBack {
        fun onTocRegexDialogResult(tocRegex: String) {}
    }

}