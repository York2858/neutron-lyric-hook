package io.github.neutronlyrichook

import java.util.Locale

internal data class AudioQualityInfo(
    val label: String,
    val detail: String,
    val isLossless: Boolean,
    val isHiRes: Boolean = false
)

internal data class ParsedNeutronFormat(
    val codec: String = "",
    val channels: Int = 0,
    val bits: Int = 0,
    val sampleRate: Int = 0
)

internal data class QualityChipDisplay(
    val mode: Int,
    val text: String,
    val showLosslessIcon: Boolean
)

/**
 * Apple Music standard audio quality classification & 3-state capsule cycling:
 * - Lossy (MP3 / AAC / OPUS / OGG / WMA ...): codec label only, never lossless.
 * - Lossless (ALAC / FLAC / WAV / APE / WV / AIFF ...):
 *     - Below CD (< 16-bit or < 44.1 kHz when known): codec label only, not lossless.
 *     - 16-bit/44.1 kHz .. 24-bit/48 kHz (<= 48 kHz): "无损" + Apple Music lossless icon.
 *     - > 48 kHz (e.g. 24-bit/88.2 kHz, 96 kHz, 176.4 kHz, 192 kHz): "高解析度无损" + icon.
 * - DSD (DSF / DFF / dsd): "DSD" + icon (detail e.g. "1位/2.8MHz DSD").
 */
internal object AudioQualityClassifier {
    const val MODE_TIER = 0
    const val MODE_DETAIL = 1
    const val MODE_LYRIC_SOURCE = 2

    private val LOSSLESS_PCM_CODECS = setOf("alac", "flac", "wav", "ape", "wv", "aiff", "tak", "tta")
    private val DSD_CODECS = setOf("dsd")
    private val MIN_VALID_SAMPLE_RATE = 8_000
    private val CD_SAMPLE_RATE = 44_100
    private val HI_RES_SAMPLE_RATE_EXCLUSIVE = 48_000
    private val CD_BITS = 16

    fun parseNeutronFormat(formatUid: String?, format: String?): ParsedNeutronFormat {
        val rawCodec = formatUid?.trim()?.let { uid ->
            when {
                uid.startsWith("FMT<", ignoreCase = true) && uid.endsWith(">") ->
                    uid.substring(4, uid.length - 1).trim()
                else -> uid
            }
        }.orEmpty()

        var channels = 0
        var bits = 0
        var sampleRate = 0
        if (!format.isNullOrBlank()) {
            val parts = format.trim().split(Regex("\\s+"))
            // Neutron plist_music_details.format: "<sampleType> <channels> <bits> <sampleRate> <channelMask>"
            if (parts.size >= 4) {
                channels = parts[1].toIntOrNull()?.takeIf { it in 1..32 } ?: 0
                bits = parts[2].toIntOrNull()?.takeIf { it in 1..64 } ?: 0
                sampleRate = parts[3].toIntOrNull()?.takeIf { it >= MIN_VALID_SAMPLE_RATE } ?: 0
            }
        }
        return ParsedNeutronFormat(
            codec = normalizeCodec(rawCodec, null),
            channels = channels,
            bits = bits,
            sampleRate = sampleRate
        )
    }

    fun normalizeCodec(rawCodec: String?, fileExt: String?): String {
        val cleaned = rawCodec?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val mapped = mapToken(cleaned)
        if (mapped.isNotEmpty()) return mapped
        val ext = fileExt?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (ext) {
            "m4a", "m4b", "mp4" -> "aac"
            else -> mapToken(ext).ifEmpty { ext }
        }
    }

    private fun mapToken(token: String): String = when (token) {
        "" -> ""
        "mpeg", "mp3", "mp2", "mp1", "lame" -> "mp3"
        "aac", "mp4a", "aac_lc", "he_aac", "aac+" -> "aac"
        "alac" -> "alac"
        "flac" -> "flac"
        "wav", "wave", "pcm", "lpcm", "rf64" -> "wav"
        "ape", "mac" -> "ape"
        "wv", "wavpack" -> "wv"
        "aif", "aiff", "aifc" -> "aiff"
        "dsd", "dsf", "dff", "dsdiff" -> "dsd"
        "vorbis", "ogg", "oga" -> "ogg"
        "opus" -> "opus"
        "wma", "asf" -> "wma"
        "tak" -> "tak"
        "tta" -> "tta"
        "mpc", "musepack" -> "mpc"
        "ac3", "eac3", "ec-3", "ec3", "ac-4", "ac4" -> "dolby"
        "m4a", "m4b", "mp4" -> "" // container, not codec
        else -> token
    }

    fun classify(codec: String, bits: Int, sampleRate: Int): AudioQualityInfo {
        val norm = normalizeCodec(codec, null)
        if (norm.isBlank()) return AudioQualityInfo("", "", isLossless = false, isHiRes = false)

        val validBits = bits.takeIf { it in 1..64 } ?: 0
        val validRate = sampleRate.takeIf { it >= MIN_VALID_SAMPLE_RATE } ?: 0

        if (norm in DSD_CODECS) {
            val detail = if (validRate > 0) "1位/${formatSampleRate(validRate)} DSD" else ""
            return AudioQualityInfo(label = "DSD", detail = detail, isLossless = true, isHiRes = true)
        }

        if (norm in LOSSLESS_PCM_CODECS) {
            val codecName = norm.uppercase(Locale.ROOT)
            val detail = when {
                validBits > 0 && validRate > 0 -> "${validBits}位/${formatSampleRate(validRate)} $codecName"
                validRate > 0 -> "${formatSampleRate(validRate)} $codecName"
                validBits > 0 -> "${validBits}位 $codecName"
                else -> codecName
            }
            val belowCdBits = validBits in 1 until CD_BITS
            val belowCdRate = validRate in 1 until CD_SAMPLE_RATE
            if (belowCdBits || belowCdRate) {
                return AudioQualityInfo(label = codecName, detail = detail, isLossless = false, isHiRes = false)
            }
            val hiRes = validRate > HI_RES_SAMPLE_RATE_EXCLUSIVE
            return AudioQualityInfo(
                label = if (hiRes) "高解析度无损" else "无损",
                detail = detail,
                isLossless = true,
                isHiRes = hiRes
            )
        }

        val displayName = when (norm) {
            "dolby" -> "杜比"
            else -> norm.uppercase(Locale.ROOT)
        }
        // Lossy formats do not have PCM bit depth (Neutron stores decoder float width 32/64 in bits).
        val detail = if (validRate > 0) "${formatSampleRate(validRate)} $displayName" else ""
        return AudioQualityInfo(label = displayName, detail = detail, isLossless = false, isHiRes = false)
    }

    fun formatSampleRate(hz: Int): String {
        if (hz >= 1_000_000) {
            val mhz = String.format(Locale.US, "%.1f", hz / 1_000_000.0).removeSuffix(".0")
            return "${mhz}MHz"
        }
        if (hz % 1_000 == 0) return "${hz / 1_000}kHz"
        if (hz % 100 == 0) return "${hz / 1_000}.${(hz % 1_000) / 100}kHz"
        val khz = String.format(Locale.US, "%.2f", hz / 1_000.0).trimEnd('0').trimEnd('.')
        return "${khz}kHz"
    }

    fun hasDistinctDetail(lyrics: ParsedLyrics): Boolean =
        lyrics.qualityDetail.isNotBlank() && lyrics.qualityDetail != lyrics.qualityLabel

    fun availableChipModes(lyrics: ParsedLyrics): List<Int> = buildList(3) {
        if (lyrics.qualityLabel.isNotBlank()) add(MODE_TIER)
        if (hasDistinctDetail(lyrics)) add(MODE_DETAIL)
        add(MODE_LYRIC_SOURCE)
    }

    fun resolveChipDisplay(lyrics: ParsedLyrics, requestedMode: Int): QualityChipDisplay {
        val modes = availableChipModes(lyrics)
        val effective = if (requestedMode in modes) requestedMode else modes.first()
        return when (effective) {
            MODE_TIER -> QualityChipDisplay(
                mode = MODE_TIER,
                text = lyrics.qualityLabel,
                showLosslessIcon = lyrics.isLossless
            )
            MODE_DETAIL -> QualityChipDisplay(
                mode = MODE_DETAIL,
                text = lyrics.qualityDetail,
                showLosslessIcon = lyrics.isLossless
            )
            else -> QualityChipDisplay(
                mode = MODE_LYRIC_SOURCE,
                text = lyrics.source.ifBlank { "无歌词" },
                showLosslessIcon = false
            )
        }
    }

    fun nextChipMode(lyrics: ParsedLyrics, currentMode: Int): Int {
        val modes = availableChipModes(lyrics)
        val idx = modes.indexOf(currentMode)
        return if (idx < 0) modes.first() else modes[(idx + 1) % modes.size]
    }
}
