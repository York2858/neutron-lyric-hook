package io.github.neutronlyrichook

import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal class LibraryChoicePopup(
    private val host: FrameLayout,
    private val assets: HalcyonModuleAssets,
    heading: String,
    onDismiss: () -> Unit
) {
    private val context = host.context
    private fun dp(value: Int) = HalcyonModalStyle.dp(context, value)
    private fun dpF(value: Float) = HalcyonModalStyle.dpF(context, value)

    private val title = TextView(context).apply {
        text = heading
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        typeface = assets.sfSemibold
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setTextColor(PopupColors.PRIMARY)
        setPadding(dp(20), dp(18), dp(20), dp(12))
    }

    private val rows = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), dp(6), dp(8), dp(6))
    }

    private val scroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val hostH = host.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
            val maxHeight = minOf(dp(380), (hostH * 0.54f).toInt()).coerceAtLeast(dp(100))
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                maxHeight
            } else {
                minOf(MeasureSpec.getSize(heightMeasureSpec), maxHeight)
            }
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(rows, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private var footerRow: LinearLayout? = null
    private var rowCount = 0

    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = HalcyonModalStyle.cardBackground(context)
        elevation = dpF(16f)
        addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(HalcyonModalStyle.hairlineDivider(context))
        addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private val overlay = HalcyonModalOverlay(
        host = host,
        card = panel,
        maxPortraitDp = 348,
        maxLandscapeDp = 404,
        onDismiss = onDismiss
    )

    val isShowing: Boolean get() = overlay.isShowing

    fun addSources(sources: List<LibraryScanSource>, action: String, onSelected: (List<LibraryScanSource>) -> Unit) {
        for (source in sources) {
            val path = source.roots.firstOrNull()?.path.orEmpty()
            val details = if (source.roots.size > 1) "$path（共 ${source.roots.size} 个目录）" else path
            addRow(source.label, details, showChevron = true) { onSelected(listOf(source)) }
        }
        if (sources.size > 1) {
            addRow(
                label = "${action}以上音乐源",
                detail = "共 ${sources.size} 个音乐源",
                accent = true,
                showChevron = true
            ) { onSelected(sources) }
        }
        addFooterAction("取消", ModalButtonStyle.SUBTLE) {}
    }

    fun addMessage(value: String): TextView = TextView(context).apply {
        text = value
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        setTextColor(PopupColors.SECONDARY)
        setLineSpacing(dpF(3.5f), 1f)
        setPadding(dp(12), dp(6), dp(12), dp(8))
        rows.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    fun addBpmRange(initial: BpmFilter?, onApply: (BpmFilter?) -> Unit) {
        val hint = addMessage("输入相同数值可精确匹配。")
        val inputs = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(10))
        }
        rows.addView(inputs, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        fun field(label: String, value: Int?, action: Int): EditText =
            HalcyonModalStyle.createInput(
                context = context,
                assets = assets,
                hint = label,
                initial = value?.toString().orEmpty(),
                inputType = InputType.TYPE_CLASS_NUMBER,
                imeOptions = action
            ).apply {
                contentDescription = label
                fontFeatureSettings = "tnum"
                setSelectAllOnFocus(true)
            }

        val low = field("最低 BPM", initial?.min, EditorInfo.IME_ACTION_NEXT)
        val high = field("最高 BPM", initial?.max, EditorInfo.IME_ACTION_DONE)
        val dash = TextView(context).apply {
            text = "—"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(PopupColors.TERTIARY)
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
        }
        inputs.addView(low, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        inputs.addView(dash, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        inputs.addView(high, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        fun submit() {
            val min = low.text.toString().toIntOrNull()
            val max = high.text.toString().toIntOrNull()
            when {
                min == null || min !in 1..65535 -> {
                    hint.text = "最低 BPM 请输入 1 到 65535 的整数"
                    hint.setTextColor(PopupColors.STATUS_WARNING)
                    low.requestFocus()
                }
                max == null || max !in min..65535 -> {
                    hint.text = "最高 BPM 请输入 $min 到 65535 的整数"
                    hint.setTextColor(PopupColors.STATUS_WARNING)
                    high.requestFocus()
                }
                else -> {
                    dismiss()
                    onApply(BpmFilter(min, max))
                }
            }
        }

        high.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else { submit(); true }
        }

        if (initial != null) {
            addFooterAction("清除筛选", ModalButtonStyle.DANGER, alignStart = true) { onApply(null) }
        }
        addFooterAction("取消", ModalButtonStyle.SUBTLE) {}
        addFooterAction("筛选", ModalButtonStyle.PRIMARY, autoDismiss = false) { submit() }
    }

    fun addRow(
        label: String,
        detail: String = "",
        autoDismiss: Boolean = true,
        accent: Boolean = false,
        danger: Boolean = false,
        selected: Boolean = false,
        showChevron: Boolean = false,
        onClick: () -> Unit
    ) {
        if (label == "取消" && detail.isBlank() && autoDismiss && !accent && !danger && !selected) {
            addFooterAction(label, ModalButtonStyle.SUBTLE, autoDismiss = true, onClick = onClick)
            return
        }
        if (rowCount > 0) {
            rows.addView(HalcyonModalStyle.hairlineDivider(context, horizontalMarginDp = 12).apply {
                (layoutParams as LinearLayout.LayoutParams).apply {
                    topMargin = dp(2)
                    bottomMargin = dp(2)
                }
            })
        }
        val row = HalcyonModalStyle.createChoiceRow(
            context = context,
            assets = assets,
            label = label,
            detail = detail,
            selected = selected,
            accent = accent,
            danger = danger,
            showChevron = showChevron
        ) {
            if (autoDismiss) dismiss()
            onClick()
        }
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (accent || selected) {
                topMargin = dp(3)
                bottomMargin = dp(3)
            }
        }
        rows.addView(row, lp)
        rowCount++
    }

    fun addFooterAction(
        label: String,
        style: ModalButtonStyle = ModalButtonStyle.SUBTLE,
        alignStart: Boolean = false,
        autoDismiss: Boolean = true,
        onClick: () -> Unit
    ): TextView {
        val footer = ensureFooter()
        val button = HalcyonModalStyle.createButton(context, assets, label, style) {
            if (autoDismiss) dismiss()
            onClick()
        }
        if (alignStart) {
            footer.addView(button, 0, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            if (footer.childCount == 1 || footer.getChildAt(1).tag != "modal_spacer") {
                footer.addView(
                    View(context).apply { tag = "modal_spacer" },
                    1,
                    LinearLayout.LayoutParams(0, 1, 1f)
                )
            }
        } else {
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (footer.childCount > 0 && footer.getChildAt(footer.childCount - 1).tag != "modal_spacer") {
                    marginStart = dp(6)
                }
            }
            footer.addView(button, lp)
        }
        return button
    }

    private fun ensureFooter(): LinearLayout {
        footerRow?.let { return it }
        panel.addView(HalcyonModalStyle.hairlineDivider(context))
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        footerRow = row
        panel.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return row
    }

    fun show() = overlay.show()

    fun dismiss(animate: Boolean = true) = overlay.dismiss(animate)
}
