package io.github.neutronlyrichook

import android.content.Context
import android.content.SharedPreferences

/**
 * Lyric display & backdrop preferences aligned with `lyricon-source`
 * (`ImmersiveLyricsSettings.kt` + `SettingsManager.kt`), excluding custom `.ttf` font pickers.
 */
data class LyricDisplaySettings(
    // Main toggles
    val showRoma: Boolean = true,
    val pronunciationBelow: Boolean = false,
    val showTranslation: Boolean = true,
    val wordLift: Boolean = true,
    val keepScreenOn: Boolean = false,
    val fullscreen: Boolean = false,
    val rainbow: Boolean = false,
    val hdr: Boolean = false,
    val videoCover: Boolean = true,
    val sustainMotion: Boolean = true,
    val perspective: Boolean = false,
    val sustainThresholdMs: Int = 1200,
    val showBackingVocals: Boolean = true,
    val pauseCurrentOnly: Boolean = true,
    val clickSeek: Boolean = true,
    val wordSeek: Boolean = false,
    val touchFeedback: Boolean = false,
    val autoOpenLyricsOnLaunch: Boolean = true,
    // Style settings
    val portraitLyricPosition: Int = 24,
    val landscapeLyricPosition: Int = 30,
    val headerTopDp: Int = 28,
    val titleSizeSp: Int = 22,
    val albumSizeSp: Int = 14,
    val artistSizeSp: Int = 14,
    val lyricAlign: Int = 0,
    val perspectiveAngle: Int = 25,
    val nonCurrentBlurPercent: Int = 70,
    val fontScalePercent: Int = 100,
    val primarySizeSp: Int = 32,
    val secondaryScalePercent: Int = 100,
    val secondarySizeSp: Int = 16,
    val fontWeight: Int = 800,
    val hdrBrightnessPercent: Int = 200,
    // Background settings
    val backgroundMode: Int = 0,
    val flowEnabled: Boolean = true,
    val appleFlowSpeed: Int = 10,
    val appleFlowBlur: Int = 60,
    val beautifulSpeed: Int = 25,
    val beautifulBlur: Int = 32,
    val beautifulBrightness: Int = 70
)

fun LyricDisplaySettings.focusRatio(landscape: Boolean): Float {
    val pos = if (landscape) landscapeLyricPosition else portraitLyricPosition
    return pos.coerceIn(5, 60) / 100f
}

/**
 * Persists `lyricon-source`-aligned lyric settings and per-track lyric offsets in the host app's
 * SharedPreferences.
 */
class LyricSettingsStore(context: Context) {
    private val appCtx = context.applicationContext ?: context
    private val prefs: SharedPreferences =
        appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val offsetPrefs: SharedPreferences =
        appCtx.getSharedPreferences(OFFSET_PREF_NAME, Context.MODE_PRIVATE)

    fun load(): LyricDisplaySettings = LyricDisplaySettings(
        showRoma = prefs.getBoolean("roma", true),
        pronunciationBelow = prefs.getBoolean("pronunciation_below", false),
        showTranslation = prefs.getBoolean("translation", true),
        wordLift = prefs.getBoolean("word_lift", true),
        keepScreenOn = prefs.getBoolean("keep_screen_on", false),
        fullscreen = prefs.getBoolean("fullscreen", false),
        rainbow = prefs.getBoolean("rainbow", false),
        hdr = prefs.getBoolean("hdr", false),
        videoCover = prefs.getBoolean("video_cover", true),
        sustainMotion = prefs.getBoolean("sustain_motion", true),
        perspective = prefs.getBoolean("perspective", false),
        sustainThresholdMs = prefs.getInt("sustain_threshold", 1200).coerceIn(300, 3000),
        showBackingVocals = prefs.getBoolean("backing_vocals", true),
        pauseCurrentOnly = prefs.getBoolean("pause_current_only", true),
        clickSeek = prefs.getBoolean("click_seek", true),
        wordSeek = prefs.getBoolean("word_seek", false),
        touchFeedback = prefs.getBoolean("touch_feedback", false),
        autoOpenLyricsOnLaunch = prefs.getBoolean("auto_open_lyrics_on_launch", true),
        portraitLyricPosition = prefs.getInt("portrait_lyric_position", 24).coerceIn(5, 60),
        landscapeLyricPosition = prefs.getInt("landscape_lyric_position", 30).coerceIn(5, 60),
        headerTopDp = prefs.getInt("header_top", 28).coerceIn(0, 160),
        titleSizeSp = prefs.getInt("title_size", 22).coerceIn(12, 36),
        albumSizeSp = prefs.getInt("album_size", 14).coerceIn(10, 28),
        artistSizeSp = prefs.getInt("artist_size", 14).coerceIn(10, 28),
        lyricAlign = prefs.getInt("align", 0).coerceIn(0, 2),
        perspectiveAngle = prefs.getInt("perspective_angle", 25).coerceIn(0, 45),
        nonCurrentBlurPercent = prefs.getInt("non_current_blur", 70).coerceIn(0, 100),
        fontScalePercent = prefs.getInt("font_scale", 100).coerceIn(50, 150),
        primarySizeSp = prefs.getInt("primary_size", 32).coerceIn(16, 60),
        secondaryScalePercent = prefs.getInt("secondary_scale", 100).coerceIn(50, 150),
        secondarySizeSp = prefs.getInt("secondary_size", 16).coerceIn(10, 36),
        fontWeight = prefs.getInt("font_weight", 800).coerceIn(100, 900),
        hdrBrightnessPercent = prefs.getInt("hdr_brightness", 200).coerceIn(150, 250),
        backgroundMode = prefs.getInt("background_mode", 0).coerceIn(0, 3),
        flowEnabled = prefs.getBoolean("flow_enabled", true),
        appleFlowSpeed = prefs.getInt("apple_flow_speed", 10).coerceIn(5, 60),
        appleFlowBlur = prefs.getInt("apple_flow_blur", 60).coerceIn(30, 100),
        beautifulSpeed = prefs.getInt("beautiful_speed", 25).coerceIn(5, 60),
        beautifulBlur = prefs.getInt("beautiful_blur", 32).coerceIn(0, 80),
        beautifulBrightness = prefs.getInt("beautiful_brightness", 70).coerceIn(30, 120)
    )

    fun save(s: LyricDisplaySettings) {
        prefs.edit()
            .putBoolean("roma", s.showRoma)
            .putBoolean("pronunciation_below", s.pronunciationBelow)
            .putBoolean("translation", s.showTranslation)
            .putBoolean("word_lift", s.wordLift)
            .putBoolean("keep_screen_on", s.keepScreenOn)
            .putBoolean("fullscreen", s.fullscreen)
            .putBoolean("rainbow", s.rainbow)
            .putBoolean("hdr", s.hdr)
            .putBoolean("video_cover", s.videoCover)
            .putBoolean("sustain_motion", s.sustainMotion)
            .putBoolean("perspective", s.perspective)
            .putInt("sustain_threshold", s.sustainThresholdMs.coerceIn(300, 3000))
            .putBoolean("backing_vocals", s.showBackingVocals)
            .putBoolean("pause_current_only", s.pauseCurrentOnly)
            .putBoolean("click_seek", s.clickSeek)
            .putBoolean("word_seek", s.wordSeek)
            .putBoolean("touch_feedback", s.touchFeedback)
            .putBoolean("auto_open_lyrics_on_launch", s.autoOpenLyricsOnLaunch)
            .putInt("portrait_lyric_position", s.portraitLyricPosition.coerceIn(5, 60))
            .putInt("landscape_lyric_position", s.landscapeLyricPosition.coerceIn(5, 60))
            .putInt("header_top", s.headerTopDp.coerceIn(0, 160))
            .putInt("title_size", s.titleSizeSp.coerceIn(12, 36))
            .putInt("album_size", s.albumSizeSp.coerceIn(10, 28))
            .putInt("artist_size", s.artistSizeSp.coerceIn(10, 28))
            .putInt("align", s.lyricAlign.coerceIn(0, 2))
            .putInt("perspective_angle", s.perspectiveAngle.coerceIn(0, 45))
            .putInt("non_current_blur", s.nonCurrentBlurPercent.coerceIn(0, 100))
            .putInt("font_scale", s.fontScalePercent.coerceIn(50, 150))
            .putInt("primary_size", s.primarySizeSp.coerceIn(16, 60))
            .putInt("secondary_scale", s.secondaryScalePercent.coerceIn(50, 150))
            .putInt("secondary_size", s.secondarySizeSp.coerceIn(10, 36))
            .putInt("font_weight", s.fontWeight.coerceIn(100, 900))
            .putInt("hdr_brightness", s.hdrBrightnessPercent.coerceIn(150, 250))
            .putInt("background_mode", s.backgroundMode.coerceIn(0, 3))
            .putBoolean("flow_enabled", s.flowEnabled)
            .putInt("apple_flow_speed", s.appleFlowSpeed.coerceIn(5, 60))
            .putInt("apple_flow_blur", s.appleFlowBlur.coerceIn(30, 100))
            .putInt("beautiful_speed", s.beautifulSpeed.coerceIn(5, 60))
            .putInt("beautiful_blur", s.beautifulBlur.coerceIn(0, 80))
            .putInt("beautiful_brightness", s.beautifulBrightness.coerceIn(30, 120))
            .apply()
    }

    fun resetDefaults(): LyricDisplaySettings {
        prefs.edit().clear().apply()
        return LyricDisplaySettings()
    }

    fun getTrackOffsetMs(key: String): Int {
        if (key.isBlank()) return 0
        return offsetPrefs.getInt(key, 0).coerceIn(-5000, 5000)
    }

    fun setTrackOffsetMs(key: String, offsetMs: Int) {
        if (key.isBlank()) return
        val clamped = offsetMs.coerceIn(-5000, 5000)
        if (clamped == 0) {
            offsetPrefs.edit().remove(key).apply()
        } else {
            offsetPrefs.edit().putInt(key, clamped).apply()
        }
    }

    companion object {
        private const val PREF_NAME = "neutron_halcyon_lyrics_prefs"
        private const val OFFSET_PREF_NAME = "neutron_halcyon_lyric_offsets"

        fun trackOffsetKey(guid: Long, title: String, artist: String): String {
            return if (guid != 0L) {
                "guid:$guid"
            } else {
                val t = title.trim()
                val a = artist.trim()
                if (t.isEmpty() && a.isEmpty()) "" else "$t|$a"
            }
        }
    }
}
