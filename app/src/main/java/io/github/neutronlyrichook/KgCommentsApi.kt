package io.github.neutronlyrichook

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Kugou search / comment client ported from Lyrico's `KgSource`.
 * Handles the different sign salt for rank (song) comments vs the gateway (album) comments.
 */
internal class KgCommentsApi {
    private val deviceMid = CommentHttp.md5Hex(System.currentTimeMillis().toString())
    private var dfid: String? = null

    companion object {
        private const val SALT = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA"
        private const val COMMENT_CODE = "fc4be23b4e972707f36b8a828a93ba8a"
        private const val COMMENT_MID = "16249512204336365674023395779019"
        private const val ALBUM_COMMENT_CODE = "94f1792ced1df89aa68a7939eaf2efca"
        private const val ALBUM_COMMENT_APPID = "1005"
        private const val ALBUM_COMMENT_CLIENTVER = "20489"
        private const val ALBUM_COMMENT_SALT = "OIlwieks28dk2k092lksi2UIkp"
        private val KG_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }

    private fun kgHeaders(isSearch: Boolean): MutableMap<String, String> {
        val module = if (isSearch) "SearchSong" else "Lyric"
        return linkedMapOf(
            "User-Agent" to "Android14-1070-11070-201-0-$module-wifi",
            "KG-Rec" to "1",
            "KG-RC" to "1",
            "KG-CLIENTTIMEMS" to System.currentTimeMillis().toString()
        )
    }

    private fun buildSignedParams(customParams: Map<String, String>): Map<String, String> {
        val currentTime = System.currentTimeMillis()
        val baseParams = linkedMapOf(
            "userid" to "0",
            "appid" to "3116",
            "token" to "",
            "clienttime" to (currentTime / 1000).toString(),
            "iscorrection" to "1",
            "uuid" to "-",
            "mid" to deviceMid,
            "dfid" to "-",
            "clientver" to "11070",
            "platform" to "AndroidFilter"
        )
        baseParams.putAll(customParams)
        val sortedString = baseParams.toSortedMap().entries.joinToString("") { "${it.key}=${it.value}" }
        baseParams["signature"] = CommentHttp.md5Hex("$SALT$sortedString$SALT")
        return baseParams
    }

    private fun signCommentParams(params: String): String {
        val joined = params.split("&").sorted().joinToString("")
        return CommentHttp.md5Hex("$ALBUM_COMMENT_SALT$joined$ALBUM_COMMENT_SALT")
    }

    @Synchronized
    fun search(keyword: String, page: Int = 1, pageSize: Int = 20): List<PlatformSong> {
        val signedParams = buildSignedParams(
            mapOf(
                "keyword" to keyword,
                "page" to page.toString(),
                "pagesize" to pageSize.toString()
            )
        )
        val url = "http://complexsearch.kugou.com/v2/search/song?${CommentHttp.buildQuery(signedParams)}"
        val headers = kgHeaders(isSearch = true).apply { put("x-router", "complexsearch.kugou.com") }
        return try {
            val resp = CommentHttp.request(url = url, method = "GET", headers = headers)
            if (!resp.isSuccessful) return emptyList()
            val root = JSONObject(resp.text())
            if (root.optInt("error_code", 0) != 0) return emptyList()
            val lists = root.optJSONObject("data")?.optJSONArray("lists") ?: return emptyList()
            val result = ArrayList<PlatformSong>(lists.length())
            for (i in 0 until lists.length()) {
                val item = lists.optJSONObject(i) ?: continue
                val singers = item.optJSONArray("Singers")
                val names = ArrayList<String>()
                if (singers != null) {
                    for (j in 0 until singers.length()) {
                        val name = singers.optJSONObject(j)?.optString("name", "").orEmpty()
                        if (name.isNotEmpty()) names.add(name)
                    }
                }
                val rawPic = item.optString("Image", "")
                val extras = LinkedHashMap<String, String>()
                extras["hash"] = item.optString("FileHash", "")
                jStr(item, "AlbumID").takeIf { it.isNotBlank() }?.let { extras["album_id"] = it }
                jStr(item, "Audioid").takeIf { it.isNotBlank() }?.let { extras["audio_id"] = it }
                result.add(
                    PlatformSong(
                        id = jStr(item, "ID"),
                        title = item.optString("SongName", ""),
                        artist = names.joinToString("/"),
                        album = item.optString("AlbumName", ""),
                        durationMs = item.optLong("Duration", 0L) * 1000L,
                        platform = CommentPlatform.KG,
                        picUrl = if (rawPic.isNotBlank()) rawPic.replace("{size}", "4096") else "",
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
    ): MusicCommentPage? {
        val hash = song.extras["hash"].orEmpty()
        if (hash.isBlank()) return null
        return try {
            val currentPage = page.coerceAtLeast(1)
            val paramsString = buildString {
                append("dfid=0")
                append("&mid=$COMMENT_MID")
                append("&clienttime=${System.currentTimeMillis()}")
                append("&uuid=0")
                append("&extdata=$hash")
                append("&appid=1005")
                append("&code=$COMMENT_CODE")
                append("&schash=$hash")
                append("&clientver=11409")
                append("&p=$currentPage")
                append("&clienttoken=")
                append("&pagesize=$pageSize")
                append("&ver=10")
                append("&kugouid=0")
            }
            val signature = signCommentParams(paramsString)
            val params = LinkedHashMap<String, String>()
            for (part in paramsString.split("&")) {
                val index = part.indexOf('=')
                if (index > 0) params[part.substring(0, index)] = part.substring(index + 1)
            }
            val baseUrl = if (sort == CommentSort.HOT) {
                "http://m.comment.service.kugou.com/r/v1/rank/topliked"
            } else {
                "http://m.comment.service.kugou.com/r/v1/rank/newest"
            }
            val url = "$baseUrl?${CommentHttp.buildQuery(params)}&signature=$signature"
            val resp = CommentHttp.request(url = url, method = "GET", headers = kgHeaders(isSearch = false))
            if (!resp.isSuccessful) return null
            val root = JSONObject(resp.text())
            if (root.optInt("err_code", 0) != 0 && root.optInt("errcode", 0) != 0) return null
            val items = toCommentItems(root.opt("list"))
            val total = jInt(root.opt("count"))
            MusicCommentPage(
                comments = items.map { kgToMusicComment(it, sort == CommentSort.HOT, CommentScope.SONG) },
                total = total,
                page = currentPage,
                pageSize = pageSize,
                hasMore = items.isNotEmpty() && (total <= 0 || currentPage * pageSize < total)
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
    ): List<MusicComment>? {
        val audioId = song.extras["audio_id"].orEmpty()
        if (audioId.isBlank() || comment.id.isBlank()) return null
        return try {
            val params = linkedMapOf(
                "r" to "commentsv2/getReplyWithLike",
                "code" to COMMENT_CODE,
                "p" to page.coerceAtLeast(1).toString(),
                "pagesize" to pageSize.coerceAtLeast(1).toString(),
                "ver" to "1.01",
                "clientver" to "8373",
                "kugouid" to "687373022",
                "need_show_image" to "1",
                "appid" to "1001",
                "childrenid" to audioId,
                "tid" to comment.id
            )
            val url = "http://comment.service.kugou.com/index.php?${CommentHttp.buildQuery(params)}"
            val resp = CommentHttp.request(url = url, method = "GET", headers = kgHeaders(isSearch = false))
            if (!resp.isSuccessful) return null
            val root = JSONObject(resp.text())
            if (root.optInt("err_code", 0) != 0 && root.optInt("errcode", 0) != 0) return null
            toCommentItems(root.opt("list"))
                .map { kgToMusicComment(it, isHot = false, scope = CommentScope.SONG) }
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
        val albumId = song.extras["album_id"].orEmpty()
        if (albumId.isBlank()) return null
        return try {
            val currentPage = page.coerceAtLeast(1)
            val (params, headers) = buildAlbumCommentRequest(
                linkedMapOf(
                    "childrenid" to albumId,
                    "need_show_image" to "1",
                    "p" to currentPage.toString(),
                    "pagesize" to pageSize.toString(),
                    "show_classify" to "1",
                    "show_hotword_list" to "1",
                    "code" to ALBUM_COMMENT_CODE
                )
            )
            val url = "https://gateway.kugou.com/m.comment.service/v1/cmtlist?${CommentHttp.buildQuery(params)}"
            val resp = CommentHttp.request(
                url = url,
                method = "POST",
                headers = headers,
                body = ByteArray(0)
            )
            if (!resp.isSuccessful) return null
            val root = JSONObject(resp.text())
            if (root.optInt("err_code", 0) != 0 && root.optInt("errcode", 0) != 0) return null
            val items = toCommentItems(root.opt("list")).ifEmpty { toCommentItems(root.opt("weightList")) }
            val total = jInt(root.opt("count"))
            MusicCommentPage(
                comments = items.map { kgToMusicComment(it, isHot = true, scope = CommentScope.ALBUM) },
                total = total,
                page = currentPage,
                pageSize = pageSize,
                hasMore = items.isNotEmpty() && (total <= 0 || currentPage * pageSize < total)
            )
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun getAlbumCommentReplies(
        song: PlatformSong,
        comment: MusicComment,
        page: Int,
        pageSize: Int
    ): List<MusicComment>? {
        val albumId = song.extras["album_id"].orEmpty()
        if (albumId.isBlank() || comment.id.isBlank()) return null
        return try {
            val (params, headers) = buildAlbumCommentRequest(
                linkedMapOf(
                    "childrenid" to albumId,
                    "need_show_image" to "1",
                    "p" to page.coerceAtLeast(1).toString(),
                    "pagesize" to pageSize.coerceAtLeast(1).toString(),
                    "show_classify" to "1",
                    "show_hotword_list" to "1",
                    "code" to ALBUM_COMMENT_CODE,
                    "tid" to comment.id
                )
            )
            val url = "https://gateway.kugou.com/m.comment.service/v1/hot_replylist?${CommentHttp.buildQuery(params)}"
            val resp = CommentHttp.request(
                url = url,
                method = "POST",
                headers = headers,
                body = ByteArray(0)
            )
            if (!resp.isSuccessful) return null
            val root = JSONObject(resp.text())
            if (root.optInt("err_code", 0) != 0 && root.optInt("errcode", 0) != 0) return null
            toCommentItems(root.opt("list"))
                .map { kgToMusicComment(it, isHot = false, scope = CommentScope.ALBUM) }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveDfid(): String {
        val cached = dfid
        if (!cached.isNullOrEmpty() && cached != "-") return cached
        val params = linkedMapOf(
            "appid" to "1014",
            "platid" to "4",
            "mid" to deviceMid
        )
        val sortedValues = params.values.filter { it.isNotEmpty() }.sorted().joinToString("")
        params["signature"] = CommentHttp.md5Hex("1014${sortedValues}1014")
        val body = CommentHttp.base64NoWrap("{\"uuid\":\"\"}".toByteArray(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        val url = "https://userservice.kugou.com/risk/v1/r_register_dev?${CommentHttp.buildQuery(params)}"
        val result = try {
            val resp = CommentHttp.request(
                url = url,
                method = "POST",
                headers = kgHeaders(isSearch = false),
                body = body,
                contentType = "text/plain"
            )
            if (resp.isSuccessful) {
                val root = JSONObject(resp.text())
                if (root.optInt("error_code", 0) == 0) {
                    root.optJSONObject("data")?.optString("dfid", "").orEmpty().ifBlank { "-" }
                } else {
                    "-"
                }
            } else {
                "-"
            }
        } catch (_: Exception) {
            "-"
        }
        dfid = result
        return result
    }

    private fun buildAlbumCommentRequest(customParams: Map<String, String>): Pair<Map<String, String>, Map<String, String>> {
        val clientTime = System.currentTimeMillis() / 1000
        val resolvedDfid = resolveDfid()
        val params = linkedMapOf(
            "dfid" to resolvedDfid,
            "mid" to deviceMid,
            "uuid" to "-",
            "appid" to ALBUM_COMMENT_APPID,
            "clientver" to ALBUM_COMMENT_CLIENTVER,
            "clienttime" to clientTime.toString()
        )
        params.putAll(customParams)
        val sorted = params.toSortedMap().entries.joinToString("") { "${it.key}=${it.value}" }
        params["signature"] = CommentHttp.md5Hex("$ALBUM_COMMENT_SALT$sorted$ALBUM_COMMENT_SALT")
        val headers = kgHeaders(isSearch = false).apply {
            put("dfid", resolvedDfid)
            put("clienttime", clientTime.toString())
            put("mid", deviceMid)
        }
        return params to headers
    }

    private fun toCommentItems(raw: Any?): List<JSONObject> {
        if (raw !is JSONArray) return emptyList()
        val result = ArrayList<JSONObject>(raw.length())
        for (i in 0 until raw.length()) {
            raw.optJSONObject(i)?.let(result::add)
        }
        return result
    }

    private fun kgToMusicComment(item: JSONObject, isHot: Boolean, scope: CommentScope): MusicComment {
        val atList = item.optJSONArray("atlist")
        val idStr = jStr(item, "id").trim()
        val parentContent = replaceAt(item.optString("pcontent", ""), atList)
        return MusicComment(
            id = idStr.ifBlank { "${item.optString("user_name", "")}_${jStr(item, "addtime")}" },
            userName = item.optString("user_name", ""),
            avatarUrl = item.optString("user_pic", ""),
            content = replaceAt(item.optString("content", ""), atList),
            likedCount = jInt(item.optJSONObject("like")?.opt("likenum")),
            timeMillis = jMillis(item.opt("addtime")),
            location = item.optString("location", ""),
            images = kgImages(item.opt("images")),
            replyNum = jInt(item.opt("reply_num")),
            isHot = isHot,
            source = CommentPlatform.KG,
            scope = scope,
            quoted = parentContent.takeIf { it.isNotBlank() }?.let {
                MusicComment(
                    id = "q_$idStr",
                    userName = item.optString("puser", ""),
                    content = it,
                    source = CommentPlatform.KG,
                    scope = scope
                )
            }
        )
    }

    private fun replaceAt(raw: String, atList: JSONArray?): String {
        if (raw.isBlank() || atList == null || atList.length() == 0) return raw
        var result = raw
        for (i in 0 until atList.length()) {
            val at = atList.optJSONObject(i) ?: continue
            val id = jStr(at, "id").trim()
            if (id.isNotBlank()) result = result.replace("[at=$id]", "@${at.optString("name", "")} ")
        }
        return result
    }

    private fun jStr(obj: JSONObject?, key: String): String = jStr(obj?.opt(key))

    private fun jStr(raw: Any?): String = when (raw) {
        null, JSONObject.NULL -> ""
        is Number -> raw.toString()
        else -> raw.toString()
    }

    private fun jInt(raw: Any?): Int = when (raw) {
        null, JSONObject.NULL -> 0
        is Number -> raw.toInt()
        else -> {
            val s = raw.toString().trim()
            s.toIntOrNull() ?: s.toDoubleOrNull()?.toInt() ?: 0
        }
    }

    /** 酷狗时间字段既可能是毫秒/秒时间戳，也可能是 "yyyy-MM-dd HH:mm:ss" 字符串 */
    private fun jMillis(raw: Any?): Long {
        if (raw == null || raw === JSONObject.NULL) return 0L
        val value = when (raw) {
            is Number -> raw.toLong()
            else -> raw.toString().trim().toLongOrNull()
        }
        if (value != null) {
            return when {
                value > 100_000_000_000L -> value
                value > 1_000_000_000L -> value * 1000
                else -> 0L
            }
        }
        val text = raw.toString().trim()
        if (text.isEmpty()) return 0L
        return runCatching {
            LocalDateTime.parse(text, KG_TIME_FORMATTER)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        }.getOrDefault(0L)
    }

    /** 酷狗图片字段既可能是字符串也可能是数组，统一成 URL 列表 */
    private fun kgImages(raw: Any?): List<String> {
        if (raw == null || raw === JSONObject.NULL) return emptyList()
        return when (raw) {
            is JSONArray -> {
                val urls = ArrayList<String>()
                for (i in 0 until raw.length()) {
                    val element = raw.opt(i)
                    val url = when (element) {
                        null, JSONObject.NULL -> null
                        is JSONObject -> element.optString("url", "").trim()
                        else -> element.toString().trim()
                    }
                    if (!url.isNullOrBlank()) urls.add(url)
                }
                urls
            }
            is String -> raw.trim().takeIf { it.isNotBlank() }?.let { listOf(it) }.orEmpty()
            else -> emptyList()
        }
    }
}
