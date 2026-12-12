package io.github.neutronlyrichook

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.TextView
import java.text.NumberFormat
import kotlin.math.roundToInt

internal class LibraryScanProgressPopup(
    private val hostView: View,
    assets: HalcyonModuleAssets,
    initialProgress: PlaybackStateStore.LibraryScanProgress,
    palette: HalcyonPalette,
    onDismiss: () -> Unit
) {
    private val context = hostView.context
    private val density = hostView.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()

    private val surface = GradientDrawable().apply { cornerRadius = dp(16).toFloat() }
    private val status = TextView(context).apply {
        typeface = assets.sfSemibold
        textSize = 16f
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val progressValue = TextView(context).apply {
        typeface = assets.sfSemibold
        textSize = 16f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val counts = TextView(context).apply {
        typeface = assets.sfRegular
        textSize = 13f
    }
    private val numberFormat = NumberFormat.getIntegerInstance()
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(progressValue, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(8)).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })
        addView(counts, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val popup = PopupWindow(panel, dp(248), WRAP_CONTENT, true).apply {
        setBackgroundDrawable(surface)
        elevation = dp(10).toFloat()
        isOutsideTouchable = true
        inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        setOnDismissListener(onDismiss)
    }
    private var currentPalette: HalcyonPalette? = null
    var displayedProgress = initialProgress
        private set

    init {
        renderProgress(initialProgress)
        applyPalette(palette)
    }

    fun show() {
        val windowWidth = hostView.width
        if (windowWidth > 0) popup.width = popup.width.coerceAtMost((windowWidth - dp(24)).coerceAtLeast(1))
        popup.showAtLocation(hostView, Gravity.CENTER, 0, 0)
    }

    fun dismiss() = popup.dismiss()

    fun bind(progress: PlaybackStateStore.LibraryScanProgress) {
        if (displayedProgress == progress) return
        displayedProgress = progress
        renderProgress(progress)
        if (popup.isShowing) popup.update(popup.width, WRAP_CONTENT)
    }

    private fun renderProgress(progress: PlaybackStateStore.LibraryScanProgress) {
        val value = progress.percent
        status.text = progress.status
        val tint = scanProgressColor(progress.finished)
        val fileCount = progress.scannedFiles?.let { "${numberFormat.format(it)} 首" }
        val showCount = progress.singleSource && fileCount != null
        progressValue.text = when {
            showCount -> "已扫描 $fileCount"
            progress.singleSource && !progress.finished -> ""
            else -> value?.let { "$it%" }.orEmpty()
        }
        progressValue.importantForAccessibility =
            if (showCount) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
        progressValue.setTextColor(tint)
        bar.progressTintList = ColorStateList.valueOf(tint)
        bar.indeterminateTintList = ColorStateList.valueOf(tint)
        bar.isIndeterminate = value == null || (progress.singleSource && !progress.finished)
        bar.progress = value ?: 0
        val sourceProgress = when {
            value == null -> ""
            progress.incremental && progress.singleSource -> ""
            progress.singleSource && fileCount == null && !progress.finished -> "等待扫描首数"
            progress.singleSource -> ""
            progress.finished -> "已完成 ${progress.totalSources} 个音乐源"
            else -> "已完成 ${progress.completedSources}/${progress.totalSources} 个音乐源\n剩余 ${progress.totalSources - progress.completedSources} 个"
        }
        counts.text = listOfNotNull(
            progress.sourceName,
            if (progress.incremental && progress.finished && !progress.singleSource)
                "有变化的音乐源 ${progress.changedSources} 个" else null,
            if (progress.checkingTags || progress.checkedFiles > 0)
                "已检查 ${progress.checkedFiles} 首，重读标签 ${progress.updatedTags} 首" else null,
            if (progress.failedTags > 0) "${progress.failedTags} 首未能读取，下次刷新会重试" else null,
            if (progress.incremental && progress.incomplete) "标签检查未完成，请稍后重试" else null,
            if (progress.waiting) "中子已有 ${progress.idleSeconds} 秒未报告新进度，任务可能仍在进行" else null,
            sourceProgress.takeIf { it.isNotEmpty() },
            fileCount?.takeUnless { progress.singleSource }?.let { "已扫描 $it" }
        ).joinToString("\n")
        counts.visibility = if (counts.text.isEmpty()) View.GONE else View.VISIBLE
    }

    fun applyPalette(palette: HalcyonPalette) {
        if (currentPalette == palette) return
        currentPalette = palette
        surface.colors = intArrayOf(palette.middle, palette.bottom)
        surface.orientation = GradientDrawable.Orientation.TOP_BOTTOM
        surface.setStroke(dp(1), HalcyonPalette.withAlpha(palette.accent, 0.42f))
        status.setTextColor(palette.onBackground)
        counts.setTextColor(HalcyonPalette.withAlpha(palette.onBackground, 0.85f))
        bar.progressBackgroundTintList =
            ColorStateList.valueOf(HalcyonPalette.withAlpha(palette.onBackground, 0.22f))
    }
}
