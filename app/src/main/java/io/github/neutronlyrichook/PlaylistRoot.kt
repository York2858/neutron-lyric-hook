package io.github.neutronlyrichook

internal object PlaylistRoot {
    const val PINNED = 5
    const val ALL = "playlist:all"
    const val CHART = "playlist:most-played"
    const val MEMORIES = "playlist:music-memories"
    private const val FOLDERS = "TOP:8,ITR:0,POS:0|"

    private val folderNames = setOf("所有文件夹", "全部文件夹", "All Folders", "All folders")
    private val virtualTypes = setOf(6, 19, 27)

    fun iconName(item: LibraryBrowseItem): String? {
        if (!item.isGroup) return null
        return when {
            item.browsePath == MEMORIES -> "ic_playlist_chart"
            item.browsePath == ALL || item.containerType == 6 -> "ic_playlist_all_songs"
            item.browsePath == CHART || item.containerType == 27 -> "ic_playlist_chart"
            item.containerType == 19 -> "ic_playlist_recently_added"
            item.containerType == 18 || item.browsePath == FOLDERS ||
                (item.browsePath.startsWith(FOLDERS) && item.containerGuid == 0L && item.title in folderNames) ->
                "ic_playlist_all_folders"
            else -> null
        }
    }

    // 播放可能在加载与排序之间开始，按最终显示的曲目判断是否需要回退到记忆位置。
    data class Focus(val guid: Long, val position: Int, val saved: Boolean)

    fun focus(path: String?, shown: List<LibraryBrowseItem>, saved: Long, playing: Long): Focus {
        fun position(guid: Long) = if (guid == 0L) -1 else shown.indexOfFirst { !it.isGroup && it.guid == guid }
        val preferPlaying = path == ALL
        val first = if (preferPlaying) playing else saved
        val firstPosition = position(first)
        if (firstPosition >= 0) return Focus(first, firstPosition, !preferPlaying)
        val fallback = if (preferPlaying) saved else playing
        val fallbackPosition = position(fallback)
        if (fallbackPosition >= 0) return Focus(fallback, fallbackPosition, preferPlaying)
        return Focus(playing.takeIf { it != 0L } ?: saved, -1, false)
    }

    fun build(entries: List<LibraryBrowseItem>): List<LibraryBrowseItem> {
        val groups = entries.filter { it.isGroup }
        val folders = groups.firstOrNull {
            (it.browsePath.startsWith(FOLDERS) || it.containerType == 18) && it.title in folderNames
        } ?: groups.firstOrNull { it.browsePath.startsWith(FOLDERS) && it.containerGuid == 0L }
        val recent = groups.firstOrNull { it.containerType == 19 }
        return buildList {
            add(LibraryBrowseItem(true, "音乐回忆", browsePath = MEMORIES))
            add(LibraryBrowseItem(true, "所有歌曲", browsePath = ALL, containerType = 6))
            add(folders?.copy(title = "所有文件夹")
                ?: LibraryBrowseItem(true, "所有文件夹", browsePath = FOLDERS))
            add(LibraryBrowseItem(true, QueueTab.MOST_PLAYED.label, browsePath = CHART, containerType = 27))
            add(recent?.copy(title = "最近添加")
                ?: LibraryBrowseItem(true, "最近添加", browsePath = "TOP:0,ITR:0,POS:0|TYPE:19,GUID:0", containerType = 19))
            entries.filterTo(this) {
                it !== folders && (!it.isGroup || it.containerType !in virtualTypes)
            }
        }
    }
}
