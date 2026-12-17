package io.github.neutronlyrichook

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal data class CommentRepliesUiState(
    val comment: MusicComment,
    val replies: List<MusicComment> = emptyList(),
    val total: Int = 0,
    val page: Int = 0,
    val isLoading: Boolean = true,
    val isLoadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val limited: Boolean = false
)

/** Bottom-sheet style floor replies dialog matching the project's AppleActionSheet surface language. */
internal class CommentRepliesSheet(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val host: FrameLayout,
    private val bottomInset: () -> Int,
    private val onLoadMore: () -> Unit,
    private val onDismissRequest: () -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private var overlay: FrameLayout? = null
    private var titleView: TextView? = null
    private var previewUser: TextView? = null
    private var previewContent: TextView? = null
    private var scroll: ScrollView? = null
    private var statusView: TextView? = null
    private var repliesContainer: LinearLayout? = null
    private var footer: TextView? = null
    private var renderedCommentKey: String? = null
    private var renderedRepliesCount = 0
    private var lastState: CommentRepliesUiState? = null

    val isShowing: Boolean get() = overlay != null

    fun show(state: CommentRepliesUiState) {
        if (overlay == null) {
            build()
            bind(state)
        } else {
            bind(state)
        }
    }

    private fun build() {
        if (!host.isAttachedToWindow) return
        val scrim = FrameLayout(activity).apply {
            setBackgroundColor(PopupColors.BOTTOM_SHEET_SCRIM)
            isClickable = true
            isFocusable = true
            setOnClickListener { dismiss(userInitiated = true) }
        }
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dpF(20f), dpF(20f),
                    dpF(20f), dpF(20f),
                    0f, 0f,
                    0f, 0f
                )
                setColor(PopupColors.BOTTOM_SHEET_BACKGROUND)
            }
            setPadding(0, 0, 0, bottomInset() + dp(12))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(12), dp(10))
        }
        titleView = TextView(activity).apply {
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTextColor(Color.WHITE)
            maxLines = 1
        }
        val closeBtn = TextView(activity).apply {
            text = "关闭"
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(PopupColors.ACTION)
            setPadding(dp(14), dp(8), dp(10), dp(8))
            setOnClickListener { dismiss(userInitiated = true) }
        }
        headerRow.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(closeBtn)
        panel.addView(headerRow)

        val previewColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(12))
        }
        previewUser = TextView(activity).apply {
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(PopupColors.ACTION)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        previewContent = TextView(activity).apply {
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(0xB3FFFFFF.toInt())
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(3), 0, 0)
        }
        previewColumn.addView(previewUser)
        previewColumn.addView(previewContent)
        panel.addView(previewColumn)

        panel.addView(
            View(activity).apply { setBackgroundColor(0x22FFFFFF) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        )

        val hostHeight = host.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
        val maxBodyHeight = (hostHeight * 0.58f).toInt().coerceAtLeast(dp(120))
        scroll = MaxHeightScrollView(activity) { maxBodyHeight }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setOnScrollChangeListener { _, _, _, _, _ -> maybeLoadMore() }
        }
        val contentColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        statusView = TextView(activity).apply {
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(PopupColors.SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, dp(32), 0, dp(32))
        }
        repliesContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        footer = TextView(activity).apply {
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(PopupColors.SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
        }
        contentColumn.addView(statusView)
        contentColumn.addView(repliesContainer)
        contentColumn.addView(footer)
        (scroll as ScrollView).addView(contentColumn)
        panel.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        scrim.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        overlay = scrim
        host.addView(
            scrim,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    fun bind(state: CommentRepliesUiState) {
        lastState = state
        val title = titleView ?: return
        val container = repliesContainer ?: return
        title.text = "共 ${state.total} 条回复"
        previewUser?.text = state.comment.userName.ifBlank { "-" }
        previewContent?.text = state.comment.content

        val commentKey = state.comment.key
        val isNewComment = renderedCommentKey != commentKey
        if (isNewComment) {
            renderedCommentKey = commentKey
            renderedRepliesCount = 0
            container.removeAllViews()
            scroll?.scrollTo(0, 0)
        }
        if (state.replies.size < renderedRepliesCount) {
            container.removeAllViews()
            renderedRepliesCount = 0
        }
        while (renderedRepliesCount < state.replies.size) {
            val reply = state.replies[renderedRepliesCount]
            container.addView(buildReplyRow(reply))
            renderedRepliesCount++
        }

        val status = statusView
        val foot = footer
        if (state.isLoading && state.replies.isEmpty()) {
            status?.visibility = View.VISIBLE
            status?.text = "加载中…"
        } else if (!state.isLoading && state.replies.isEmpty()) {
            status?.visibility = View.VISIBLE
            status?.text = "暂无回复"
        } else {
            status?.visibility = View.GONE
        }

        if (state.replies.isEmpty()) {
            foot?.visibility = View.GONE
        } else {
            foot?.visibility = View.VISIBLE
            when {
                state.isLoadingMore || state.hasMore -> foot?.text = "加载中…"
                state.limited && state.total > state.replies.size -> foot?.text = "该平台未提供更多回复"
                else -> foot?.text = "没有更多了"
            }
        }
        scroll?.post { maybeLoadMore() }
    }

    private fun maybeLoadMore() {
        val state = lastState ?: return
        if (!isShowing) return
        if (state.isLoading || state.isLoadingMore || !state.hasMore) return
        val sv = scroll ?: return
        val content = sv.getChildAt(0) ?: return
        val atBottom = sv.scrollY + sv.height >= content.height - dp(28)
        if (atBottom) onLoadMore()
    }

    private fun buildReplyRow(reply: MusicComment): View {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        column.addView(TextView(activity).apply {
            text = reply.userName.ifBlank { "-" }
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(PopupColors.ACTION)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        })
        column.addView(TextView(activity).apply {
            text = reply.content
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(0xEBFFFFFF.toInt())
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(3), 0, 0)
        })
        val meta = SongCommentsFormat.metaLine(reply)
        if (meta.isNotBlank()) {
            column.addView(TextView(activity).apply {
                text = meta
                typeface = assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(PopupColors.SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
        }
        return column
    }

    fun dismiss(userInitiated: Boolean = true): Boolean {
        val current = overlay ?: return false
        overlay = null
        titleView = null
        previewUser = null
        previewContent = null
        scroll = null
        statusView = null
        repliesContainer = null
        footer = null
        renderedCommentKey = null
        renderedRepliesCount = 0
        lastState = null
        host.removeView(current)
        if (userInitiated) onDismissRequest()
        return true
    }
}

internal class MaxHeightScrollView(
    context: Context,
    private val maxHeightProvider: () -> Int
) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxH = maxHeightProvider().coerceAtLeast(1)
        val target = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.UNSPECIFIED -> maxH
            else -> minOf(MeasureSpec.getSize(heightMeasureSpec), maxH)
        }
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(target, MeasureSpec.AT_MOST))
    }
}
