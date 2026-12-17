package io.github.neutronlyrichook

/** Merge rules for the "全部" comment source, ported from Lyrico's `CommentRepository.mergeAllPages`. */
internal object CommentMergeUtils {
    fun mergeAllPages(pages: List<MusicCommentPage>, sort: CommentSort): List<MusicComment> {
        val lists = pages.map { it.comments }.filter { it.isNotEmpty() }
        if (lists.isEmpty()) return emptyList()

        // 各平台列表轮询交错，避免某一家的评论把列表头部占满
        val merged = ArrayList<MusicComment>()
        var index = 0
        while (true) {
            var added = false
            for (list in lists) {
                list.getOrNull(index)?.let {
                    merged.add(it)
                    added = true
                }
            }
            if (!added) break
            index++
        }

        val ordered = when (sort) {
            CommentSort.LATEST -> merged.sortedByDescending { it.timeMillis }
            CommentSort.HOT, CommentSort.RECOMMEND -> merged.sortedWith(
                compareByDescending<MusicComment> { it.likedCount }
                    .thenByDescending { it.timeMillis }
            )
        }
        return ordered.distinctBy { "${it.source?.name}|${it.scope?.name}|${it.id}" }
    }
}
