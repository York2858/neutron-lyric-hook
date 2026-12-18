package io.github.neutronlyrichook

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class ModalButtonStyle {
    PRIMARY,
    ACCENT,
    SUBTLE,
    DANGER
}

internal object HalcyonModalStyle {
    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun dpF(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    fun hairlinePx(context: Context): Int =
        (context.resources.displayMetrics.density * 0.5f).roundToInt().coerceAtLeast(1)

    fun withAlpha(color: Int, alphaFraction: Float): Int {
        val alpha = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt()
        return (color and 0x00FFFFFF) or (alpha shl 24)
    }

    fun modalWidthPx(context: Context, hostWidthPx: Int = 0, maxPortraitDp: Int = 352, maxLandscapeDp: Int = 408): Int {
        val metrics = context.resources.displayMetrics
        val baseWidth = hostWidthPx.takeIf { it > 0 } ?: metrics.widthPixels
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            (hostWidthPx > 0 && hostWidthPx > metrics.heightPixels)
        val margin = dp(context, 48)
        val available = (baseWidth - margin).coerceAtLeast(dp(context, 240))
        val cap = dp(context, if (landscape) maxLandscapeDp else maxPortraitDp)
        return minOf(available, cap)
    }

    fun cardBackground(context: Context, radiusDp: Float = 18f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(context, radiusDp)
            setColor(PopupColors.MODAL_SURFACE)
            setStroke(dp(context, 1).coerceAtLeast(1), PopupColors.MODAL_BORDER)
        }

    fun inputBackground(context: Context, radiusDp: Float = 11f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(context, radiusDp)
            setColor(PopupColors.INPUT_BACKGROUND)
            setStroke(dp(context, 1).coerceAtLeast(1), PopupColors.INPUT_BORDER)
        }

    fun pillBackground(
        context: Context,
        fillColor: Int,
        radiusDp: Float = 10f,
        strokeColor: Int = 0
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpF(context, radiusDp)
        setColor(fillColor)
        if (strokeColor != 0) {
            setStroke(dp(context, 1).coerceAtLeast(1), strokeColor)
        }
    }

    fun roundedRipple(
        context: Context,
        radiusDp: Float = 11f,
        fillColor: Int = Color.TRANSPARENT,
        strokeColor: Int = 0,
        rippleColor: Int = PopupColors.RIPPLE
    ): RippleDrawable {
        val content = if (fillColor != Color.TRANSPARENT || strokeColor != 0) {
            pillBackground(context, fillColor, radiusDp, strokeColor)
        } else {
            null
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(context, radiusDp)
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun hairlineDivider(context: Context, horizontalMarginDp: Int = 0): View =
        View(context).apply {
            setBackgroundColor(PopupColors.HAIRLINE)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, hairlinePx(context)).apply {
                if (horizontalMarginDp > 0) {
                    val m = dp(context, horizontalMarginDp)
                    marginStart = m
                    marginEnd = m
                }
            }
        }

    fun createInput(
        context: Context,
        assets: HalcyonModuleAssets,
        hint: String,
        initial: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        imeOptions: Int = 0,
        singleLine: Boolean = true
    ): EditText = EditText(context).apply {
        this.hint = hint
        this.inputType = inputType
        if (imeOptions != 0) this.imeOptions = imeOptions
        setSingleLine(singleLine)
        setText(initial)
        typeface = assets.sfRegular
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        setTextColor(PopupColors.PRIMARY)
        setHintTextColor(PopupColors.SECONDARY)
        setPadding(dp(context, 13), dp(context, 11), dp(context, 13), dp(context, 11))
        background = inputBackground(context)
    }

    fun createButton(
        context: Context,
        assets: HalcyonModuleAssets,
        label: String,
        style: ModalButtonStyle = ModalButtonStyle.SUBTLE,
        onClick: (() -> Unit)? = null
    ): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        typeface = when (style) {
            ModalButtonStyle.PRIMARY -> assets.sfSemibold
            else -> assets.sfMedium
        }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        applyButtonStyle(this, style)
        if (onClick != null) setOnClickListener { onClick() }
    }

    fun applyButtonStyle(button: TextView, style: ModalButtonStyle) {
        val context = button.context
        when (style) {
            ModalButtonStyle.PRIMARY -> {
                button.setTextColor(PopupColors.PRIMARY)
                button.setPadding(dp(context, 18), dp(context, 9), dp(context, 18), dp(context, 9))
                button.background = roundedRipple(
                    context,
                    radiusDp = 10f,
                    fillColor = PopupColors.PRIMARY_BUTTON,
                    rippleColor = 0x38FFFFFF
                )
            }
            ModalButtonStyle.ACCENT -> {
                button.setTextColor(PopupColors.ACTION)
                button.setPadding(dp(context, 14), dp(context, 9), dp(context, 14), dp(context, 9))
                button.background = roundedRipple(context, radiusDp = 10f)
            }
            ModalButtonStyle.DANGER -> {
                button.setTextColor(PopupColors.STATUS_DANGER)
                button.setPadding(dp(context, 14), dp(context, 9), dp(context, 14), dp(context, 9))
                button.background = roundedRipple(
                    context,
                    radiusDp = 10f,
                    rippleColor = withAlpha(PopupColors.STATUS_DANGER, 0.22f)
                )
            }
            ModalButtonStyle.SUBTLE -> {
                button.setTextColor(PopupColors.PRIMARY_SOFT)
                button.setPadding(dp(context, 14), dp(context, 9), dp(context, 14), dp(context, 9))
                button.background = roundedRipple(context, radiusDp = 10f)
            }
        }
    }

    fun setButtonEnabled(button: TextView, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.42f
    }

    fun createBadge(context: Context, assets: HalcyonModuleAssets): TextView = TextView(context).apply {
        typeface = assets.sfMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        fontFeatureSettings = "tnum"
        maxLines = 1
        includeFontPadding = false
        setPadding(dp(context, 9), dp(context, 4), dp(context, 9), dp(context, 4))
    }

    fun styleBadge(badge: TextView, tintColor: Int, fillAlpha: Float = 0.18f) {
        badge.setTextColor(tintColor)
        badge.background = pillBackground(
            badge.context,
            fillColor = withAlpha(tintColor, fillAlpha),
            radiusDp = 999f,
            strokeColor = withAlpha(tintColor, 0.30f)
        )
    }

    fun createChoiceRow(
        context: Context,
        assets: HalcyonModuleAssets,
        label: String,
        detail: String = "",
        selected: Boolean = false,
        accent: Boolean = false,
        danger: Boolean = false,
        showChevron: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleView = TextView(context).apply {
            text = label
            typeface = if (selected || accent) assets.sfSemibold else assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(
                when {
                    danger -> PopupColors.STATUS_DANGER
                    accent -> PopupColors.ACTION
                    else -> PopupColors.PRIMARY
                }
            )
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(titleView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (detail.isNotBlank()) {
            textCol.addView(TextView(context).apply {
                text = detail
                typeface = assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(PopupColors.SECONDARY)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(context, 2), 0, 0)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 46)
            setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
            isClickable = true
            isFocusable = true
            background = roundedRipple(
                context,
                radiusDp = 11f,
                fillColor = when {
                    selected -> withAlpha(PopupColors.PRIMARY_BUTTON, 0.16f)
                    accent -> withAlpha(PopupColors.ACTION, 0.11f)
                    else -> Color.TRANSPARENT
                },
                rippleColor = if (danger) withAlpha(PopupColors.STATUS_DANGER, 0.22f) else PopupColors.RIPPLE
            )
            addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (selected) {
                addView(TextView(context).apply {
                    text = "✓"
                    typeface = assets.sfSemibold
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(PopupColors.ACTION)
                    setPadding(dp(context, 10), 0, 0, 0)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            } else if (showChevron) {
                addView(TextView(context).apply {
                    text = "›"
                    typeface = assets.sfMedium
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setTextColor(if (accent) withAlpha(PopupColors.ACTION, 0.78f) else PopupColors.TERTIARY)
                    setPadding(dp(context, 10), 0, 0, 0)
                    includeFontPadding = false
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            setOnClickListener { onClick() }
        }
    }

    fun hideKeyboard(view: View) {
        val imm = view.context.getSystemService(InputMethodManager::class.java) ?: return
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }
}

internal class HalcyonCheckRow(
    context: Context,
    assets: HalcyonModuleAssets,
    label: String,
    initialChecked: Boolean
) {
    private val checkIndicator = CheckBoxMarkView(context).apply {
        checked = initialChecked
    }
    var isChecked: Boolean
        get() = checkIndicator.checked
        set(value) {
            checkIndicator.checked = value
        }

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = HalcyonModalStyle.dp(context, 44)
        setPadding(
            HalcyonModalStyle.dp(context, 12),
            HalcyonModalStyle.dp(context, 9),
            HalcyonModalStyle.dp(context, 12),
            HalcyonModalStyle.dp(context, 9)
        )
        isClickable = true
        isFocusable = true
        background = HalcyonModalStyle.roundedRipple(context, radiusDp = 11f, fillColor = PopupColors.SURFACE_SUBTLE)
        addView(
            checkIndicator,
            LinearLayout.LayoutParams(
                HalcyonModalStyle.dp(context, 20),
                HalcyonModalStyle.dp(context, 20)
            ).apply {
                marginEnd = HalcyonModalStyle.dp(context, 11)
            }
        )
        addView(TextView(context).apply {
            text = label
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(PopupColors.PRIMARY_SOFT)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        setOnClickListener { isChecked = !isChecked }
    }

    private class CheckBoxMarkView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            color = 0x55FFFFFF
        }
        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        private val rect = RectF()
        private val tick = Path()

        var checked: Boolean = false
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        override fun onDraw(canvas: Canvas) {
            val inset = 1f * density
            rect.set(inset, inset, width - inset, height - inset)
            val radius = 6f * density
            if (checked) {
                fillPaint.color = PopupColors.PRIMARY_BUTTON
                canvas.drawRoundRect(rect, radius, radius, fillPaint)
                tick.reset()
                tick.moveTo(width * 0.27f, height * 0.52f)
                tick.lineTo(width * 0.44f, height * 0.68f)
                tick.lineTo(width * 0.74f, height * 0.34f)
                canvas.drawPath(tick, tickPaint)
            } else {
                canvas.drawRoundRect(rect, radius, radius, strokePaint)
            }
        }
    }
}

internal class HalcyonCapsuleProgressBar(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x20FFFFFF
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = PopupColors.STATUS_PROGRESS
    }
    private val trackRect = RectF()
    private val fillRect = RectF()
    private val clipPath = Path()

    private var accentColor: Int = PopupColors.STATUS_PROGRESS
    private var displayedFraction: Float = 0f
    private var targetFraction: Float = 0f
    private var indeterminateMode: Boolean = false
    private var sweepPhase: Float = 0f

    private var progressAnimator: ValueAnimator? = null
    private var sweepAnimator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setAccentColor(color: Int) {
        if (accentColor == color) return
        accentColor = color
        fillPaint.color = color
        invalidate()
    }

    fun setIndeterminate(indeterminate: Boolean) {
        if (indeterminateMode == indeterminate) return
        indeterminateMode = indeterminate
        if (indeterminate) {
            progressAnimator?.cancel()
            updateSweepAnimation()
        } else {
            stopSweepAnimation()
        }
        invalidate()
    }

    fun setProgressFraction(fraction: Float, animate: Boolean = true) {
        val clamped = fraction.coerceIn(0f, 1f)
        targetFraction = clamped
        if (!animate || !isAttachedToWindow || visibility != VISIBLE) {
            progressAnimator?.cancel()
            displayedFraction = clamped
            invalidate()
            return
        }
        if (displayedFraction == clamped) return
        progressAnimator?.cancel()
        progressAnimator = ValueAnimator.ofFloat(displayedFraction, clamped).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                displayedFraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = (6f * density + 0.5f).toInt() + paddingTop + paddingBottom
        val w = resolveSize((160f * density).roundToInt(), widthMeasureSpec)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateSweepAnimation()
    }

    override fun onDetachedFromWindow() {
        stopSweepAnimation()
        progressAnimator?.cancel()
        progressAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) updateSweepAnimation() else stopSweepAnimation()
    }

    private fun updateSweepAnimation() {
        if (!indeterminateMode || !isAttachedToWindow || visibility != VISIBLE) {
            stopSweepAnimation()
            return
        }
        if (sweepAnimator?.isRunning == true) return
        sweepAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1350L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                sweepPhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopSweepAnimation() {
        sweepAnimator?.cancel()
        sweepAnimator = null
    }

    override fun onDraw(canvas: Canvas) {
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val right = (width - paddingRight).toFloat()
        val bottom = (height - paddingBottom).toFloat()
        val trackW = right - left
        val trackH = bottom - top
        if (trackW <= 0f || trackH <= 0f) return

        val radius = trackH / 2f
        trackRect.set(left, top, right, bottom)
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        clipPath.reset()
        clipPath.addRoundRect(trackRect, radius, radius, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(clipPath)
        if (indeterminateMode) {
            val segW = trackW * (0.28f + 0.14f * sin(sweepPhase * PI).toFloat())
            val travel = trackW + segW
            val segLeft = left - segW + travel * sweepPhase
            val segRight = segLeft + segW
            fillRect.set(segLeft, top, segRight, bottom)
            fillPaint.shader = LinearGradient(
                segLeft, 0f, segRight, 0f,
                intArrayOf(
                    HalcyonModalStyle.withAlpha(accentColor, 0.18f),
                    accentColor,
                    accentColor,
                    HalcyonModalStyle.withAlpha(accentColor, 0.18f)
                ),
                floatArrayOf(0f, 0.25f, 0.75f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
            fillPaint.shader = null
        } else if (displayedFraction > 0.001f) {
            val minFill = trackH
            val fillW = (trackW * displayedFraction).coerceAtLeast(minFill).coerceAtMost(trackW)
            fillRect.set(left, top, left + fillW, bottom)
            fillPaint.color = accentColor
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
        }
        canvas.restoreToCount(saved)
    }
}

internal class HalcyonStatusDotView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var dotColor: Int = PopupColors.STATUS_PROGRESS
    private var pulsing: Boolean = false
    private var pulsePhase: Float = 0f
    private var pulseAnimator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setState(color: Int, pulse: Boolean) {
        val changed = dotColor != color || pulsing != pulse
        dotColor = color
        pulsing = pulse
        if (changed) {
            updatePulse()
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (16f * density + 0.5f).toInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updatePulse()
    }

    override fun onDetachedFromWindow() {
        stopPulse()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) updatePulse() else stopPulse()
    }

    private fun updatePulse() {
        if (!pulsing || !isAttachedToWindow || visibility != VISIBLE) {
            stopPulse()
            return
        }
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1450L
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                pulsePhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        pulsePhase = 0f
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val coreRadius = 3.8f * density
        if (pulsing) {
            val haloRadius = coreRadius + (4.0f * density) * pulsePhase
            haloPaint.color = HalcyonModalStyle.withAlpha(dotColor, (1f - pulsePhase) * 0.42f)
            canvas.drawCircle(cx, cy, haloRadius, haloPaint)
        }
        dotPaint.color = dotColor
        canvas.drawCircle(cx, cy, coreRadius, dotPaint)
    }
}

/**
 * Centered dark modal card hosted directly inside an existing [FrameLayout] (e.g. the lyric overlay root)
 * with dimmed scrim and smooth fade/scale transitions that never disturb fullscreen system bars.
 */
internal class HalcyonModalOverlay(
    private val host: FrameLayout,
    private val card: View,
    private val maxPortraitDp: Int = 352,
    private val maxLandscapeDp: Int = 408,
    private val onDismiss: () -> Unit
) {
    private val context = host.context
    private var scrim: FrameLayout? = null
    private var dismissed = false
    val isShowing: Boolean get() = scrim != null && !dismissed

    fun show() {
        if (dismissed || scrim != null) return
        if (!host.isAttachedToWindow) {
            dismiss(animate = false)
            return
        }
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(PopupColors.MODAL_SCRIM)
            isClickable = true
            isFocusable = true
            alpha = 0f
            setOnClickListener { dismiss(animate = true) }
        }
        card.isClickable = true
        val width = HalcyonModalStyle.modalWidthPx(context, host.width, maxPortraitDp, maxLandscapeDp)
        val lp = FrameLayout.LayoutParams(width, WRAP_CONTENT, Gravity.CENTER)
        (card.parent as? ViewGroup)?.removeView(card)
        overlay.addView(card, lp)

        card.alpha = 0f
        card.scaleX = 0.94f
        card.scaleY = 0.94f
        card.translationY = HalcyonModalStyle.dpF(context, 8f)

        scrim = overlay
        host.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val interp = DecelerateInterpolator(1.8f)
        overlay.animate().alpha(1f).setDuration(160L).setInterpolator(interp).start()
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(180L)
            .setInterpolator(interp)
            .start()
    }

    fun dismiss(animate: Boolean = true) {
        if (dismissed) return
        dismissed = true
        val overlay = scrim
        scrim = null
        if (overlay != null) {
            HalcyonModalStyle.hideKeyboard(overlay)
            overlay.isClickable = false
            card.isClickable = false
        }
        onDismiss()
        if (overlay == null) return
        overlay.animate().cancel()
        card.animate().cancel()
        if (!animate || !overlay.isAttachedToWindow) {
            host.removeView(overlay)
            return
        }
        overlay.animate().alpha(0f).setDuration(120L).start()
        card.animate()
            .alpha(0f)
            .scaleX(0.96f)
            .scaleY(0.96f)
            .setDuration(120L)
            .withEndAction { host.removeView(overlay) }
            .start()
    }
}

/**
 * Activity-hosted dark modal [Dialog] sharing the exact same surface, typography, borders,
 * and button hierarchy as [HalcyonModalOverlay] and [SettingsChoicePanel].
 */
internal class HalcyonModalDialog(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    title: String,
    message: String? = null,
    private val maxPortraitDp: Int = 352,
    private val maxLandscapeDp: Int = 408
) {
    private val dialog = Dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
    }

    val card: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = HalcyonModalStyle.cardBackground(activity)
        elevation = HalcyonModalStyle.dpF(activity, 16f)
        isClickable = true
    }

    val headerRow: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(
            HalcyonModalStyle.dp(activity, 20),
            HalcyonModalStyle.dp(activity, 18),
            HalcyonModalStyle.dp(activity, 20),
            HalcyonModalStyle.dp(activity, 12)
        )
    }

    val titleView: TextView = TextView(activity).apply {
        text = title
        typeface = assets.sfSemibold
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setTextColor(PopupColors.PRIMARY)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    val bodyContainer: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    private var footerRow: LinearLayout? = null
    private var footerDivider: View? = null

    val isShowing: Boolean get() = dialog.isShowing

    init {
        headerRow.addView(titleView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        card.addView(headerRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (!message.isNullOrBlank()) {
            addMessage(message)
        }
        card.addView(bodyContainer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    fun addHeaderLeading(view: View, marginEndDp: Int = 8) {
        headerRow.addView(view, 0, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginEnd = HalcyonModalStyle.dp(activity, marginEndDp)
        })
    }

    fun addHeaderTrailing(view: View, marginStartDp: Int = 8) {
        headerRow.addView(view, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginStart = HalcyonModalStyle.dp(activity, marginStartDp)
        })
    }

    fun addMessage(text: String): TextView {
        val tv = TextView(activity).apply {
            this.text = text
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(PopupColors.SECONDARY)
            setLineSpacing(HalcyonModalStyle.dpF(activity, 3.5f), 1f)
            setPadding(
                HalcyonModalStyle.dp(activity, 20),
                0,
                HalcyonModalStyle.dp(activity, 20),
                HalcyonModalStyle.dp(activity, 12)
            )
        }
        bodyContainer.addView(tv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return tv
    }

    fun addDivider(horizontalMarginDp: Int = 0) {
        bodyContainer.addView(HalcyonModalStyle.hairlineDivider(activity, horizontalMarginDp))
    }

    fun addBodyView(view: View, params: LinearLayout.LayoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) {
        bodyContainer.addView(view, params)
    }

    fun addFooterButton(
        label: String,
        style: ModalButtonStyle = ModalButtonStyle.SUBTLE,
        alignStart: Boolean = false,
        autoDismiss: Boolean = true,
        onClick: () -> Unit = {}
    ): TextView {
        val footer = ensureFooter()
        val btn = HalcyonModalStyle.createButton(activity, assets, label, style) {
            if (autoDismiss) dismiss()
            onClick()
        }
        if (alignStart) {
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = HalcyonModalStyle.dp(activity, 8)
            }
            footer.addView(btn, 0, lp)
            if (footer.childCount == 1 || footer.getChildAt(1).tag != "modal_spacer") {
                val spacer = View(activity).apply { tag = "modal_spacer" }
                footer.addView(spacer, 1, LinearLayout.LayoutParams(0, 1, 1f))
            }
        } else {
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (footer.childCount > 0 && footer.getChildAt(footer.childCount - 1).tag != "modal_spacer") {
                    marginStart = HalcyonModalStyle.dp(activity, 6)
                }
            }
            footer.addView(btn, lp)
        }
        return btn
    }

    private fun ensureFooter(): LinearLayout {
        footerRow?.let { return it }
        val div = HalcyonModalStyle.hairlineDivider(activity)
        footerDivider = div
        card.addView(div)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(
                HalcyonModalStyle.dp(activity, 14),
                HalcyonModalStyle.dp(activity, 10),
                HalcyonModalStyle.dp(activity, 14),
                HalcyonModalStyle.dp(activity, 12)
            )
        }
        footerRow = row
        card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return row
    }

    fun setOnDismissListener(listener: () -> Unit) {
        dialog.setOnDismissListener { listener() }
    }

    fun show(needsKeyboard: Boolean = false): HalcyonModalDialog {
        if (activity.isFinishing || activity.isDestroyed) return this
        if (footerRow == null) {
            bodyContainer.setPadding(
                bodyContainer.paddingLeft,
                bodyContainer.paddingTop,
                bodyContainer.paddingRight,
                bodyContainer.paddingBottom + HalcyonModalStyle.dp(activity, 10)
            )
        }
        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(166f / 255f)
            setGravity(Gravity.CENTER)
            @Suppress("DEPRECATION")
            val resizeMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (needsKeyboard) {
                setSoftInputMode(resizeMode or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            } else {
                setSoftInputMode(resizeMode)
            }
        }
        card.alpha = 0f
        card.scaleX = 0.94f
        card.scaleY = 0.94f
        dialog.show()
        val width = HalcyonModalStyle.modalWidthPx(activity, 0, maxPortraitDp, maxLandscapeDp)
        dialog.window?.setLayout(width, WRAP_CONTENT)
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(170L)
            .setInterpolator(DecelerateInterpolator(1.8f))
            .start()
        return this
    }

    fun dismiss() {
        if (dialog.isShowing) {
            HalcyonModalStyle.hideKeyboard(card)
            runCatching { dialog.dismiss() }
        }
    }
}
