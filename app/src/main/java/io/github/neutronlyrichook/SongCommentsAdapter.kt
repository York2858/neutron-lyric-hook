package io.github.neutronlyrichook

import android.app.Activity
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
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Comment list adapter matching Lyrico's comment row information architecture, restyled with the
 * neutron overlay's dark translucent surfaces and system typefaces.
 */
internal class SongCommentsAdapter(
    private val activity: Activity,
    private val assets: HalcyonModuleAssets,
    private val imageLoader: CommentsImageLoader,
    private val onOpenReplies: (MusicComment) -> Unit
) : BaseAdapter() {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private var items: List<MusicComment> = emptyList()
    private var contentColor: Int = Color.WHITE

    private val avatarPx: Int = dp(38)
    private val commentImagePx: Int = dp(84)

    fun submitComments(comments: List<MusicComment>) {
        items = comments
        notifyDataSetChanged()
    }

    fun setContentColor(color: Int) {
        if (contentColor != color) {
            contentColor = color
            notifyDataSetChanged()
        }
    }

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): Any = items[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val holder: RowHolder
        val root: LinearLayout
        if (convertView is LinearLayout && convertView.tag is RowHolder) {
            root = convertView
            holder = root.tag as RowHolder
        } else {
            root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            holder = buildRow(root)
            root.tag = holder
        }
        bindRow(holder, items[position])
        return root
    }

    private class RowHolder(
        val root: LinearLayout,
        val contentRow: LinearLayout,
        val avatar: ImageView,
        val name: TextView,
        val meta: TextView,
        val content: TextView,
        val quotedBox: LinearLayout,
        val quotedPrefix: TextView,
        val quotedContent: TextView,
        val replyLink: TextView,
        val imagesRow: LinearLayout,
        val imageViews: List<ImageView>,
        val heart: HalcyonVectorIconView,
        val likeCount: TextView,
        val divider: View
    )

    private fun buildRow(root: LinearLayout): RowHolder {
        val contentRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(32), dp(14), dp(32), dp(14))
        }

        val avatar = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x22FFFFFF)
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
        }
        val avatarFrame = android.widget.FrameLayout(activity).apply {
            addView(avatar, android.widget.FrameLayout.LayoutParams(dp(38), dp(38)))
        }
        contentRow.addView(avatarFrame, LinearLayout.LayoutParams(dp(38), dp(38)))

        val textColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }

        val name = TextView(activity).apply {
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val meta = TextView(activity).apply {
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, dp(3), 0, 0)
        }
        val content = TextView(activity).apply {
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(5), 0, 0)
        }

        val quotedPrefix = TextView(activity).apply {
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(PopupColors.ACTION)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val quotedContent = TextView(activity).apply {
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(1).toFloat(), 1f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        val quotedBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(8f)
                setColor(0x14FFFFFF)
            }
            addView(quotedPrefix)
            addView(quotedContent)
        }

        val replyLink = TextView(activity).apply {
            typeface = assets.sfMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(PopupColors.ACTION)
            setPadding(0, dp(7), dp(8), dp(7))
            includeFontPadding = false
        }

        val imagesRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val roundedOutline = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dpF(8f))
            }
        }
        val imageViews = (0 until 3).map { index ->
            ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(8f)
                    setColor(0x22FFFFFF)
                }
                outlineProvider = roundedOutline
                clipToOutline = true
                visibility = View.GONE
            }.also { iv ->
                imagesRow.addView(
                    iv,
                    LinearLayout.LayoutParams(dp(84), dp(84)).apply {
                        if (index < 2) marginEnd = dp(6)
                    }
                )
            }
        }

        textColumn.addView(name)
        textColumn.addView(meta)
        textColumn.addView(content)
        textColumn.addView(quotedBox)
        textColumn.addView(replyLink)
        textColumn.addView(imagesRow)
        contentRow.addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val likeColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(10), dp(1), 0, 0)
        }
        val heart = HalcyonVectorIconView(activity, assets, "ic_ui_heart_24dp", 16f, 16f)
        val likeCount = TextView(activity).apply {
            typeface = assets.sfRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            includeFontPadding = false
            setPadding(0, dp(3), 0, 0)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        likeColumn.addView(heart, LinearLayout.LayoutParams(dp(16), dp(16)))
        likeColumn.addView(likeCount)
        contentRow.addView(likeColumn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val divider = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                marginStart = dp(32)
                marginEnd = dp(32)
            }
        }

        root.addView(contentRow)
        root.addView(divider)

        return RowHolder(
            root = root,
            contentRow = contentRow,
            avatar = avatar,
            name = name,
            meta = meta,
            content = content,
            quotedBox = quotedBox,
            quotedPrefix = quotedPrefix,
            quotedContent = quotedContent,
            replyLink = replyLink,
            imagesRow = imagesRow,
            imageViews = imageViews,
            heart = heart,
            likeCount = likeCount,
            divider = divider
        )
    }

    private fun bindRow(holder: RowHolder, comment: MusicComment) {
        val onBg = contentColor
        holder.name.setTextColor(HalcyonPalette.withAlpha(onBg, 0.94f))
        holder.name.text = comment.userName.ifBlank { "-" }
        val metaText = SongCommentsFormat.metaLine(comment)
        holder.meta.text = metaText
        holder.meta.visibility = if (metaText.isBlank()) View.GONE else View.VISIBLE
        holder.meta.setTextColor(HalcyonPalette.withAlpha(onBg, 0.48f))
        holder.content.text = comment.content
        holder.content.setTextColor(HalcyonPalette.withAlpha(onBg, 0.92f))

        val quoted = comment.quoted
        if (quoted != null) {
            holder.quotedBox.visibility = View.VISIBLE
            holder.quotedPrefix.text = "回复 ${quoted.userName.ifBlank { "-" }}"
            holder.quotedContent.text = quoted.content
            holder.quotedContent.setTextColor(HalcyonPalette.withAlpha(onBg, 0.66f))
        } else {
            holder.quotedBox.visibility = View.GONE
        }

        val replyCount = if (comment.replyNum > 0) comment.replyNum else comment.replies.size
        if (replyCount > 0) {
            holder.replyLink.visibility = View.VISIBLE
            holder.replyLink.text = "$replyCount 条回复"
            holder.replyLink.setOnClickListener { onOpenReplies(comment) }
        } else {
            holder.replyLink.visibility = View.GONE
            holder.replyLink.setOnClickListener(null)
        }

        bindImages(holder, comment)
        bindAvatar(holder, comment, onBg)

        holder.heart.setTint(onBg, 0.45f)
        if (comment.likedCount > 0) {
            holder.likeCount.visibility = View.VISIBLE
            holder.likeCount.text = SongCommentsFormat.formatCount(comment.likedCount)
            holder.likeCount.setTextColor(HalcyonPalette.withAlpha(onBg, 0.45f))
        } else {
            holder.likeCount.visibility = View.GONE
        }
        holder.divider.setBackgroundColor(HalcyonPalette.withAlpha(onBg, 0.10f))
    }

    private fun bindAvatar(holder: RowHolder, comment: MusicComment, onBg: Int) {
        val avatarKey = "avatar|${comment.avatarUrl}"
        holder.avatar.tag = avatarKey
        val placeholder = assets.getTintedDrawable("ic_ui_disc_3_24dp", HalcyonPalette.withAlpha(onBg, 0.38f))
        holder.avatar.setImageDrawable(null)
        holder.avatar.setPadding(dp(9), dp(9), dp(9), dp(9))
        holder.avatar.scaleType = ImageView.ScaleType.CENTER_INSIDE
        holder.avatar.setImageDrawable(placeholder)
        val url = comment.avatarUrl
        if (url.isBlank()) return
        val cached = imageLoader.getCached(url, avatarPx)
        if (cached != null) {
            applyAvatarBitmap(holder.avatar, cached)
            return
        }
        imageLoader.load(url, avatarPx) { bitmap ->
            if (holder.avatar.tag == avatarKey) applyAvatarBitmap(holder.avatar, bitmap)
        }
    }

    private fun applyAvatarBitmap(view: ImageView, bitmap: Bitmap) {
        view.setPadding(0, 0, 0, 0)
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        view.setImageBitmap(bitmap)
    }

    private fun bindImages(holder: RowHolder, comment: MusicComment) {
        val urls = comment.images
        holder.imagesRow.visibility = if (urls.isEmpty()) View.GONE else View.VISIBLE
        for (index in holder.imageViews.indices) {
            val imageView = holder.imageViews[index]
            val url = urls.getOrNull(index)
            if (url == null) {
                imageView.visibility = View.GONE
                imageView.tag = null
                imageView.setImageDrawable(null)
                continue
            }
            val key = "img|$url|$commentImagePx"
            imageView.visibility = View.VISIBLE
            imageView.tag = key
            imageView.setImageDrawable(null)
            val cached = imageLoader.getCached(url, commentImagePx)
            if (cached != null) {
                imageView.setImageBitmap(cached)
                continue
            }
            imageLoader.load(url, commentImagePx) { bitmap ->
                if (imageView.tag == key) imageView.setImageBitmap(bitmap)
            }
        }
    }
}
