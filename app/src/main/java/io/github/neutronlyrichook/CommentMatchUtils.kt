package io.github.neutronlyrichook

import kotlin.math.abs
import kotlin.math.min

/**
 * Pure matching rules ported from Lyrico's `MusicMatchUtils` and `CommentRepository` so the
 * comment page picks the same platform song as the Lyrico app. Kept free of Android imports
 * so the matching behaviour can be unit-tested on the JVM.
 */
internal object CommentMatchUtils {
    private const val DEFAULT_TITLE_WEIGHT = 0.45
    private const val DEFAULT_ARTIST_WEIGHT = 0.35
    private const val DEFAULT_DURATION_WEIGHT = 0.20
    private const val EXACT_MATCH_TITLE_WEIGHT = 0.40
    private const val EXACT_MATCH_ARTIST_WEIGHT = 0.30
    private const val EXACT_MATCH_ALBUM_WEIGHT = 0.20
    private const val EXACT_MATCH_DURATION_WEIGHT = 0.10

    const val MATCH_THRESHOLD = 0.35

    private const val ARTIST_MIN_SIMILARITY = 0.25
    private const val ARTIST_MISMATCH_PENALTY = 0.30
    private const val ALBUM_BONUS_WEIGHT = 0.10
    private const val VERSION_PENALTY = 0.12

    private val punctuationRegex = Regex("""[()（）\[\]【】《》<>「」『』"'‘’“”]""")
    private val whitespaceRegex = Regex("""\s+""")
    private val featuringRegex = Regex("""feat\.?|ft\.?|featuring""", RegexOption.IGNORE_CASE)
    private val dashedSeparatorRegex = Regex("""\s*-\s*""")
    private val albumReleaseTypeRegex = Regex(
        """(?:^|[\s\-_/.]+)(single|ep|explicit|clean)(?:[\s\-_/.]+|$)""",
        RegexOption.IGNORE_CASE
    )
    private val versionMarkerRegex = Regex(
        """(?i)(live|remix|cover|acoustic|demo|instrumental|karaoke|inst\.|伴奏|纯音乐|翻唱|现场|重制|重置|dj\s*版|version)"""
    )

    fun normalizeString(s: String): String {
        return s.lowercase()
            .replace(punctuationRegex, "")
            .replace(whitespaceRegex, " ")
            .replace(featuringRegex, "")
            .replace(dashedSeparatorRegex, " ")
            .trim()
    }

    private fun trimAlbumComparisonBase(s: String): String {
        val normalized = s.trim()
        val lastBracketIndex = maxOf(
            normalized.lastIndexOf('('),
            normalized.lastIndexOf('（')
        )
        return if (lastBracketIndex > 0) {
            normalized.substring(0, lastBracketIndex).trim()
        } else {
            normalized
        }
    }

    private fun normalizeAlbumString(s: String): String {
        return normalizeString(trimAlbumComparisonBase(s))
            .replace(albumReleaseTypeRegex, " ")
            .replace(whitespaceRegex, " ")
            .trim()
    }

    private fun levenshteinDistance(s1: String, s2: String): Int {
        val m = s1.length
        val n = s2.length
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 0..m) dp[i][0] = i
        for (j in 0..n) dp[0][j] = j
        for (i in 1..m) {
            for (j in 1..n) {
                dp[i][j] = if (s1[i - 1].lowercaseChar() == s2[j - 1].lowercaseChar()) {
                    dp[i - 1][j - 1]
                } else {
                    minOf(dp[i - 1][j - 1], dp[i - 1][j], dp[i][j - 1]) + 1
                }
            }
        }
        return dp[m][n]
    }

    fun stringSimilarity(s1: String, s2: String): Double {
        if (s1.isEmpty() && s2.isEmpty()) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0
        val clean1 = normalizeString(s1)
        val clean2 = normalizeString(s2)
        if (clean1 == clean2) return 1.0
        val maxLen = maxOf(clean1.length, clean2.length)
        val editDist = levenshteinDistance(clean1, clean2)
        val editSimilarity = 1.0 - (editDist.toDouble() / maxLen)
        val containsBonus = if (clean1.contains(clean2) || clean2.contains(clean1)) 0.15 else 0.0
        return min(1.0, editSimilarity + containsBonus)
    }

    private fun albumStringSimilarity(s1: String, s2: String): Double {
        if (s1.isEmpty() && s2.isEmpty()) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0
        val clean1 = normalizeAlbumString(s1)
        val clean2 = normalizeAlbumString(s2)
        if (clean1 == clean2) return 1.0
        if (clean1.isEmpty() || clean2.isEmpty()) return 0.0
        val maxLen = maxOf(clean1.length, clean2.length)
        val editDist = levenshteinDistance(clean1, clean2)
        val editSimilarity = 1.0 - (editDist.toDouble() / maxLen)
        val containsBonus = if (clean1.contains(clean2) || clean2.contains(clean1)) 0.15 else 0.0
        return min(1.0, editSimilarity + containsBonus)
    }

    private fun normalizedEquals(left: String, right: String): Boolean =
        normalizeString(left) == normalizeString(right)

    private fun durationSimilarity(durationDiff: Long): Double = when {
        durationDiff <= 2000 -> 1.0
        durationDiff <= 5000 -> 0.5
        else -> 0.0
    }

    fun calculateMatchScore(
        result: PlatformSong,
        queryTitle: String,
        queryArtist: String,
        targetAlbum: String,
        targetDurationMs: Long
    ): Double {
        val titleSimilarity = stringSimilarity(queryTitle, result.title)
        val artistSimilarity = if (queryArtist.isNotBlank()) {
            stringSimilarity(queryArtist, result.artist)
        } else {
            0.0
        }
        val durationDiff = abs(result.durationMs - targetDurationMs)
        val durationSim = durationSimilarity(durationDiff)

        val hasExactTitleArtistMatch = queryArtist.isNotBlank() &&
            normalizedEquals(queryTitle, result.title) &&
            normalizedEquals(queryArtist, result.artist)

        if (hasExactTitleArtistMatch) {
            val resultAlbum = result.album.takeIf { it.isNotBlank() }.orEmpty()
            if (targetAlbum.isNotBlank() && resultAlbum.isNotBlank()) {
                val albumSim = albumStringSimilarity(targetAlbum, resultAlbum)
                return (titleSimilarity * EXACT_MATCH_TITLE_WEIGHT) +
                    (artistSimilarity * EXACT_MATCH_ARTIST_WEIGHT) +
                    (albumSim * EXACT_MATCH_ALBUM_WEIGHT) +
                    (durationSim * EXACT_MATCH_DURATION_WEIGHT)
            }
        }

        val titleScore = titleSimilarity * DEFAULT_TITLE_WEIGHT
        val artistScore = if (queryArtist.isNotBlank()) {
            artistSimilarity * DEFAULT_ARTIST_WEIGHT
        } else {
            0.15
        }
        val durationScore = durationSim * DEFAULT_DURATION_WEIGHT
        return titleScore + artistScore + durationScore
    }

    /** CommentRepository.scoreOf: base score + artist mismatch guard + album bonus - version penalty. */
    fun scoreCommentCandidate(
        candidate: PlatformSong,
        title: String,
        artist: String,
        album: String,
        durationMillis: Long
    ): Double {
        var score = calculateMatchScore(candidate, title, artist, album, durationMillis)
        if (artist.isNotBlank()) {
            val artistSimilarity = stringSimilarity(artist, candidate.artist)
            if (artistSimilarity < ARTIST_MIN_SIMILARITY) {
                score -= ARTIST_MISMATCH_PENALTY
            }
        }
        if (album.isNotBlank() && candidate.album.isNotBlank()) {
            score += stringSimilarity(album, candidate.album) * ALBUM_BONUS_WEIGHT
        }
        score -= versionPenalty(title, candidate.title)
        return score.coerceIn(0.0, 1.0)
    }

    fun pickBestMatch(
        title: String,
        artist: String,
        album: String,
        durationMillis: Long,
        candidates: List<PlatformSong>
    ): Pair<PlatformSong, Double>? {
        if (candidates.isEmpty()) return null
        val best = candidates
            .distinctBy { "${it.platform.name}|${it.id}" }
            .map { it to scoreCommentCandidate(it, title, artist, album, durationMillis) }
            .maxByOrNull { it.second }
            ?: return null
        return best.takeIf { it.second >= MATCH_THRESHOLD }
    }

    /**
     * Album identity for "same album" checks when the playing track changes within album comments.
     * Album titles repeat across artists ("Greatest Hits", "精选", self-titled albums), so two tracks
     * only belong to the same album when both the album title and the artist match.
     */
    fun isSameAlbum(albumA: String, artistA: String, albumB: String, artistB: String): Boolean {
        val albumKeyA = normalizeString(albumA)
        val albumKeyB = normalizeString(albumB)
        if (albumKeyA.isEmpty() || albumKeyA != albumKeyB) return false
        val artistKeyA = normalizeString(artistA)
        val artistKeyB = normalizeString(artistB)
        return artistKeyA.isNotEmpty() && artistKeyA == artistKeyB
    }

    fun buildQuery(title: String, artist: String): String =
        listOf(title, artist)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    /** Local tags often merge the artist into the title ("方大同 - 特别的人"); strip it before searching. */
    fun titleWithoutArtist(title: String, artist: String): String {
        val trimmedArtist = artist.trim()
        if (trimmedArtist.isBlank()) return title
        return title.replace(trimmedArtist, " ").trim().ifBlank { title }
    }

    private fun versionPenalty(queryTitle: String, candidateTitle: String): Double {
        val queryHasVersion = versionMarkerRegex.containsMatchIn(queryTitle)
        val candidateHasVersion = versionMarkerRegex.containsMatchIn(candidateTitle)
        return if (queryHasVersion == candidateHasVersion) 0.0 else VERSION_PENALTY
    }
}
