package io.github.neutronlyrichook

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal data class CommentMatchPickerUiState(
    val query: String,
    val candidates: List<PlatformSong>,
    val isSearching: Boolean,
    val hasSearched: Boolean,
    val playingTitle: String
)

/** Bottom-sheet "更换匹配" picker ported from Lyrico's `CommentMatchDialog`. */
internal class CommentMatchPickerSheet(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val host: FrameLayout,
    private val bottomInset: () -> Int,
    private val imageLoader: CommentsImageLoader,
    private val onQueryChange: (String) -> Unit,
    private val onSearch: () -> Unit,
    private val onSelect: (PlatformSong) -> Unit,
    private val onUsePlaying: () -> Unit,
    private val onDismissRequest: () -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private var overlay: FrameLayout? = null
    private var panel: LinearLayout? = null
    private var hostHeightPx = 0
    private var imeBottomPx = 0
    private var editText: EditText? = null
    private var usePlayingView: TextView? = null
    private var scroll: ScrollView? = null
    private var resultsContainer: LinearLayout? = null
    private var suppressQueryEvents = false
    private var renderedSignature: String? = null

    private val coverPx: Int = dp(42)

    val isShowing: Boolean get() = overlay != null

    fun show(state: CommentMatchPickerUiState) {
        if (overlay == null) {
            build()
            renderedSignature = null
        }
        bind(state)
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
            setPadding(dp(20), dp(18), dp(12), dp(8))
        }
        val title = TextView(activity).apply {
            text = "选择评论对应歌曲"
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
        headerRow.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(closeBtn)
        panel.addView(headerRow)

        val searchBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(2), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(0x2C000000)
                setStroke(dp(1).coerceAtLeast(1), 0x26FFFFFF)
            }
        }
        val leadingIcon = HalcyonVectorIconView(activity, assets, "ic_ui_search_24dp", 15f, 15f).apply {
            setTint(Color.WHITE, 0.55f)
        }
        val input = EditText(activity).apply {
            hint = "歌曲名 歌手"
            setHintTextColor(0x66FFFFFF)
            setTextColor(0xF2FFFFFF.toInt())
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setPadding(0, 0, dp(4), 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (suppressQueryEvents) return
                    onQueryChange(s?.toString().orEmpty())
                }
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard()
                    onSearch()
                    true
                } else {
                    false
                }
            }
        }
        editText = input
        val searchBtn = FrameLayout(activity).apply {
            isClickable = true
            setOnClickListener {
                hideKeyboard()
                onSearch()
            }
        }
        val searchBtnIcon = HalcyonVectorIconView(activity, assets, "ic_ui_search_24dp", 18f, 18f).apply {
            setTint(Color.WHITE, 0.92f)
        }
        searchBtn.addView(searchBtnIcon, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        searchBar.addView(leadingIcon, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) })
        searchBar.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchBar.addView(searchBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(
            searchBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                marginStart = dp(20)
                marginEnd = dp(14)
                topMargin = dp(2)
            }
        )

        usePlayingView = TextView(activity).apply {
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), dp(9), dp(4), dp(6))
        }
        panel.addView(
            usePlayingView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(20)
                marginEnd = dp(20)
            }
        )

        panel.addView(
            View(activity).apply { setBackgroundColor(0x22FFFFFF) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        )

        val hostHeight = host.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
        scroll = MaxHeightScrollView(activity) { currentMaxListHeight() }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        resultsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        (scroll as ScrollView).addView(resultsContainer)
        panel.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        hostHeightPx = hostHeight
        this.panel = panel
        scrim.setOnApplyWindowInsetsListener { _, insets ->
            val imeBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION")
                (insets.systemWindowInsetBottom - bottomInset()).coerceAtLeast(0)
            }
            if (imeBottom != imeBottomPx) {
                imeBottomPx = imeBottom
                panel.translationY = -imeBottom.toFloat()
                panel.setPadding(0, 0, 0, if (imeBottom > 0) dp(12) else bottomInset() + dp(12))
                scroll?.requestLayout()
            }
            insets
        }
        scrim.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        overlay = scrim
        imeBottomPx = 0
        panel.translationY = 0f
        panel.setPadding(0, 0, 0, bottomInset() + dp(12))
        host.addView(
            scrim,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        scrim.requestApplyInsets()
        host.requestApplyInsets()
    }

    private fun currentMaxListHeight(): Int {
        val hostH = hostHeightPx.takeIf { it > 0 }
            ?: host.height.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.heightPixels
        val base = (hostH * 0.42f).toInt().coerceAtLeast(dp(140))
        if (imeBottomPx <= 0) return base
        val available = hostH - imeBottomPx - dp(200)
        return minOf(base, available.coerceAtLeast(dp(90)))
    }

    fun bind(state: CommentMatchPickerUiState) {
        val input = editText
        val usePlaying = usePlayingView
        val container = resultsContainer
        if (input == null || usePlaying == null || container == null) return

        if (input.text?.toString() != state.query) {
            suppressQueryEvents = true
            input.setText(state.query)
            input.setSelection(input.text?.length ?: 0)
            suppressQueryEvents = false
        }

        if (state.playingTitle.isNotBlank()) {
            usePlaying.text = "正在播放：${state.playingTitle}"
            usePlaying.setTextColor(PopupColors.ACTION)
            usePlaying.isClickable = true
            usePlaying.setOnClickListener {
                hideKeyboard()
                onUsePlaying()
            }
        } else {
            usePlaying.text = "无正在播放"
            usePlaying.setTextColor(PopupColors.SECONDARY)
            usePlaying.isClickable = false
            usePlaying.setOnClickListener(null)
        }

        val signature = buildString {
            append(state.isSearching).append('|').append(state.hasSearched).append('|')
            for (candidate in state.candidates) {
                append(candidate.platform.name).append(':').append(candidate.id).append(',')
            }
        }
        if (signature == renderedSignature) return
        renderedSignature = signature
        container.removeAllViews()
        scroll?.scrollTo(0, 0)

        when {
            state.isSearching -> container.addView(buildStatus("搜索中…"))
            state.hasSearched && state.candidates.isEmpty() -> container.addView(buildStatus("没有找到对应歌曲，可换个关键词"))
            state.candidates.isNotEmpty() -> {
                for (candidate in state.candidates) {
                    container.addView(buildCandidateRow(candidate))
                }
            }
        }
    }

    private fun buildStatus(text: String): TextView = TextView(activity).apply {
        this.text = text
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        setTextColor(PopupColors.SECONDARY)
        setPadding(0, dp(26), 0, dp(26))
    }

    private fun buildCandidateRow(candidate: PlatformSong): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, dp(9))
            isClickable = true
            setOnClickListener {
                hideKeyboard()
                onSelect(candidate)
            }
        }
        val cover = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(8f)
                setColor(0x22FFFFFF)
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dpF(8f))
                }
            }
            clipToOutline = true
            setImageDrawable(assets.getTintedDrawable("ic_ui_disc_3_24dp", 0x66FFFFFF))
        }
        bindCover(cover, candidate.picUrl)
        row.addView(cover, LinearLayout.LayoutParams(dp(42), dp(42)))

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        column.addView(TextView(activity).apply {
            text = candidate.title
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(0xF0FFFFFF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        })
        val subtitle = listOf(candidate.artist, candidate.album, candidate.platform.label)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        column.addView(TextView(activity).apply {
            text = subtitle
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(0x99FFFFFF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun bindCover(cover: ImageView, url: String) {
        cover.tag = url
        if (url.isBlank()) return
        val cached = imageLoader.getCached(url, coverPx)
        if (cached != null) {
            applyCoverBitmap(cover, cached)
            return
        }
        imageLoader.load(url, coverPx) { bitmap ->
            if (cover.tag == url) applyCoverBitmap(cover, bitmap)
        }
    }

    private fun applyCoverBitmap(view: ImageView, bitmap: Bitmap) {
        view.setPadding(0, 0, 0, 0)
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        view.setImageBitmap(bitmap)
    }

    private fun hideKeyboard() {
        val input = editText ?: return
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(input.windowToken, 0)
        }
        input.clearFocus()
    }

    fun dismiss(userInitiated: Boolean = true): Boolean {
        val current = overlay ?: return false
        hideKeyboard()
        overlay = null
        panel = null
        imeBottomPx = 0
        hostHeightPx = 0
        editText = null
        usePlayingView = null
        scroll = null
        resultsContainer = null
        renderedSignature = null
        host.removeView(current)
        if (userInitiated) onDismissRequest()
        return true
    }
}
