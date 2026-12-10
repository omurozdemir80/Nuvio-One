package com.nuvio.tv.ui.scale

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.nuvio.tv.domain.model.SectionScale

/**
 * Live TV fork: the active profile's section sizes, provided above the navigation host.
 * The key is one of [com.nuvio.tv.domain.model.SectionScales]'s section names.
 */
val LocalSectionScales = staticCompositionLocalOf<Map<String, SectionScale>> { emptyMap() }

/**
 * The density the section was scaled from, for the rare element that must stay at 100% while
 * the section around it scales (Home's hero background stack: its size must not change with
 * the interface scale, or layers measured from it — the trailer's bounds — drift from it).
 * Null outside a scaled section, where the current density already is the base density.
 */
val LocalSectionBaseDensity = staticCompositionLocalOf<Density?> { null }

/**
 * Draws [content] at the size chosen for [sectionKey].
 *
 * Text size is applied through the density's font scale (so it affects text only), and the
 * interface size through the density itself (so spacing, cards and text all follow). A section
 * left at 100%/100% adds no wrapper at all.
 */
@Composable
fun SectionScaleHost(
    sectionKey: String?,
    content: @Composable () -> Unit
) {
    val scale = sectionKey?.let { LocalSectionScales.current[it] }
    if (scale == null || (scale.textPercent == 100 && scale.uiPercent == 100)) {
        content()
        return
    }

    val baseDensity = LocalDensity.current
    // Keyed on the factors rather than the [SectionScale] instance: the map is rebuilt on every
    // preference emission, so the data class would compare equal but the density must still be
    // recomputed when the percentages actually change. Keying on the instance alone meant a
    // page could keep the size it was composed with and never shrink back.
    val scaledDensity = remember(baseDensity, scale.textFactor, scale.uiFactor) {
        Density(
            density = baseDensity.density * scale.uiFactor,
            fontScale = baseDensity.fontScale * scale.textFactor
        )
    }
    CompositionLocalProvider(
        LocalDensity provides scaledDensity,
        LocalSectionBaseDensity provides baseDensity
    ) {
        content()
    }
}
