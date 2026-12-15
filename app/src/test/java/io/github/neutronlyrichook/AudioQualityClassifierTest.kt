package io.github.neutronlyrichook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioQualityClassifierTest {

    @Test
    fun classifiesAppleMusicLosslessAndHiResBoundaries() {
        val cdAlac = AudioQualityClassifier.parseNeutronFormat("FMT<alac>", "0 2 16 44100 3")
        val cdRes = AudioQualityClassifier.classify(cdAlac.codec, cdAlac.bits, cdAlac.sampleRate)
        assertEquals("无损", cdRes.label)
        assertEquals("16位/44.1kHz ALAC", cdRes.detail)
        assertTrue(cdRes.isLossless)
        assertFalse(cdRes.isHiRes)

        val alac2448 = AudioQualityClassifier.parseNeutronFormat("FMT<alac>", "0 2 24 48000 3")
        val res2448 = AudioQualityClassifier.classify(alac2448.codec, alac2448.bits, alac2448.sampleRate)
        assertEquals("无损", res2448.label)
        assertEquals("24位/48kHz ALAC", res2448.detail)
        assertTrue(res2448.isLossless)
        assertFalse(res2448.isHiRes)

        val alac2488 = AudioQualityClassifier.parseNeutronFormat("FMT<alac>", "0 2 24 88200 3")
        val res2488 = AudioQualityClassifier.classify(alac2488.codec, alac2488.bits, alac2488.sampleRate)
        assertEquals("高解析度无损", res2488.label)
        assertEquals("24位/88.2kHz ALAC", res2488.detail)
        assertTrue(res2488.isLossless)
        assertTrue(res2488.isHiRes)

        val flac2496 = AudioQualityClassifier.parseNeutronFormat("FMT<flac>", "0 2 24 96000 3")
        val res2496 = AudioQualityClassifier.classify(flac2496.codec, flac2496.bits, flac2496.sampleRate)
        assertEquals("高解析度无损", res2496.label)
        assertEquals("24位/96kHz FLAC", res2496.detail)
        assertTrue(res2496.isLossless)
        assertTrue(res2496.isHiRes)

        val alac24192 = AudioQualityClassifier.parseNeutronFormat("FMT<alac>", "0 2 24 192000 3")
        val res24192 = AudioQualityClassifier.classify(alac24192.codec, alac24192.bits, alac24192.sampleRate)
        assertEquals("高解析度无损", res24192.label)
        assertEquals("24位/192kHz ALAC", res24192.detail)
        assertTrue(res24192.isLossless)
        assertTrue(res24192.isHiRes)
    }

    @Test
    fun classifiesDsdAndGuardsBelowCdAndCorruptRates() {
        val dsd64 = AudioQualityClassifier.classify("dsd", 1, 2_822_400)
        assertEquals("DSD", dsd64.label)
        assertEquals("1位/2.8MHz DSD", dsd64.detail)
        assertTrue(dsd64.isLossless)
        assertTrue(dsd64.isHiRes)

        val dsd128 = AudioQualityClassifier.classify("dsf", 1, 5_644_800)
        assertEquals("DSD", dsd128.label)
        assertEquals("1位/5.6MHz DSD", dsd128.detail)

        // Corrupt sampleRate=1 from Neutron DB should be treated as unknown, not below-CD
        val corrupt = AudioQualityClassifier.parseNeutronFormat("FMT<alac>", "0 2 16 1 3")
        assertEquals(0, corrupt.sampleRate)
        val corruptRes = AudioQualityClassifier.classify(corrupt.codec, corrupt.bits, corrupt.sampleRate)
        assertEquals("无损", corruptRes.label)
        assertEquals("16位 ALAC", corruptRes.detail)
        assertTrue(corruptRes.isLossless)

        // Genuine below-CD WAV/FLAC should not light up lossless icon
        val lowRateWav = AudioQualityClassifier.classify("wav", 16, 22_050)
        assertEquals("WAV", lowRateWav.label)
        assertEquals("16位/22.05kHz WAV", lowRateWav.detail)
        assertFalse(lowRateWav.isLossless)

        val lowBitFlac = AudioQualityClassifier.classify("flac", 8, 44_100)
        assertEquals("FLAC", lowBitFlac.label)
        assertEquals("8位/44.1kHz FLAC", lowBitFlac.detail)
        assertFalse(lowBitFlac.isLossless)
    }

    @Test
    fun lossyCodecsNeverReportLosslessOrDecoderFloatBits() {
        val mp3 = AudioQualityClassifier.parseNeutronFormat("FMT<mpeg>", "2 2 64 44100 3")
        val mp3Res = AudioQualityClassifier.classify(mp3.codec, mp3.bits, mp3.sampleRate)
        assertEquals("MP3", mp3Res.label)
        assertEquals("44.1kHz MP3", mp3Res.detail)
        assertFalse(mp3Res.isLossless)

        val ogg = AudioQualityClassifier.parseNeutronFormat("FMT<vorbis>", "2 2 32 44100 3")
        val oggRes = AudioQualityClassifier.classify(ogg.codec, ogg.bits, ogg.sampleRate)
        assertEquals("OGG", oggRes.label)
        assertEquals("44.1kHz OGG", oggRes.detail)
        assertFalse(oggRes.isLossless)

        val aacUnknown = AudioQualityClassifier.parseNeutronFormat("FMT<aac>", "0 0 0 0 3")
        val aacRes = AudioQualityClassifier.classify(aacUnknown.codec, aacUnknown.bits, aacUnknown.sampleRate)
        assertEquals("AAC", aacRes.label)
        assertEquals("", aacRes.detail)
        assertFalse(aacRes.isLossless)
    }

    @Test
    fun qualityChipCyclesThreeStatesAndSkipsBlankDetail() {
        val hiRes = ParsedLyrics(
            lines = emptyList(),
            synced = true,
            source = "TTML",
            qualityLabel = "高解析度无损",
            qualityDetail = "24位/96kHz ALAC",
            isLossless = true
        )
        val m0 = AudioQualityClassifier.resolveChipDisplay(hiRes, AudioQualityClassifier.MODE_TIER)
        assertEquals("高解析度无损", m0.text)
        assertTrue(m0.showLosslessIcon)

        val next1 = AudioQualityClassifier.nextChipMode(hiRes, m0.mode)
        assertEquals(AudioQualityClassifier.MODE_DETAIL, next1)
        val m1 = AudioQualityClassifier.resolveChipDisplay(hiRes, next1)
        assertEquals("24位/96kHz ALAC", m1.text)
        assertTrue(m1.showLosslessIcon)

        val next2 = AudioQualityClassifier.nextChipMode(hiRes, m1.mode)
        assertEquals(AudioQualityClassifier.MODE_LYRIC_SOURCE, next2)
        val m2 = AudioQualityClassifier.resolveChipDisplay(hiRes, next2)
        assertEquals("TTML", m2.text)
        assertFalse(m2.showLosslessIcon)

        val next0 = AudioQualityClassifier.nextChipMode(hiRes, m2.mode)
        assertEquals(AudioQualityClassifier.MODE_TIER, next0)

        // When detail is blank, cycles directly between tier and lyric source
        val bareAac = ParsedLyrics(
            lines = emptyList(),
            synced = false,
            source = "无歌词",
            qualityLabel = "AAC",
            qualityDetail = "",
            isLossless = false
        )
        assertEquals(
            AudioQualityClassifier.MODE_LYRIC_SOURCE,
            AudioQualityClassifier.nextChipMode(bareAac, AudioQualityClassifier.MODE_TIER)
        )
        assertEquals(
            AudioQualityClassifier.MODE_TIER,
            AudioQualityClassifier.nextChipMode(bareAac, AudioQualityClassifier.MODE_LYRIC_SOURCE)
        )
    }
}
