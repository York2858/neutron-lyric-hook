package io.github.neutronlyrichook

internal object CoverVideoTransition {
    // Off the cover page, decode only the first frame and retain it on the surface.
    fun shouldDecode(active: Boolean, playing: Boolean, onCover: Boolean, hasFrame: Boolean) =
        active && playing && (onCover || !hasFrame)

    // The list has faded out by t = 0.35 on return. Reveal the video during the same morph.
    fun opacity(morph: Float, ready: Float): Float {
        val x = (1f - morph / 0.65f).coerceIn(0f, 1f)
        return ready * x * x * (3f - 2f * x)
    }
}
