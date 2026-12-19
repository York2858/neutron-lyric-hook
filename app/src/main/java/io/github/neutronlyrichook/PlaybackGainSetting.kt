package io.github.neutronlyrichook

import android.content.Context

/** Whether Neutron playback applies computed loudness / ReplayGain gain. */
internal object PlaybackGainSetting {
    private const val PREFERENCES = "neutron_playback_gain"
    private const val ENABLED = "enabled"
    const val DEFAULT_ENABLED = true

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        preferences(context).getBoolean(ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(ENABLED, enabled).apply()
        HookEntry.setPlaybackGainEnabled(enabled)
    }
}
