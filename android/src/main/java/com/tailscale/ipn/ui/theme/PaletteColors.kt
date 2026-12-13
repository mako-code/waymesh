// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color

internal fun ColorScheme.applyPalette(palette: Palette, dark: Boolean): ColorScheme =
    when (palette) {
      Palette.Alpine,
      Palette.Device -> this
      Palette.Solstice ->
          if (dark)
              copy(
                  primary = Color(0xFF78E6AA),
                  onPrimary = Color(0xFF003822),
                  primaryContainer = Color(0xFF104D35),
                  onPrimaryContainer = Color(0xFFBBFAD2),
                  inversePrimary = Color(0xFF00633E),
                  secondary = Color(0xFFFF93A2),
                  onSecondary = Color(0xFF590C21),
                  secondaryContainer = Color(0xFF712038),
                  onSecondaryContainer = Color(0xFFFFD9DE),
                  tertiary = Color(0xFFFFD16E),
                  onTertiary = Color(0xFF412C00),
                  tertiaryContainer = Color(0xFF604411),
                  onTertiaryContainer = Color(0xFFFFE5A8),
                  surface = Color(0xFF132E28),
                  background = Color(0xFF081E1B),
                  onBackground = Color(0xFFFBF7E9),
                  onSurface = Color(0xFFFBF7E9),
                  surfaceDim = Color(0xFF081E1B),
                  surfaceBright = Color(0xFF344A40),
                  surfaceContainerLowest = Color(0xFF051613),
                  surfaceContainerLow = Color(0xFF0D251F),
                  surfaceContainer = Color(0xFF081E1B),
                  surfaceContainerHigh = Color(0xFF19362D),
                  surfaceContainerHighest = Color(0xFF244337),
                  surfaceVariant = Color(0xFF1D3D32),
                  onSurfaceVariant = Color(0xFFBCD1C4),
                  outline = Color(0xFF8DA99C),
                  outlineVariant = Color(0xFF345549),
                  inverseSurface = Color(0xFFFFF9ED),
                  inverseOnSurface = Color(0xFF26392D),
                  surfaceTint = Color(0xFF78E6AA),
              )
          else
              copy(
                  primary = Color(0xFF00643E),
                  onPrimary = Color(0xFFFFFFFF),
                  primaryContainer = Color(0xFFC8F4D6),
                  onPrimaryContainer = Color(0xFF004226),
                  inversePrimary = Color(0xFF78E6AA),
                  secondary = Color(0xFFB01F40),
                  onSecondary = Color(0xFFFFFFFF),
                  secondaryContainer = Color(0xFFFFD9DF),
                  onSecondaryContainer = Color(0xFF720323),
                  tertiary = Color(0xFF875500),
                  onTertiary = Color(0xFFFFFFFF),
                  tertiaryContainer = Color(0xFFFFE2A4),
                  onTertiaryContainer = Color(0xFF593800),
                  surface = Color(0xFFFFFDF7),
                  background = Color(0xFFFAF7EC),
                  onBackground = Color(0xFF132F26),
                  onSurface = Color(0xFF132F26),
                  surfaceDim = Color(0xFFDDDCD0),
                  surfaceBright = Color(0xFFFFFDF7),
                  surfaceContainerLowest = Color(0xFFFFFFFF),
                  surfaceContainerLow = Color(0xFFF9F5E9),
                  surfaceContainer = Color(0xFFFAF7EC),
                  surfaceContainerHigh = Color(0xFFF4F0E2),
                  surfaceContainerHighest = Color(0xFFEAE7D9),
                  surfaceVariant = Color(0xFFE3ECDF),
                  onSurfaceVariant = Color(0xFF475D52),
                  outline = Color(0xFF6B7A70),
                  outlineVariant = Color(0xFFD6DCCD),
                  inverseSurface = Color(0xFF12392F),
                  inverseOnSurface = Color(0xFFFFF8E5),
                  surfaceTint = Color(0xFF00643E),
              )
    }
