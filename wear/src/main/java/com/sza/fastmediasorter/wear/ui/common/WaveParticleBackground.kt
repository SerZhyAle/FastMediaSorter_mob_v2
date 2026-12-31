package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.sza.fastmediasorter.wear.domain.model.WearAnimationPalette
import kotlin.random.Random
import com.sza.ui.wear.backdrop.WaveParticleBackground as KitWaveParticleBackground
import com.sza.ui.wear.backdrop.WearAnimationPalette as KitWearAnimationPalette
import com.sza.ui.wear.backdrop.particleArgb as kitParticleArgb
import com.sza.ui.wear.backdrop.rollPaletteHues as kitRollPaletteHues
import com.sza.ui.wear.backdrop.waveLineArgb as kitWaveLineArgb

/** Thin aliases delegating backdrop tuning and hue-roll models to `com.sza.ui:wear-kit-backdrop`. */
typealias WaveParticleTuning = com.sza.ui.wear.backdrop.WaveParticleTuning

typealias PaletteHues = com.sza.ui.wear.backdrop.PaletteHues

/** Maps the host persisted [WearAnimationPalette] onto the shared kit enum. */
internal fun WearAnimationPalette.toKitAnimationPalette(): KitWearAnimationPalette = when (this) {
    WearAnimationPalette.DYNAMIC -> KitWearAnimationPalette.DYNAMIC
    WearAnimationPalette.GREEN -> KitWearAnimationPalette.GREEN
    WearAnimationPalette.PINK -> KitWearAnimationPalette.PINK
    WearAnimationPalette.BLUE -> KitWearAnimationPalette.BLUE
}

/**
 * Thin host adapter delegating wave-and-particle backdrop rendering to
 * `com.sza.ui:wear-kit-backdrop` (WAVE-PARTICLES 0.16 reduced watch profile).
 */
@Composable
fun WaveParticleBackground(
    modifier: Modifier = Modifier,
    running: Boolean,
    intent: AnimationIntent = AnimationIntent.AMBIENT,
    palette: WearAnimationPalette = WearAnimationPalette.DYNAMIC,
    tuning: WaveParticleTuning = WaveParticleTuning.DEFAULT,
    paletteSeed: Long? = null
) {
    KitWaveParticleBackground(
        modifier = modifier,
        running = running,
        intent = intent,
        palette = palette.toKitAnimationPalette(),
        tuning = tuning,
        paletteSeed = paletteSeed,
        isLightSurface = false
    )
}

internal fun rollPaletteHues(palette: WearAnimationPalette, random: Random): PaletteHues =
    kitRollPaletteHues(palette = palette.toKitAnimationPalette(), random = random)

internal fun waveLineArgb(hue: Float): Int = kitWaveLineArgb(hue = hue)

internal fun particleArgb(hue: Float): Int = kitParticleArgb(hue = hue)
