package io.github.neutronlyrichook

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal class SettingsChoicePanel(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    title: String,
    message: String? = null
) : LinearLayout(activity) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    init {
        orientation = VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(12))
        isClickable = true
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(PopupColors.BACKGROUND)
            setStroke(dp(1), 0x24FFFFFF)
        }
        addView(TextView(activity).apply {
            text = title
            typeface = assets.sfSemibold
            textSize = 17f
            setTextColor(PopupColors.PRIMARY)
            setPadding(dp(6), 0, dp(6), dp(10))
        })
        if (message != null) {
            addView(TextView(activity).apply {
                text = message
                typeface = assets.sfRegular
                textSize = 14f
                setTextColor(PopupColors.SECONDARY)
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(dp(6), 0, dp(6), dp(10))
            })
        }
    }

    fun row(label: String, selected: Boolean = false) = TextView(activity).apply {
        setPadding(dp(12), dp(11), dp(12), dp(11))
        textSize = 15f
        styleRow(this, label, selected)
    }

    fun styleRow(row: TextView, label: String, selected: Boolean, selectable: Boolean = false) {
        row.text = when {
            selected -> "\u2713  $label"
            selectable -> "\u2610  $label"
            else -> label
        }
        row.typeface = if (selected) assets.sfSemibold else assets.sfRegular
        row.setTextColor(if (selected) PopupColors.PRIMARY else PopupColors.ACTION)
        row.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(if (selected) 0x24267FF3 else 0x00000000)
        }
    }

    fun addOptions(rows: List<View>) {
        val list = LinearLayout(activity).apply {
            orientation = VERTICAL
            rows.forEach { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
        }
        val scroll = ScrollView(activity).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list)
        }
        val height = if (rows.size > 8) (resources.displayMetrics.heightPixels * 0.52f).roundToInt()
            else LayoutParams.WRAP_CONTENT
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, height))
    }
}
