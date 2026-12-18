package io.github.neutronlyrichook

import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.NumberFormat

internal class LibraryScanProgressPopup(
    hostView: FrameLayout,
    assets: HalcyonModuleAssets,
    initialProgress: PlaybackStateStore.LibraryScanProgress,
    onDismiss: () -> Unit
) {
    private val context = hostView.context
    private fun dp(value: Int) = HalcyonModalStyle.dp(context, value)
    private fun dpF(value: Float) = HalcyonModalStyle.dpF(context, value)

    private val statusDot = HalcyonStatusDotView(context)
    private val status = TextView(context).apply {
        typeface = assets.sfSemibold
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
        setTextColor(PopupColors.PRIMARY)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val progressBadge = HalcyonModalStyle.createBadge(context, assets).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val bar = HalcyonCapsuleProgressBar(context)
    private val sourceNameView = TextView(context).apply {
        typeface = assets.sfMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(PopupColors.PRIMARY_SOFT)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val detailsView = TextView(context).apply {
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        setTextColor(PopupColors.SECONDARY)
        fontFeatureSettings = "tnum"
        setLineSpacing(dpF(4f), 1f)
    }
    private val noticeView = TextView(context).apply {
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(0xFFFFD180.toInt())
        setLineSpacing(dpF(3f), 1f)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        background = HalcyonModalStyle.pillBackground(
            context,
            fillColor = HalcyonModalStyle.withAlpha(PopupColors.STATUS_WARNING, 0.14f),
            radiusDp = 11f,
            strokeColor = HalcyonModalStyle.withAlpha(PopupColors.STATUS_WARNING, 0.28f)
        )
    }
    private val footerHint = TextView(context).apply {
        text = "收起后将在后台继续"
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(PopupColors.TERTIARY)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val closeButton: TextView = HalcyonModalStyle.createButton(
        context,
        assets,
        "收起",
        ModalButtonStyle.SUBTLE
    ) { dismiss() }

    private val bodyColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(14), dp(20), dp(16))
        addView(sourceNameView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(detailsView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(noticeView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
    }

    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = HalcyonModalStyle.cardBackground(context)
        elevation = dpF(16f)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(20), 0)
            addView(statusDot, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(progressBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = dp(10)
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(6)).apply {
            marginStart = dp(20)
            marginEnd = dp(20)
            topMargin = dp(14)
        })
        addView(bodyColumn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(HalcyonModalStyle.hairlineDivider(context))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(10), dp(14), dp(12))
            addView(footerHint, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            addView(closeButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private val overlay: HalcyonModalOverlay = HalcyonModalOverlay(
        host = hostView,
        card = panel,
        maxPortraitDp = 344,
        maxLandscapeDp = 396,
        onDismiss = onDismiss
    )
    private val numberFormat = NumberFormat.getIntegerInstance()

    var displayedProgress = initialProgress
        private set

    init {
        renderProgress(initialProgress, animateBar = false)
    }

    fun show(): Unit = overlay.show()

    fun dismiss(animate: Boolean = true): Unit = overlay.dismiss(animate)

    fun bind(progress: PlaybackStateStore.LibraryScanProgress) {
        if (displayedProgress == progress) return
        displayedProgress = progress
        renderProgress(progress, animateBar = true)
    }

    private fun renderProgress(progress: PlaybackStateStore.LibraryScanProgress, animateBar: Boolean) {
        val value = progress.percent
        status.text = progress.status

        val hasAttention = progress.waiting || (progress.finished && progress.incremental && progress.needsRetry)
        val tint = when {
            hasAttention -> PopupColors.STATUS_WARNING
            progress.finished -> PopupColors.STATUS_SUCCESS
            else -> PopupColors.STATUS_PROGRESS
        }
        statusDot.setState(tint, pulse = !progress.finished)

        val fileCount = progress.scannedFiles?.let { "${numberFormat.format(it)} 首" }
        val showCount = progress.singleSource && fileCount != null
        val badgeText = when {
            showCount -> "已扫描 $fileCount"
            progress.singleSource && !progress.finished -> ""
            value != null -> "$value%"
            else -> ""
        }
        progressBadge.text = badgeText
        progressBadge.visibility = if (badgeText.isEmpty()) View.GONE else View.VISIBLE
        if (badgeText.isNotEmpty()) {
            HalcyonModalStyle.styleBadge(progressBadge, tint)
        }
        progressBadge.importantForAccessibility =
            if (showCount) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO

        val indeterminate = value == null || (progress.singleSource && !progress.finished)
        bar.setAccentColor(tint)
        bar.setIndeterminate(indeterminate)
        if (!indeterminate) {
            bar.setProgressFraction(value / 100f, animate = animateBar)
        }

        val sourceLabel = progress.sourceName?.trim().orEmpty()
        sourceNameView.text = sourceLabel
        sourceNameView.visibility = if (sourceLabel.isEmpty()) View.GONE else View.VISIBLE

        val sourceProgress = when {
            value == null -> ""
            progress.incremental && progress.singleSource -> ""
            progress.singleSource && fileCount == null && !progress.finished -> "等待扫描首数…"
            progress.singleSource -> ""
            progress.finished -> "已完成 ${progress.totalSources} 个音乐源"
            else -> "已完成 ${progress.completedSources}/${progress.totalSources} 个音乐源 · 剩余 ${progress.totalSources - progress.completedSources} 个"
        }
        val statsText = listOfNotNull(
            if (progress.incremental && progress.finished && !progress.singleSource)
                "有变化的音乐源 ${progress.changedSources} 个" else null,
            if (progress.checkingTags || progress.checkedFiles > 0)
                "已检查 ${progress.checkedFiles} 首，重读标签 ${progress.updatedTags} 首" else null,
            sourceProgress.takeIf { it.isNotEmpty() },
            fileCount?.takeUnless { progress.singleSource }?.let { "已扫描 $it" }
        ).joinToString("\n")
        detailsView.text = statsText
        detailsView.visibility = if (statsText.isEmpty()) View.GONE else View.VISIBLE
        (detailsView.layoutParams as LinearLayout.LayoutParams).topMargin =
            if (sourceLabel.isNotEmpty() && statsText.isNotEmpty()) dp(6) else 0

        val noticeText = listOfNotNull(
            if (progress.failedTags > 0) "${progress.failedTags} 首未能读取，下次刷新会重试" else null,
            if (progress.incremental && progress.incomplete) "标签检查未完成，请稍后重试" else null,
            if (progress.waiting) "中子已有 ${progress.idleSeconds} 秒未报告新进度，任务可能仍在进行" else null
        ).joinToString("\n")
        noticeView.text = noticeText
        noticeView.visibility = if (noticeText.isEmpty()) View.GONE else View.VISIBLE
        (noticeView.layoutParams as LinearLayout.LayoutParams).topMargin =
            if (sourceLabel.isNotEmpty() || statsText.isNotEmpty()) dp(10) else 0

        val hasBody = sourceLabel.isNotEmpty() || statsText.isNotEmpty() || noticeText.isNotEmpty()
        bodyColumn.visibility = if (hasBody) View.VISIBLE else View.GONE
        (bar.layoutParams as LinearLayout.LayoutParams).bottomMargin = if (hasBody) 0 else dp(16)

        footerHint.visibility = if (progress.finished) View.INVISIBLE else View.VISIBLE
        if (progress.finished) {
            closeButton.text = "完成"
            HalcyonModalStyle.applyButtonStyle(closeButton, ModalButtonStyle.PRIMARY)
        } else {
            closeButton.text = "收起"
            HalcyonModalStyle.applyButtonStyle(closeButton, ModalButtonStyle.SUBTLE)
        }
    }
}
