// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.*
import org.junit.Test

class PaletteTest {
  @Test
  fun originalPreferenceSurvivesUpgrade() {
    assertEquals(Palette.Device, Palette.restored(null, true, true))
    assertEquals(Palette.Alpine, Palette.restored(null, false, true))
    assertEquals(Palette.Alpine, Palette.restored(null, true, false))
    assertEquals(Palette.Alpine, Palette.restored("Device", true, false))
  }

  @Test
  fun alpineOnFirstLaunchAndAfterPaletteRemoval() {
    for (supportsDevice in listOf(false, true)) {
      assertEquals(Palette.Alpine, Palette.restored(null, supportsDevice = supportsDevice))
      for (retired in listOf("Iris", "Dune", "Lagoon", "Coral", "unknown", "")) {
        assertEquals(Palette.Alpine, Palette.restored(retired, true, supportsDevice))
      }
    }
  }

  @Test
  fun deviceColorsAreOptionalAndLast() {
    val defaults = listOf(Palette.Alpine, Palette.Solstice)
    assertEquals(defaults, Palette.available(false))
    assertEquals(defaults + Palette.Device, Palette.available(true))
  }

  @Test
  fun explicitChoiceWinsOverLegacySwitch() {
    Palette.entries.forEach {
      assertEquals(it, Palette.restored(it.name, false, true))
      assertEquals(it, Palette.restored(it.name, true, true))
    }
    assertEquals(Palette.Solstice, Palette.restored("Solstice", true, false))
  }

  @Test
  fun lightAndDarkSchemesHaveLegibleText() {
    for (dark in listOf(false, true)) {
      val base = if (dark) darkColorScheme() else lightColorScheme()
      for (palette in Palette.entries) {
        val c = base.applyPalette(palette, dark)
        if (palette == Palette.Device || palette == Palette.Alpine) {
          assertSame(base, c)
          continue
        }
        fun checkPair(fg: Color, bg: Color) {
          val l = fg.luminance()
          val r = bg.luminance()
          val contrast = (maxOf(l, r) + .05f) / (minOf(l, r) + .05f)
          assertTrue("$palette dark=$dark contrast=$contrast for $fg on $bg", contrast >= 4.5f)
        }
        checkPair(c.onSurface, c.surface)
        checkPair(c.onSurfaceVariant, c.surface)
        checkPair(c.onSurfaceVariant, c.background)
        checkPair(c.onPrimary, c.primary)
        checkPair(c.onPrimaryContainer, c.primaryContainer)
        checkPair(c.onSecondaryContainer, c.secondaryContainer)
        checkPair(c.primary, c.surface)
        checkPair(c.primary, c.background)
        checkPair(c.onTertiary, c.tertiary)
        checkPair(c.onTertiaryContainer, c.tertiaryContainer)
        checkPair(c.onSecondary, c.secondary)
        checkPair(c.secondary, c.surface)
        checkPair(c.tertiary, c.surface)
        checkPair(c.inverseOnSurface, c.inverseSurface)
        assertEquals(dark, c.background.luminance() < .5f)
      }
    }
  }
}
