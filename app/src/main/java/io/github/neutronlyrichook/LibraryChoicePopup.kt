package io.github.neutronlyrichook

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal class LibraryChoicePopup(
    private val host: View,
    private val assets: HalcyonModuleAssets,
    heading: String,
    onDismiss: () -> Unit
) {
    private val context = host.context
    private val density = host.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()

    private val surface = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, null).apply {
        cornerRadius = dp(16).toFloat()
    }
    private val title = TextView(context).apply {
        text = heading
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        typeface = assets.sfSemibold
        textSize = 16f
        setPadding(dp(16), dp(14), dp(16), dp(8))
    }
    private val rows = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val scroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxHeight = minOf(dp(360), host.height / 2).coerceAtLeast(dp(80))
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                maxHeight
            } else {
                minOf(MeasureSpec.getSize(heightMeasureSpec), maxHeight)
            }
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }.apply {
        addView(rows)
    }
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, dp(6))
        addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val popup = PopupWindow(panel, dp(296), WRAP_CONTENT, true).apply {
        setBackgroundDrawable(surface)
        elevation = dp(10).toFloat()
        isOutsideTouchable = true
        inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        setOnDismissListener(onDismiss)
    }
    private val rowViews = ArrayList<Pair<TextView, TextView>>()
    private var currentPalette: HalcyonPalette? = null

    private val fields = ArrayList<EditText>()
    private var message: TextView? = null

    fun addSources(sources: List<LibraryScanSource>, action: String, onSelected: (List<LibraryScanSource>) -> Unit) {
        for (source in sources) {
            val path = source.roots.firstOrNull()?.path.orEmpty()
            val details = if (source.roots.size > 1) "$path（共 ${source.roots.size} 个目录）" else path
            addRow(source.label, details) { onSelected(listOf(source)) }
        }
        if (sources.size > 1) {
            addRow("${action}以上音乐源", "${sources.size} 个音乐源") { onSelected(sources) }
        }
    }

    fun addMessage(value: String): TextView = TextView(context).apply {
        text = value
        typeface = assets.sfRegular
        textSize = 14f
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(dp(16), dp(2), dp(16), dp(8))
        message = this
        rows.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    fun addBpmRange(initial: BpmFilter?, onApply: (BpmFilter?) -> Unit) {
        popup.inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
        popup.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        val hint = addMessage("输入相同数值可精确匹配。")
        val inputs = LinearLayout(context).apply {
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        rows.addView(inputs)
        fun field(label: String, value: Int?, action: Int) = EditText(context).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            imeOptions = action
            this.hint = label
            contentDescription = label
            setText(value?.toString().orEmpty())
            setSelectAllOnFocus(true)
            typeface = assets.sfRegular
            textSize = 14.5f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            fields.add(this)
            inputs.addView(this, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            })
        }
        val low = field("最低 BPM", initial?.min, EditorInfo.IME_ACTION_NEXT)
        val high = field("最高 BPM", initial?.max, EditorInfo.IME_ACTION_DONE)
        fun submit() {
            val min = low.text.toString().toIntOrNull()
            val max = high.text.toString().toIntOrNull()
            when {
                min == null || min !in 1..65535 -> {
                    hint.text = "最低 BPM 请输入 1 到 65535 的整数"
                    low.requestFocus()
                }
                max == null || max !in min..65535 -> {
                    hint.text = "最高 BPM 请输入 $min 到 65535 的整数"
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
        addRow("筛选", autoDismiss = false) { submit() }
        if (initial != null) addRow("清除筛选") { onApply(null) }
        addRow("取消") {}
    }

    fun addRow(label: String, detail: String = "", autoDismiss: Boolean = true, onClick: () -> Unit) {
        val name = TextView(context).apply {
            text = label
            typeface = assets.sfMedium
            textSize = 15f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val path = TextView(context).apply {
            text = detail
            typeface = assets.sfRegular
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            if (detail.isBlank()) visibility = View.GONE
        }
        rows.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(44)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(9), dp(16), dp(9))
            isFocusable = true
            addView(name, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(path, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setOnClickListener {
                if (autoDismiss) dismiss()
                onClick()
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        rowViews.add(name to path)
    }

    fun applyPalette(palette: HalcyonPalette) {
        if (currentPalette == palette) return
        currentPalette = palette
        surface.colors = intArrayOf(palette.middle, palette.bottom)
        surface.setStroke(dp(1), HalcyonPalette.withAlpha(palette.accent, 0.42f))
        title.setTextColor(palette.onBackground)
        val secondary = HalcyonPalette.withAlpha(palette.onBackground, 0.75f)
        val ripple = ColorStateList.valueOf(HalcyonPalette.withAlpha(palette.onBackground, 0.22f))
        message?.setTextColor(secondary)
        for (field in fields) {
            field.setTextColor(palette.onBackground)
            field.setHintTextColor(HalcyonPalette.withAlpha(palette.onBackground, 0.6f))
            field.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(HalcyonPalette.withAlpha(palette.onBackground, 0.12f))
            }
        }
        rowViews.forEach { (name, path) ->
            name.setTextColor(palette.onBackground)
            path.setTextColor(secondary)
            (name.parent as View).background = RippleDrawable(ripple, null, GradientDrawable().apply {
                setColor(palette.onBackground)
            })
        }
    }

    fun show(palette: HalcyonPalette) {
        applyPalette(palette)
        popup.width = popup.width.coerceAtMost((host.width - dp(24)).coerceAtLeast(1))
        popup.showAtLocation(host, Gravity.CENTER, 0, 0)
    }

    fun dismiss() = popup.dismiss()
}
