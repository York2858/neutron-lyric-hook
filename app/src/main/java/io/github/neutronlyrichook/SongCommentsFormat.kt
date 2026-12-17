package io.github.neutronlyrichook

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Formatting helpers shared by the comment page UI and unit tests. */
internal object SongCommentsFormat {
    fun formatCount(count: Int): String =
        if (count >= 10_000) {
            val tenThousand = count / 10_000.0
            String.format(Locale.US, "%.1f万", tenThousand)
        } else {
            count.toString()
        }

    fun formatTime(timeMillis: Long): String {
        if (timeMillis <= 0L) return ""
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timeMillis))
    }

    fun metaLine(comment: MusicComment): String {
        val parts = ArrayList<String>(3)
        if (comment.timeMillis > 0L) parts.add(formatTime(comment.timeMillis))
        if (comment.location.isNotBlank()) parts.add(comment.location)
        comment.source?.label?.takeIf { it.isNotBlank() }?.let(parts::add)
        return parts.joinToString(" · ")
    }
}
