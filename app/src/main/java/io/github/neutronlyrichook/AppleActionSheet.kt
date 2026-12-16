package io.github.neutronlyrichook

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

internal data class AppleSheetAction(
    val iconName: String,
    val label: String,
    val detail: String = "",
    val viewId: Int = View.NO_ID,
    val onClick: () -> Unit
)

internal class AppleActionSheet(
    private val host: FrameLayout,
    private val assets: HalcyonModuleAssets,
    private val bottomInset: () -> Int,
    private val coverExecutor: ExecutorService
) {
    private val context = host.context
    private val density = host.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private var shownOverlay: FrameLayout? = null
    private var closingOverlay: FrameLayout? = null
    private var coverTask: Future<*>? = null
    val isShowing: Boolean get() = shownOverlay != null

    fun dismiss(animate: Boolean = true): Boolean {
        closingOverlay?.let(::removeOverlay)
        val overlay = shownOverlay ?: return false
        shownOverlay = null
        coverTask?.cancel(false)
        coverTask = null
        if (animate) {
            closingOverlay = overlay
            val panel = overlay.getChildAt(0)
            overlay.animate().cancel()
            panel.animate().cancel()
            overlay.animate().alpha(0f).setDuration(150L).start()
            panel.animate()
                .translationY(dpF(90f))
                .setDuration(150L)
                .withEndAction { removeOverlay(overlay) }
                .start()
        } else {
            removeOverlay(overlay)
        }
        return true
    }

    private fun removeOverlay(overlay: FrameLayout) {
        if (closingOverlay === overlay) closingOverlay = null
        overlay.animate().cancel()
        overlay.getChildAt(0).animate().cancel()
        host.removeView(overlay)
    }

    fun show(
        title: String,
        subtitle: String = "",
        tertiary: String = "",
        coverBitmap: Bitmap? = null,
        cover: QueueTrackItem? = null,
        coverFallbackIcon: String? = null,
        actions: List<AppleSheetAction>
    ) {
        if (!host.isAttachedToWindow) return
        dismiss(animate = false)

        val overlay = FrameLayout(context).apply {
            setBackgroundColor(PopupColors.BOTTOM_SHEET_SCRIM)
            isClickable = true
            isFocusable = true
            alpha = 0f
            setOnClickListener { dismiss() }
        }

        val panel = LinearLayout(context).apply {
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

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
        }
        val thumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(8f)
                setColor(0xFF28282C.toInt())
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dpF(8f))
                }
            }
            clipToOutline = true
        }
        header.addView(thumb, LinearLayout.LayoutParams(dp(56), dp(56)))

        val headerText = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        headerText.addView(TextView(context).apply {
            text = title
            typeface = assets.sfSemibold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (subtitle.isNotBlank()) {
            headerText.addView(TextView(context).apply {
                text = subtitle
                typeface = assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(0xFFE0E0E4.toInt())
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
        }
        if (tertiary.isNotBlank()) {
            headerText.addView(TextView(context).apply {
                text = tertiary
                typeface = assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(0xFF8E8E93.toInt())
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
        }
        header.addView(headerText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(header)

        panel.addView(
            View(context).apply { setBackgroundColor(0x22FFFFFF) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        )

        val rowsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(4))
        }
        for (item in actions) {
            val row = LinearLayout(context).apply {
                id = item.viewId
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(20), dp(12), dp(20), dp(12))
                isFocusable = true
                setOnClickListener {
                    if (shownOverlay === overlay) {
                        dismiss()
                        item.onClick()
                    }
                }
            }
            val icon = HalcyonVectorIconView(context, assets, item.iconName, 22f, 22f).apply {
                setTint(Color.WHITE, 0.92f)
            }
            val textColumn = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = item.label
                    typeface = assets.sfRegular
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(Color.WHITE)
                    maxLines = if (item.detail.isBlank()) 1 else 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (item.detail.isNotBlank()) {
                    addView(TextView(context).apply {
                        text = item.detail
                        typeface = assets.sfRegular
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(0xFFB2B2B8.toInt())
                        setPadding(0, dp(3), 0, 0)
                    })
                }
            }
            row.addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(18) })
            row.addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            rowsContainer.addView(row)
        }

        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val hostHeight = host.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
                val maxHeight = (hostHeight * 0.62f).toInt()
                val available = MeasureSpec.getSize(heightMeasureSpec)
                val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                    maxHeight
                } else {
                    minOf(available, maxHeight)
                }
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(rowsContainer)
        }
        panel.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        overlay.addView(
            panel,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        host.addView(
            overlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        shownOverlay = overlay
        val cached = coverBitmap?.takeUnless { it.isRecycled }
            ?: cover?.takeIf { it.guid != 0L }?.let {
                QueueCoverRepository.getCachedCoverThumbnail(it.guid)?.takeUnless { bitmap -> bitmap.isRecycled }
            }
        if (cached != null) {
            thumb.setImageBitmap(cached)
        } else {
            if (coverFallbackIcon != null) {
                thumb.scaleType = ImageView.ScaleType.CENTER_INSIDE
                val padding = dp(14)
                thumb.setPadding(padding, padding, padding, padding)
                thumb.setImageDrawable(assets.getTintedDrawable(coverFallbackIcon, 0xFFB2B2B8.toInt()))
            }
            if (cover != null && (cover.guid == 0L || !QueueCoverRepository.isKnownMissing(cover.guid)) &&
                (!cover.filePath.isNullOrBlank() || !cover.coverPath.isNullOrBlank())
            ) {
                val sizePx = dp(56)
                coverTask = coverExecutor.submit {
                    val bitmap = QueueCoverRepository.loadCoverThumbnail(cover, sizePx) ?: return@submit
                    thumb.post {
                        if (shownOverlay === overlay) {
                            thumb.scaleType = ImageView.ScaleType.CENTER_CROP
                            thumb.setPadding(0, 0, 0, 0)
                            thumb.setImageBitmap(bitmap)
                        }
                    }
                }
            }
        }
        panel.translationY = dpF(110f)
        overlay.animate().alpha(1f).setDuration(180L).start()
        panel.animate()
            .translationY(0f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }
}
