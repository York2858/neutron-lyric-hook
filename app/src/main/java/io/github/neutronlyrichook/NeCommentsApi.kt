package io.github.neutronlyrichook

import org.json.JSONArray
import org.json.JSONObject

/**
 * NetEase Cloud Music search / comment client ported from Lyrico's `NeSource`.
 *
 * Uses NetEase's plain web endpoints (`/api/cloudsearch/pc`, `/api/v2/resource/comments`,
 * `/api/resource/comment/floor/get`) which need no guest-session login or EAPI encryption.
 */
internal class NeCommentsApi {
    /** /api/v2/resource/comments 的翻页游标："<threadId>|<sortType>" -> 下一页 cursor */
    private val commentPageCursor = HashMap<String, String>()

    /** 楼中楼翻页游标： "<threadId>|<commentId>" -> 下一页 time */
    private val commentFloorCursor = HashMap<String, Long>()

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

        /** 网易云评论里的 [xx] 表情（常用子集，取自 LX Music） */
        private val NE_EMOJIS = mapOf(
            "大笑" to "😃", "可爱" to "😊", "憨笑" to "☺️", "色" to "😍", "亲亲" to "😙",
            "惊恐" to "😱", "流泪" to "😭", "呆" to "😳", "哀伤" to "😔", "呲牙" to "😁",
            "吐舌" to "😝", "撇嘴" to "😒", "怒" to "😡", "奸笑" to "😏", "汗" to "😓",
            "痛苦" to "😖", "惶恐" to "😰", "生病" to "😨", "口罩" to "😷", "大哭" to "😂",
            "晕" to "😵", "发怒" to "👿", "开心" to "😄", "鬼脸" to "😜", "皱眉" to "😞",
            "流感" to "😢", "爱心" to "❤️", "心碎" to "💔", "钟情" to "💘", "星星" to "⭐",
            "生气" to "💢", "便便" to "💩", "强" to "👍", "弱" to "👎", "拜" to "🙏",
            "幽灵" to "👻", "钻石" to "💎", "礼物" to "🎁", "蛋糕" to "🎂", "叉" to "❌"
        )
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Referer" to "https://music.163.com/"
    )

    @Synchronized
    fun search(keyword: String, page: Int = 1, pageSize: Int = 20): List<PlatformSong> {
        val offset = (page - 1) * 20
        val form = linkedMapOf(
            "s" to keyword,
            "type" to "1",
            "limit" to pageSize.toString(),
            "offset" to offset.toString(),
            "total" to "true"
        )
        return try {
            val resp = CommentHttp.request(
                url = "https://music.163.com/api/cloudsearch/pc",
                method = "POST",
                headers = baseHeaders(),
                body = CommentHttp.buildForm(form).toByteArray(Charsets.UTF_8),
                contentType = "application/x-www-form-urlencoded"
            )
            if (!resp.isSuccessful) return emptyList()
            val root = JSONObject(resp.text())
            val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
            val result = ArrayList<PlatformSong>(songs.length())
            for (i in 0 until songs.length()) {
                val song = songs.optJSONObject(i) ?: continue
                val artists = song.optJSONArray("ar")
                val artistNames = ArrayList<String>()
                if (artists != null) {
                    for (j in 0 until artists.length()) {
                        val name = artists.optJSONObject(j)?.optString("name", "").orEmpty()
                        if (name.isNotEmpty()) artistNames.add(name)
                    }
                }
                val album = song.optJSONObject("al")
                val albumId = album?.optLong("id", 0L) ?: 0L
                val extras = LinkedHashMap<String, String>()
                if (albumId > 0L) extras["album_id"] = albumId.toString()
                result.add(
                    PlatformSong(
                        id = song.optLong("id", 0L).toString(),
                        title = song.optString("name", ""),
                        artist = artistNames.joinToString("/"),
                        album = album?.optString("name", "").orEmpty(),
                        durationMs = song.optLong("dt", 0L),
                        platform = CommentPlatform.NE,
                        picUrl = album?.optString("picUrl", "").orEmpty(),
                        extras = extras
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun getComments(
        song: PlatformSong,
        page: Int,
        pageSize: Int,
        sort: CommentSort
    ): MusicCommentPage? = loadCommentPage("R_SO_4_${song.id}", page, pageSize, sort, CommentScope.SONG)

    @Synchronized
    fun getAlbumComments(
        song: PlatformSong,
        page: Int,
        pageSize: Int,
        sort: CommentSort
    ): MusicCommentPage? {
        val threadId = albumThreadId(song) ?: return null
        return loadCommentPage(threadId, page, pageSize, sort, CommentScope.ALBUM)
    }

    private fun albumThreadId(song: PlatformSong): String? =
        song.extras["album_id"]?.trim()?.takeIf { it.isNotEmpty() }?.let { "R_AL_3_$it" }

    private fun loadCommentPage(
        rid: String,
        page: Int,
        pageSize: Int,
        sort: CommentSort,
        scope: CommentScope
    ): MusicCommentPage? {
        if (rid.isBlank()) return null
        // 接口的 sortType：1 推荐、2 热门、3 最新
        val sortType = when (sort) {
            CommentSort.RECOMMEND -> 1
            CommentSort.HOT -> 2
            CommentSort.LATEST -> 3
        }
        val cursorKey = "$rid|$sortType"
        val cursor = if (page <= 1) "" else commentPageCursor[cursorKey].orEmpty()
        val params = linkedMapOf(
            "threadId" to rid,
            "pageNo" to page.toString(),
            "pageSize" to pageSize.coerceIn(1, 50).toString(),
            "sortType" to sortType.toString(),
            "cursor" to cursor,
            "showInner" to "true"
        )
        return try {
            val url = "https://music.163.com/api/v2/resource/comments?${CommentHttp.buildQuery(params)}"
            val resp = CommentHttp.request(url = url, method = "GET", headers = baseHeaders())
            if (!resp.isSuccessful) return null
            val root = JSONObject(resp.text())
            if (root.optInt("code", 0) != 200) return null
            val data = root.optJSONObject("data") ?: return null
            val cursorOut = data.optString("cursor", "")
            if (cursorOut.isNotBlank()) commentPageCursor[cursorKey] = cursorOut
            val commentsArr = data.optJSONArray("comments") ?: JSONArray()
            val comments = ArrayList<MusicComment>(commentsArr.length())
            for (i in 0 until commentsArr.length()) {
                val item = commentsArr.optJSONObject(i) ?: continue
                comments.add(parseCommentItem(item, sort == CommentSort.HOT, scope))
            }
            MusicCommentPage(
                comments = comments,
                total = data.optInt("totalCount", 0),
                page = page,
                pageSize = pageSize,
                hasMore = data.optBoolean("hasMore", false)
            )
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun getCommentReplies(
        song: PlatformSong,
        comment: MusicComment,
        page: Int,
        pageSize: Int
    ): List<MusicComment>? = loadFloorComments("R_SO_4_${song.id}", comment, page, pageSize, CommentScope.SONG)

    @Synchronized
    fun getAlbumCommentReplies(
        song: PlatformSong,
        comment: MusicComment,
        page: Int,
        pageSize: Int
    ): List<MusicComment>? {
        val threadId = albumThreadId(song) ?: return null
        return loadFloorComments(threadId, comment, page, pageSize, CommentScope.ALBUM)
    }

    private fun loadFloorComments(
        threadId: String,
        comment: MusicComment,
        page: Int,
        pageSize: Int,
        scope: CommentScope
    ): List<MusicComment>? {
        if (threadId.isBlank()) return null
        val parentCommentId = comment.id.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val cursorKey = "$threadId|${comment.id}"
        val time = if (page <= 1) {
            -1L
        } else {
            commentFloorCursor[cursorKey] ?: return emptyList()
        }
        val params = linkedMapOf(
            "parentCommentId" to parentCommentId.toString(),
            "threadId" to threadId,
            "limit" to pageSize.coerceIn(1, 50).toString(),
            "time" to time.toString()
        )
        return try {
            val url = "https://music.163.com/api/resource/comment/floor/get?${CommentHttp.buildQuery(params)}"
            val resp = CommentHttp.request(url = url, method = "GET", headers = baseHeaders())
            if (!resp.isSuccessful) return null
            val root = JSONObject(resp.text())
            if (root.optInt("code", 0) != 200) return emptyList()
            val data = root.optJSONObject("data") ?: return emptyList()
            val nextTime = data.optLong("time", -1L)
            if (nextTime > 0L) commentFloorCursor[cursorKey] = nextTime
            val commentsArr = data.optJSONArray("comments") ?: return emptyList()
            val result = ArrayList<MusicComment>(commentsArr.length())
            for (i in 0 until commentsArr.length()) {
                val item = commentsArr.optJSONObject(i) ?: continue
                result.add(parseReplyComment(item, parentCommentId, scope))
            }
            result
        } catch (_: Exception) {
            null
        }
    }

    private fun parseCommentItem(item: JSONObject, isHot: Boolean, scope: CommentScope): MusicComment {
        val user = item.optJSONObject("user")
        val ipLocation = item.optJSONObject("ipLocation")
        val commentId = item.optLong("commentId", 0L)
        val time = item.optLong("time", 0L)
        val userId = user?.optLong("userId", 0L) ?: 0L
        val fallbackId = "${userId}_${commentId}_$time"
        val beReplied = item.optJSONArray("beReplied")
        val quotedItem = if (beReplied != null && beReplied.length() > 0) beReplied.optJSONObject(0) else null
        return MusicComment(
            id = if (commentId != 0L) commentId.toString() else fallbackId,
            userName = user?.optString("nickname", "").orEmpty(),
            avatarUrl = user?.optString("avatarUrl", "").orEmpty(),
            content = applyNeEmoji(item.optString("content", "")).trim(),
            likedCount = item.optInt("likedCount", 0),
            timeMillis = time,
            location = ipLocation?.optString("location", "").orEmpty(),
            replyNum = maxOf(item.optInt("replyCount", 0), floorReplyCount(item.optJSONObject("showFloorComment"))),
            isHot = isHot,
            source = CommentPlatform.NE,
            scope = scope,
            quoted = quotedItem?.let { quoted ->
                val qUser = quoted.optJSONObject("user")
                MusicComment(
                    id = "q_${quoted.optLong("commentId", 0L)}",
                    userName = qUser?.optString("nickname", "").orEmpty(),
                    avatarUrl = qUser?.optString("avatarUrl", "").orEmpty(),
                    content = applyNeEmoji(quoted.optString("content", "")).trim(),
                    likedCount = quoted.optInt("likedCount", 0),
                    timeMillis = quoted.optLong("time", 0L),
                    location = quoted.optJSONObject("ipLocation")?.optString("location", "").orEmpty(),
                    source = CommentPlatform.NE,
                    scope = scope
                )
            }
        )
    }

    private fun parseReplyComment(item: JSONObject, parentCommentId: Long, scope: CommentScope): MusicComment {
        val beReplied = item.optJSONArray("beReplied")
        val targetId = if (beReplied != null && beReplied.length() > 0) {
            beReplied.optJSONObject(0)?.optLong("commentId", 0L) ?: 0L
        } else {
            0L
        }
        val reply = parseCommentItem(item, isHot = false, scope = scope)
        return reply.copy(
            replyNum = 0,
            quoted = if (targetId == parentCommentId) null else reply.quoted
        )
    }

    private fun floorReplyCount(showFloorComment: JSONObject?): Int {
        val raw = showFloorComment?.opt("replyCount") ?: return 0
        return when (raw) {
            is Number -> raw.toInt()
            else -> raw.toString().trim().toIntOrNull() ?: 0
        }
    }

    private fun applyNeEmoji(text: String): String {
        if (text.isEmpty() || '[' !in text) return text
        var result = text
        NE_EMOJIS.forEach { (code, emoji) -> result = result.replace("[$code]", emoji) }
        return result
    }
}
