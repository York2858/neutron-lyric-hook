package io.github.neutronlyrichook

/**
 * Comment page models ported from the Lyrico project's lyric library
 * (`com.lonx.lyrics.model.comment`) and adapted to this module's dependency-free stack.
 */
internal enum class CommentPlatform(val label: String) {
    NE("网易云音乐"),
    QM("QQ音乐"),
    KG("酷狗音乐")
}

internal enum class CommentSort(val label: String) {
    HOT("热门评论"),
    RECOMMEND("推荐评论"),
    LATEST("最新评论")
}

internal enum class CommentScope(val label: String) {
    SONG("歌曲"),
    ALBUM("专辑")
}

/** A platform song matched from the local track for comment fetching. */
internal data class PlatformSong(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val platform: CommentPlatform,
    val picUrl: String = "",
    val extras: Map<String, String> = emptyMap()
)

internal data class MusicComment(
    val id: String,
    val userName: String,
    val avatarUrl: String = "",
    val content: String,
    val likedCount: Int = 0,
    val timeMillis: Long = 0L,
    val location: String = "",
    val images: List<String> = emptyList(),
    val replyNum: Int = 0,
    val isHot: Boolean = false,
    val source: CommentPlatform? = null,
    val scope: CommentScope? = null,
    val replies: List<MusicComment> = emptyList(),
    val quoted: MusicComment? = null
) {
    val key: String get() = "${source?.name}|${scope?.name}|$id"
}

internal data class MusicCommentPage(
    val comments: List<MusicComment>,
    val total: Int,
    val page: Int,
    val pageSize: Int,
    val hasMore: Boolean
)
