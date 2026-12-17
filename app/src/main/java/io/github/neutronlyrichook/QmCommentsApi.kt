package io.github.neutronlyrichook

import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * QQ Music search / comment client ported from Lyrico's `QmSource`.
 * Legacy fcg comment endpoint for newest/album lists, musicu endpoints for hot/recommend/replies.
 */
internal class QmCommentsApi {
    private val replyCursor = HashMap<String, Pair<String, String>>()
    private val albumIdCache = HashMap<String, String>()
    private val albumTotalCache = HashMap<String, Int>()

    companion object {
        private const val MUSICU_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        private const val LEGACY_COMMENT_URL = "https://c.y.qq.com/base/fcgi-bin/fcg_global_comment_h5.fcg"
        private const val ALBUM_INFO_URL = "https://i.y.qq.com/v8/fcg-bin/fcg_v8_album_info_cp.fcg"
        private const val MODULE_COMMENT_READ = "music.globalComment.CommentRead"
        private const val METHOD_HOT_COMMENTS = "GetHotCommentList"
        private const val METHOD_RECOMMEND_COMMENTS = "GetRecCommentList"
        private const val METHOD_REPLY_COMMENTS = "GetReplyCommentList"
        private const val REPLY_RANK_BY_TIME = 0
        private const val MAX_REPLY_PAGE_SIZE = 50

        private val SEARCH_COMM = linkedMapOf(
            "ct" to "11",
            "cv" to "1003006",
            "v" to "1003006",
            "os_ver" to "15",
            "phonetype" to "24122RKC7C",
            "tmeAppID" to "qqmusiclight",
            "nettype" to "NETWORK_WIFI"
        )

        private val COMMENT_COMM = linkedMapOf(
            "cv" to "4747474",
            "ct" to "24",
            "format" to "json",
            "inCharset" to "utf-8",
            "outCharset" to "utf-8",
            "notice" to "0",
            "platform" to "yqq.json",
            "needNewCode" to "1",
            "uin" to "0"
        )

        private val QM_EMOJI_REGEX = Regex("\\[em\\](e\\d+)\\[/em\\]")
        private val QM_EMOJIS = mapOf(
            "e400846" to "😘", "e400874" to "😴", "e400825" to "😃", "e400847" to "😙",
            "e400835" to "😍", "e400873" to "😳", "e400836" to "😎", "e400867" to "😭",
            "e400832" to "😊", "e400837" to "😏", "e400831" to "😉", "e400855" to "😡",
            "e400823" to "😄", "e400862" to "😨", "e400844" to "😖", "e400841" to "😓",
            "e400828" to "😆", "e400833" to "😋", "e400824" to "😂", "e400343" to "🐷",
            "e401236" to "❤️", "e400622" to "💔", "e400408" to "👍", "e400414" to "👎",
            "e400932" to "🙏", "e400644" to "💪", "e400185" to "🎁", "e400198" to "🎉",
            "e401685" to "⚡", "e400631" to "💝", "e400768" to "🔥", "e400432" to "👑"
        )
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to "okhttp/3.14.9",
        "Referer" to "https://y.qq.com/"
    )

    private fun mapToJson(map: Map<String, String>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        return obj
    }

    private fun postMusicu(body: JSONObject): String? {
        val resp = CommentHttp.request(
            url = MUSICU_URL,
            method = "POST",
            headers = baseHeaders(),
            body = body.toString().toByteArray(Charsets.UTF_8),
            contentType = "application/json"
        )
        if (!resp.isSuccessful) return null
        return resp.text()
    }

    @Synchronized
    fun search(keyword: String, page: Int = 1, pageSize: Int = 20): List<PlatformSong> {
        val primary = searchMusicu(keyword, page, pageSize)
        if (primary.isNotEmpty()) return primary
        // musicu 搜索接口当前经常返回空 item_song，退回 smartbox 联想接口并补全歌曲详情。
        if (page > 1) return emptyList()
        return searchSmartbox(keyword)
    }

    private fun searchMusicu(keyword: String, page: Int, pageSize: Int): List<PlatformSong> {
        val param = JSONObject()
            .put("search_id", Random.nextLong(10000000000000000L, 90000000000000000L).toString())
            .put("remoteplace", "search.android.keyboard")
            .put("query", keyword)
            .put("search_type", 0)
            .put("num_per_page", pageSize)
            .put("page_num", page)
            .put("highlight", 0)
            .put("nqc_flag", 0)
            .put("page_id", 1)
            .put("grp", 1)
        val module = JSONObject()
            .put("method", "DoSearchForQQMusicLite")
            .put("module", "music.search.SearchCgiService")
            .put("param", param)
        val body = JSONObject()
            .put("comm", mapToJson(SEARCH_COMM))
            .put("req_0", module)
        return try {
            val raw = postMusicu(body) ?: return emptyList()
            val root = JSONObject(raw)
            val songs = root.optJSONObject("req_0")?.optJSONObject("data")
                ?.optJSONObject("body")?.optJSONArray("item_song")
                ?: return emptyList()
            val result = ArrayList<PlatformSong>(songs.length())
            for (i in 0 until songs.length()) {
                val item = songs.optJSONObject(i) ?: continue
                val singers = item.optJSONArray("singer")
                val names = ArrayList<String>()
                if (singers != null) {
                    for (j in 0 until singers.length()) {
                        val name = singers.optJSONObject(j)?.optString("name", "").orEmpty()
                        if (name.isNotEmpty()) names.add(name)
                    }
                }
                val album = item.optJSONObject("album")
                val albumName = album?.optString("name", "").orEmpty()
                val albumMid = album?.optString("mid", "").orEmpty()
                val picUrl = if (albumName.isNotEmpty()) {
                    "https://y.gtimg.cn/music/photo_new/T002R1200x1200M000${albumMid}.jpg"
                } else {
                    ""
                }
                val extras = LinkedHashMap<String, String>()
                if (albumMid.isNotBlank()) extras["album_mid"] = albumMid
                result.add(
                    PlatformSong(
                        id = item.optString("id", ""),
                        title = item.optString("title", ""),
                        artist = names.joinToString("/"),
                        album = albumName,
                        durationMs = item.optLong("interval", 0L) * 1000L,
                        platform = CommentPlatform.QM,
                        picUrl = picUrl,
                        extras = extras
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun searchSmartbox(keyword: String): List<PlatformSong> {
        return try {
            val url = "https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg?format=json&inCharset=utf-8&outCharset=utf-8" +
                "&key=${CommentHttp.encode(keyword)}&g_tk=5381&loginUin=0&hostUin=0&notice=0&platform=yqq.json&needNewCode=0"
            val resp = CommentHttp.request(url = url, method = "GET", headers = baseHeaders())
            if (!resp.isSuccessful) return emptyList()
            val items = JSONObject(resp.text()).optJSONObject("data")
                ?.optJSONObject("song")?.optJSONArray("itemlist") ?: return emptyList()
            val result = ArrayList<PlatformSong>()
            val count = minOf(items.length(), 10)
            for (i in 0 until count) {
                val item = items.optJSONObject(i) ?: continue
                val mid = item.optString("mid", "")
                val id = item.optString("id", "")
                val name = item.optString("name", "")
                val singer = item.optString("singer", "")
                if (id.isBlank() && mid.isBlank()) continue
                val detail = if (mid.isNotBlank()) fetchSongDetail(mid) else null
                val albumMid = detail?.albumMid.orEmpty()
                val extras = LinkedHashMap<String, String>()
                if (albumMid.isNotBlank()) extras["album_mid"] = albumMid
                result.add(
                    PlatformSong(
                        id = detail?.id?.takeIf { it.isNotBlank() } ?: id,
                        title = detail?.title?.takeIf { it.isNotBlank() } ?: name,
                        artist = detail?.artist?.takeIf { it.isNotBlank() } ?: singer,
                        album = detail?.album.orEmpty(),
                        durationMs = detail?.durationMs ?: 0L,
                        platform = CommentPlatform.QM,
                        picUrl = if (albumMid.isNotBlank()) {
                            "https://y.gtimg.cn/music/photo_new/T002R1200x1200M000$albumMid.jpg"
                        } else {
                            ""
                        },
                        extras = extras
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private data class QmSongDetail(
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val albumMid: String,
        val durationMs: Long
    )

    private fun fetchSongDetail(mid: String): QmSongDetail? {
        return try {
            val param = JSONObject()
                .put("song_type", 0)
                .put("song_mid", mid)
                .put("song_id", 0)
            val req = JSONObject()
                .put("method", "get_song_detail_yqq")
                .put("module", "music.pf_song_detail_svr")
                .put("param", param)
            val body = JSONObject()
                .put("comm", JSONObject().put("ct", 24).put("cv", 0))
                .put("req_1", req)
            val raw = postMusicu(body) ?: return null
            val info = JSONObject(raw).optJSONObject("req_1")
                ?.optJSONObject("data")?.optJSONObject("track_info") ?: return null
            val singers = info.optJSONArray("singer")
            val names = ArrayList<String>()
            if (singers != null) {
                for (i in 0 until singers.length()) {
                    val name = singers.optJSONObject(i)?.optString("name", "").orEmpty()
                    if (name.isNotEmpty()) names.add(name)
                }
            }
            val album = info.optJSONObject("album")
            QmSongDetail(
                id = info.opt("id")?.toString().orEmpty(),
                title = info.optString("title", ""),
                artist = names.joinToString("/"),
                album = album?.optString("name", "").orEmpty(),
                albumMid = album?.optString("mid", "").orEmpty(),
                durationMs = info.optLong("interval", 0L) * 1000L
            )
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun getComments(
        song: PlatformSong,
        page: Int,
        pageSize: Int,
        sort: CommentSort
    ): MusicCommentPage? {
        if (song.id.isBlank() || song.id == "0") return null
        return try {
            // 旧接口的 commenttotal 才是整首歌的评论总数；musicu 列表接口的 Total 只是那个列表的条数
            val legacyPage = runCatching {
                getLegacyCommentsPage(song.id, page, pageSize, scope = CommentScope.SONG)
            }.getOrNull()
            if (sort == CommentSort.LATEST) return legacyPage

            val totalOverride = legacyPage?.total ?: 0
            val method = if (sort == CommentSort.RECOMMEND) METHOD_RECOMMEND_COMMENTS else METHOD_HOT_COMMENTS
            runCatching {
                getMusicuCommentsPage(method, song.id, page, pageSize, totalOverride, CommentScope.SONG)
            }.getOrNull() ?: legacyPage
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun getAlbumComments(
        song: PlatformSong,
        page: Int,
        pageSize: Int,
        sort: CommentSort
    ): MusicCommentPage? {
        val albumMid = song.extras["album_mid"].orEmpty()
        if (albumMid.isBlank()) return null
        val albumId = resolveAlbumId(albumMid) ?: return null
        return try {
            if (sort == CommentSort.LATEST) {
                return getLegacyCommentsPage(
                    albumId, page, pageSize, biztype = 2, cmd = 8, scope = CommentScope.ALBUM
                )
            }
            val total = albumTotalCache[albumId] ?: runCatching {
                getLegacyCommentsPage(
                    albumId, 1, pageSize, biztype = 2, cmd = 8, scope = CommentScope.ALBUM
                )
            }.getOrNull()?.total?.takeIf { it > 0 }?.also { albumTotalCache[albumId] = it }

            runCatching {
                getLegacyCommentsPage(
                    albumId, page, pageSize, biztype = 2, cmd = 9,
                    isHot = true, totalOverride = total, scope = CommentScope.ALBUM
                )
            }.getOrNull()
                ?: getLegacyCommentsPage(
                    albumId, page, pageSize, biztype = 2, cmd = 8,
                    totalOverride = total, scope = CommentScope.ALBUM
                )
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveAlbumId(albumMid: String): String? {
        albumIdCache[albumMid]?.let { return it }
        return runCatching {
            val url = "$ALBUM_INFO_URL?albummid=${CommentHttp.encode(albumMid)}&format=json"
            val resp = CommentHttp.request(url = url, method = "GET", headers = baseHeaders())
            if (!resp.isSuccessful) return@runCatching null
            val id = JSONObject(resp.text()).optJSONObject("data")?.opt("id")
            if (id == null || id === JSONObject.NULL) null else id.toString().trim().takeIf { it.isNotEmpty() }
        }.getOrNull()?.also { albumIdCache[albumMid] = it }
    }

    private fun getLegacyCommentsPage(
        targetId: String,
        page: Int,
        pageSize: Int,
        biztype: Int = 1,
        cmd: Int = 8,
        isHot: Boolean = false,
        totalOverride: Int? = null,
        scope: CommentScope
    ): MusicCommentPage? {
        val fields = linkedMapOf(
            "uin" to "0",
            "format" to "json",
            "cid" to "205360772",
            "reqtype" to "2",
            "biztype" to biztype.toString(),
            "topid" to targetId,
            "cmd" to cmd.toString(),
            "needmusiccrit" to "1",
            "pagenum" to (page - 1).toString(),
            "pagesize" to pageSize.toString()
        )
        return try {
            val resp = CommentHttp.request(
                url = LEGACY_COMMENT_URL,
                method = "POST",
                headers = baseHeaders(),
                body = CommentHttp.buildForm(fields).toByteArray(Charsets.UTF_8),
                contentType = "application/x-www-form-urlencoded"
            )
            if (!resp.isSuccessful) return null
            val root = JSONObject(resp.text())
            if (root.optInt("code", -1) != 0) return null
            val comment = root.optJSONObject("comment") ?: root.optJSONObject("hot_comment") ?: return null
            val rawTotal = comment.optInt("commenttotal", 0)
            val list = comment.optJSONArray("commentlist") ?: JSONArray()
            val comments = ArrayList<MusicComment>(list.length())
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                comments.add(legacyToMusicComment(item, isHot, scope))
            }
            MusicCommentPage(
                comments = comments,
                total = totalOverride ?: rawTotal,
                page = page,
                pageSize = pageSize,
                hasMore = page * pageSize < rawTotal
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun getMusicuCommentsPage(
        method: String,
        songId: String,
        page: Int,
        pageSize: Int,
        totalOverride: Int,
        scope: CommentScope
    ): MusicCommentPage? {
        val isRecommend = method == METHOD_RECOMMEND_COMMENTS
        val param = JSONObject()
            .put("BizType", 1)
            .put("BizId", songId)
            .put("LastCommentSeqNo", "")
            .put("PageSize", pageSize)
            .put("PageNum", page - 1)
            .put("PicEnable", 1)
        if (isRecommend) {
            param.put("Flag", 1).put("CmListUIVer", 1).put("AudioEnable", 1)
        } else {
            param.put("HotType", 1).put("WithAirborne", 0)
        }
        val req = JSONObject()
            .put("method", method)
            .put("module", MODULE_COMMENT_READ)
            .put("param", param)
        val body = JSONObject()
            .put("comm", mapToJson(COMMENT_COMM))
            .put("req", req)
        return try {
            val raw = postMusicu(body) ?: return null
            val reqObj = JSONObject(raw).optJSONObject("req") ?: return null
            if (reqObj.optInt("code", 0) != 0) return null
            val commentList = reqObj.optJSONObject("data")?.optJSONObject("CommentList") ?: return null
            val listTotal = commentList.optInt("Total", 0)
            val arr = commentList.optJSONArray("Comments") ?: JSONArray()
            val comments = ArrayList<MusicComment>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                comments.add(hotToMusicComment(item, isHot = !isRecommend, scope = scope))
            }
            MusicCommentPage(
                comments = comments,
                total = if (totalOverride > 0) totalOverride else listTotal,
                page = page,
                pageSize = pageSize,
                // 推荐列表的 Total 恒为 0，只能按「这一页是否满页」判断还有没有下一页
                hasMore = if (listTotal > 0) page * pageSize < listTotal else comments.size >= pageSize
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
    ): List<MusicComment>? = loadReplies(comment, page, pageSize, CommentScope.SONG)

    @Synchronized
    fun getAlbumCommentReplies(
        song: PlatformSong,
        comment: MusicComment,
        page: Int,
        pageSize: Int
    ): List<MusicComment>? = loadReplies(comment, page, pageSize, CommentScope.ALBUM)

    private fun loadReplies(
        comment: MusicComment,
        page: Int,
        pageSize: Int,
        scope: CommentScope
    ): List<MusicComment>? {
        val rootCmId = comment.id.trim()
        if (rootCmId.isBlank()) return null
        val (lastSeqNo, lastRankScore) = if (page <= 1) {
            "" to ""
        } else {
            replyCursor[rootCmId] ?: return emptyList()
        }
        val param = JSONObject()
            .put("RootCmId", rootCmId)
            .put("LastCommentSeqNo", lastSeqNo)
            .put("LastRankScore", lastRankScore)
            .put("RankType", REPLY_RANK_BY_TIME)
            .put("PageSize", pageSize.coerceIn(1, MAX_REPLY_PAGE_SIZE))
            .put("PageNum", 0)
            .put("PicEnable", 1)
        val req = JSONObject()
            .put("method", METHOD_REPLY_COMMENTS)
            .put("module", MODULE_COMMENT_READ)
            .put("param", param)
        val body = JSONObject()
            .put("comm", mapToJson(COMMENT_COMM))
            .put("req", req)
        return try {
            val raw = postMusicu(body) ?: return null
            val reqObj = JSONObject(raw).optJSONObject("req") ?: return null
            if (reqObj.optInt("code", 0) != 0) return null
            val arr = reqObj.optJSONObject("data")?.optJSONObject("CommentList")
                ?.optJSONArray("Comments") ?: return emptyList()
            val replies = ArrayList<MusicComment>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                replies.add(hotToReplyComment(item, scope))
            }
            val last = arr.optJSONObject(arr.length() - 1)
            if (last != null) {
                replyCursor[rootCmId] = last.optString("SeqNo", "") to last.optString("RankScore", "")
            }
            replies
        } catch (_: Exception) {
            null
        }
    }

    private fun legacyToMusicComment(item: JSONObject, isHot: Boolean, scope: CommentScope): MusicComment {
        val middle = item.optJSONArray("middlecommentcontent")
        val nested = ArrayList<MusicComment>()
        if (middle != null) {
            for (i in 0 until middle.length()) {
                middle.optJSONObject(i)?.let { nested.add(legacyToReplyComment(it, scope)) }
            }
        }
        val commentId = item.optString("commentid", "")
        val rootId = item.optString("rootcommentid", "")
        val time = item.optLong("time", 0L)
        return MusicComment(
            id = commentId.ifBlank { "${rootId}_$time" },
            userName = item.optString("rootcommentnick", "").trim().removePrefix("@"),
            avatarUrl = item.optString("avatarurl", ""),
            content = applyQmEmoji(item.optString("rootcommentcontent", "")),
            likedCount = item.optInt("praisenum", 0),
            timeMillis = time.toQmMillis(),
            replyNum = nested.size,
            isHot = isHot,
            source = CommentPlatform.QM,
            scope = scope,
            replies = nested
        )
    }

    private fun legacyToReplyComment(item: JSONObject, scope: CommentScope): MusicComment {
        val nick = item.optString("rootcommentnick", "")
        val content = item.optString("rootcommentcontent", "")
        val subContent = item.optString("subcommentcontent", "")
        val replyNick = item.optString("replynick", "").trim().removePrefix("@")
        val repliedNick = item.optString("replyednick", "").trim().removePrefix("@")
        val author = replyNick.ifBlank { nick.trim().removePrefix("@") }
        val text = applyQmEmoji(subContent.ifBlank { content })
        return MusicComment(
            id = item.optString("subcommentid", "").ifBlank { item.optString("commentid", "") },
            userName = author,
            avatarUrl = item.optString("avatarurl", ""),
            content = if (repliedNick.isNotBlank() && repliedNick != author) "回复 $repliedNick：$text" else text,
            likedCount = item.optInt("praisenum", 0),
            source = CommentPlatform.QM,
            scope = scope
        )
    }

    private fun hotToMusicComment(item: JSONObject, isHot: Boolean, scope: CommentScope): MusicComment {
        val sub = item.optJSONArray("SubComments")
        val nested = ArrayList<MusicComment>()
        if (sub != null) {
            for (i in 0 until sub.length()) {
                sub.optJSONObject(i)?.let { nested.add(hotToReplyComment(it, scope)) }
            }
        }
        val cmId = item.optString("CmId", "")
        val seqNo = item.optString("SeqNo", "")
        val pubTime = item.optLong("PubTime", 0L)
        val replyCount = item.optInt("ReplyCnt", 0)
        return MusicComment(
            id = cmId.ifBlank { "${seqNo}_$pubTime" },
            userName = item.optString("Nick", "").trim().removePrefix("@"),
            avatarUrl = item.optString("Avatar", ""),
            content = applyQmEmoji(item.optString("Content", "")),
            likedCount = item.optInt("PraiseNum", 0),
            timeMillis = pubTime.toQmMillis(),
            location = item.optString("Location", ""),
            replyNum = if (replyCount > 0) replyCount else nested.size,
            isHot = isHot,
            source = CommentPlatform.QM,
            scope = scope,
            replies = nested
        )
    }

    private fun hotToReplyComment(item: JSONObject, scope: CommentScope): MusicComment {
        val cmId = item.optString("CmId", "")
        val seqNo = item.optString("SeqNo", "")
        val pubTime = item.optLong("PubTime", 0L)
        return MusicComment(
            id = cmId.ifBlank { "r_${seqNo}_$pubTime" },
            userName = item.optString("Nick", "").trim().removePrefix("@"),
            avatarUrl = item.optString("Avatar", ""),
            content = applyQmEmoji(item.optString("Content", "")),
            likedCount = item.optInt("PraiseNum", 0),
            timeMillis = pubTime.toQmMillis(),
            location = item.optString("Location", ""),
            source = CommentPlatform.QM,
            scope = scope
        )
    }

    /** QQ 评论时间为秒；不足 10 位视为无效 */
    private fun Long.toQmMillis(): Long = if (toString().length >= 10) this * 1000 else 0L

    private fun applyQmEmoji(text: String): String {
        if (text.isEmpty() || !text.contains("[em]")) return text
        val replaced = QM_EMOJI_REGEX.replace(text) { match ->
            QM_EMOJIS[match.groupValues[1]] ?: match.value
        }
        return replaced.replace("\\n", "\n")
    }
}
