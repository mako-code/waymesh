// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.theme

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

private val WaymeshShapes =
    Shapes(
        extraSmall = RoundedCornerShape(14.dp),
        small = RoundedCornerShape(16.dp),
        medium = RoundedCornerShape(20.dp),
    )

internal fun ComponentActivity.configureWaymeshWindow() {
  enableEdgeToEdge(navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK))
}

@Composable
fun AppTheme(useDarkTheme: Boolean? = null, content: @Composable() () -> Unit) {
  val preferences = rememberAppearance()
  val dark =
      useDarkTheme
          ?: when (preferences.mode) {
            1 -> false
            2 -> true
            else -> isSystemInDarkTheme()
          }
  val colors = paletteColors(preferences.palette, dark)

  val typography = remember {
    val base = Typography()
    base.copy(
        titleLarge =
            base.titleLarge.copy(
                fontSize = 23.sp,
                fontWeight = FontWeight.Normal,
                letterSpacing = (-0.6).sp,
            ),
        titleMedium =
            base.titleMedium.copy(
                fontSize = 18.sp,
                lineHeight = 24.sp,
                fontWeight = FontWeight.Normal,
                letterSpacing = (-0.3).sp,
            ),
        bodyLarge = base.bodyLarge.copy(fontSize = 16.sp, letterSpacing = (-0.15).sp),
        bodyMedium =
            base.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        bodySmall = base.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, letterSpacing = 0.sp),
    )
  }

  val activity = LocalActivity.current as? ComponentActivity

  LaunchedEffect(activity, dark) {
    activity?.window?.let { window ->
      WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !dark
    }
  }

  CompositionLocalProvider(LocalAppearance provides preferences, LocalNight provides dark) {
    BatteryAware {
      MaterialTheme(
          colorScheme = colors,
          typography = typography,
          shapes = WaymeshShapes,
          content = content,
      )
    }
  }
}

@Composable
internal fun paletteColors(palette: Palette, dark: Boolean): ColorScheme {
  val base = if (dark) DarkColors else LightColors
  return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && palette == Palette.Device) {
    val context = LocalContext.current
    // Android provides the user's selected palette, including contrast and
    // wallpaper changes. Keep Waymesh's neutral cards and semantic colors.
    remember(context, LocalConfiguration.current, dark) {
      val accents = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
      base.copy(
          primary = accents.primary,
          onPrimary = accents.onPrimary,
          primaryContainer = accents.primaryContainer,
          onPrimaryContainer = accents.onPrimaryContainer,
          inversePrimary = accents.inversePrimary,
          secondary = accents.secondary,
          onSecondary = accents.onSecondary,
          secondaryContainer = accents.secondaryContainer,
          onSecondaryContainer = accents.onSecondaryContainer,
          tertiary = accents.tertiary,
          onTertiary = accents.onTertiary,
          tertiaryContainer = accents.tertiaryContainer,
          onTertiaryContainer = accents.onTertiaryContainer,
      )
    }
  } else remember(palette, dark) { base.applyPalette(palette, dark) }
}

private val LightColors =
    lightColorScheme(
        secondary = Color(0xFF54655E),
        secondaryContainer = Color(0xFFE0F1E9),
        onSecondaryContainer = Color(0xFF005C46),
        primary = Color(0xFF00694F),
        tertiary = Color(0xFF008177),
        onPrimary = Color(0xFFFFFFFF), // white
        primaryContainer = Color(0xFFE0F1E9),
        onPrimaryContainer = Color(0xFF005C46),
        error = Color(0xFFB22C30), // red-500
        onError = Color(0xFFFFFFFF), // white
        errorContainer = Color(0xFFFEF6F3), // red-0
        onErrorContainer = Color(0xFF930921), // red-600
        surfaceDim = Color(0xFFF6F6F3), // gray-100
        surface = Color(0xFFFFFFFF), // white,
        background = Color(0xFFF6F6F3), // gray-100
        surfaceBright = Color(0xFFFFFFFF), // white
        surfaceContainerLowest = Color(0xFFFFFFFF), // white
        surfaceContainerLow = Color(0xFFF6F6F3), // gray-100
        surfaceContainer = Color(0xFFF6F6F3), // gray-100
        surfaceContainerHigh = Color(0xFFF6F6F3), // gray-100
        surfaceContainerHighest = Color(0xFFF6F6F3), // gray-100
        surfaceVariant = Color(0xFFEAECE8),
        onSurface = Color(0xFF212321),
        onSurfaceVariant = Color(0xFF656963),
        outline = Color(0xFF706E6D), // gray-500
        outlineVariant = Color(0xFFE7E8E4),
        inverseSurface = Color(0xFF232222), // gray-800
        inverseOnSurface = Color(0xFFFFFFFF), // white
        scrim = Color(0xAA000000), // black
    )

private val DarkColors =
    darkColorScheme(
        secondary = Color(0xFFB7CCC1),
        secondaryContainer = Color(0xFF243F34),
        onSecondaryContainer = Color(0xFF8AD6B8),
        primary = Color(0xFF8AD6B8),
        tertiary = Color(0xFFDEFF87),
        onPrimary = Color(0xFF102B20),
        primaryContainer = Color(0xFF243F34),
        onPrimaryContainer = Color(0xFF8AD6B8),
        error = Color(0xFFEF5350), // red-400
        onError = Color(0xFFFFFFFF), // white
        errorContainer = Color(0xFF511E23),
        onErrorContainer = Color(0xFFFFDAD9),
        surfaceDim = Color(0xFF1f1e1e), // gray-900
        surface = Color(0xFF202220),
        background = Color(0xFF171918),
        surfaceBright = Color(0xFF444342), // gray-600
        surfaceContainerLowest = Color(0xFF1f1e1e), // gray-900
        surfaceContainerLow = Color(0xFF232222), // gray-800
        surfaceContainer = Color(0xFF171918),
        surfaceContainerHigh = Color(0xFF232222), // gray-800
        surfaceContainerHighest = Color(0xFF2e2d2d), // gray-700
        surfaceVariant = Color(0xFF30332F),
        onSurface = Color(0xFFF2F3EF),
        onSurfaceVariant = Color(0xFFB0B3AC),
        outline = Color(0xFF706E6D), // gray-500
        outlineVariant = Color(0xFF343733),
        inverseSurface = Color(0xFFEDEBEA), // gray-200
        inverseOnSurface = Color(0xFF000000), // black
        scrim = Color(0xAA000000), // black
    )

val ColorScheme.warning: Color
  @Composable
  get() =
      if (LocalNight.current) {
        Color(0xFFBB5504) // yellow-400
      } else {
        Color(0xFFD97917) // yellow-300
      }

val ColorScheme.onWarning: Color
  get() = Color(0xFFFFFFFF) // white

val ColorScheme.warningContainer: Color
  @Composable get() = if (LocalNight.current) Color(0xFF49330F) else Color(0xFFFFEDCD)

val ColorScheme.onWarningContainer: Color
  @Composable get() = if (LocalNight.current) Color(0xFFFFDEA3) else Color(0xFF633909)

val ColorScheme.success: Color
  get() = Color(0xFF0A825D) // green-400

val ColorScheme.onSuccess: Color
  get() = Color(0xFFFFFFFF) // white

val ColorScheme.successContainer: Color
  get() = Color(0xFFEFFEEC) // green-0

val ColorScheme.onSuccessContainer: Color
  get() = Color(0xFF0E4B3B) // green-600

val ColorScheme.on: Color
  get() = Color(0xFF1CA672) // green-300

val ColorScheme.off: Color
  @Composable
  get() =
      if (LocalNight.current) {
        Color(0xFF444342) // gray-600
      } else {
        Color(0xFFD9D6D5) // gray-300
      }

val ColorScheme.link: Color
  get() = onPrimaryContainer

val ColorScheme.customError: Color
  @Composable
  get() =
      if (LocalNight.current) {
        Color(0xFF940821) // red-600
      } else {
        Color(0xFFB22D30) // red-500
      }

val ColorScheme.customErrorContainer: Color
  @Composable
  get() =
      if (LocalNight.current) {
        Color(0xFF760012) // red-700
      } else {
        Color(0xFF940821) // red-600
      }

/**
 * Main color scheme for list items, uses onPrimaryContainer color for leading and trailing icons.
 */
val ColorScheme.listItem: ListItemColors
  @Composable
  get() {
    val default = ListItemDefaults.colors()
    return ListItemColors(
        containerColor = default.containerColor,
        headlineColor = default.headlineColor,
        leadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
        overlineColor = default.overlineColor,
        supportingTextColor = default.supportingTextColor,
        trailingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
        disabledHeadlineColor = default.disabledHeadlineColor,
        disabledLeadingIconColor = default.disabledLeadingIconColor,
        disabledTrailingIconColor = default.disabledTrailingIconColor,
    )
  }

/** Like listItem, but with the overline content using the onSurface color. */
val ColorScheme.titledListItem: ListItemColors
  @Composable
  get() {
    val default = listItem
    return ListItemColors(
        containerColor = default.containerColor,
        headlineColor = default.headlineColor,
        leadingIconColor = default.leadingIconColor,
        overlineColor = MaterialTheme.colorScheme.onSurface,
        supportingTextColor = default.supportingTextColor,
        trailingIconColor = default.trailingIconColor,
        disabledHeadlineColor = default.disabledHeadlineColor,
        disabledLeadingIconColor = default.disabledLeadingIconColor,
        disabledTrailingIconColor = default.disabledTrailingIconColor,
    )
  }

/** Color scheme for disabled list items. */
val ColorScheme.disabledListItem: ListItemColors
  @Composable
  get() {
    val default = ListItemDefaults.colors()
    return ListItemColors(
        containerColor = default.containerColor,
        headlineColor = MaterialTheme.colorScheme.disabled,
        leadingIconColor = default.leadingIconColor,
        overlineColor = default.overlineColor,
        supportingTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
        trailingIconColor = default.trailingIconColor,
        disabledHeadlineColor = default.disabledHeadlineColor,
        disabledLeadingIconColor = default.disabledLeadingIconColor,
        disabledTrailingIconColor = default.disabledTrailingIconColor,
    )
  }

/** Color scheme for list items that should be styled as a surface container. */
val ColorScheme.surfaceContainerListItem: ListItemColors
  @Composable
  get() {
    val default = ListItemDefaults.colors()
    return ListItemColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        headlineColor = MaterialTheme.colorScheme.onSurface,
        leadingIconColor = MaterialTheme.colorScheme.onSurface,
        overlineColor = MaterialTheme.colorScheme.onSurfaceVariant,
        supportingTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
        trailingIconColor = MaterialTheme.colorScheme.onSurface,
        disabledHeadlineColor = default.disabledHeadlineColor,
        disabledLeadingIconColor = default.disabledLeadingIconColor,
        disabledTrailingIconColor = default.disabledTrailingIconColor,
    )
  }

/** Color scheme for list items that should be styled as a primary item. */
val ColorScheme.primaryListItem: ListItemColors
  @Composable
  get() {
    val default = ListItemDefaults.colors()
    return ListItemColors(
        containerColor = MaterialTheme.colorScheme.primary,
        headlineColor = MaterialTheme.colorScheme.onPrimary,
        leadingIconColor = MaterialTheme.colorScheme.onPrimary,
        overlineColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.7f),
        supportingTextColor = MaterialTheme.colorScheme.onPrimary,
        trailingIconColor = MaterialTheme.colorScheme.onPrimary,
        disabledHeadlineColor = default.disabledHeadlineColor,
        disabledLeadingIconColor = default.disabledLeadingIconColor,
        disabledTrailingIconColor = default.disabledTrailingIconColor,
    )
  }

/** Color scheme for list items that should be styled as a warning item. */
val ColorScheme.warningListItem: ListItemColors
  @Composable
  get() {
    val default = ListItemDefaults.colors()
    return ListItemColors(
        containerColor = MaterialTheme.colorScheme.warning,
        headlineColor = MaterialTheme.colorScheme.onPrimary,
        leadingIconColor = MaterialTheme.colorScheme.onPrimary,
        overlineColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.8f),
        supportingTextColor = MaterialTheme.colorScheme.onPrimary,
        trailingIconColor = MaterialTheme.colorScheme.onPrimary,
        disabledHeadlineColor = default.disabledHeadlineColor,
        disabledLeadingIconColor = default.disabledLeadingIconColor,
        disabledTrailingIconColor = default.disabledTrailingIconColor,
    )
  }

/** Color scheme for list items that should be styled as an error item. */
val ColorScheme.errorListItem: ListItemColors
  @Composable
  get() {
    val default = ListItemDefaults.colors()
    return ListItemColors(
        containerColor = MaterialTheme.colorScheme.customError,
        headlineColor = MaterialTheme.colorScheme.onPrimary,
        leadingIconColor = MaterialTheme.colorScheme.onPrimary,
        overlineColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.8f),
        supportingTextColor = MaterialTheme.colorScheme.onPrimary,
        trailingIconColor = MaterialTheme.colorScheme.onPrimary,
        disabledHeadlineColor = default.disabledHeadlineColor,
        disabledLeadingIconColor = default.disabledLeadingIconColor,
        disabledTrailingIconColor = default.disabledTrailingIconColor,
    )
  }

/** Main color scheme for top app bar, styles it as a surface container. */
val ColorScheme.topAppBar: TopAppBarColors
  @Composable
  get() =
      TopAppBarDefaults.topAppBarColors()
          .copy(
              containerColor = MaterialTheme.colorScheme.surfaceContainer,
              navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
              titleContentColor = MaterialTheme.colorScheme.onSurface,
          )

val ColorScheme.secondaryButton: ButtonColors
  @Composable
  get() {
    val defaults = ButtonDefaults.buttonColors()
    if (LocalNight.current) {
      return ButtonColors(
          containerColor = Color(0xFF4B70CC), // blue-500
          contentColor = Color(0xFFFFFFFF), // white
          disabledContainerColor = defaults.disabledContainerColor,
          disabledContentColor = defaults.disabledContentColor,
      )
    } else {
      return ButtonColors(
          containerColor = Color(0xFF5A82DC), // blue-400
          contentColor = Color(0xFFFFFFFF), // white
          disabledContainerColor = defaults.disabledContainerColor,
          disabledContentColor = defaults.disabledContentColor,
      )
    }
  }

val ColorScheme.errorButton: ButtonColors
  @Composable
  get() {
    val defaults = ButtonDefaults.buttonColors()
    if (LocalNight.current) {
      return ButtonColors(
          containerColor = Color(0xFFB22D30), // red-500
          contentColor = Color(0xFFFFFFFF), // white
          disabledContainerColor = defaults.disabledContainerColor,
          disabledContentColor = defaults.disabledContentColor,
      )
    } else {
      return ButtonColors(
          containerColor = Color(0xFFD04841), // red-400
          contentColor = Color(0xFFFFFFFF), // white
          disabledContainerColor = defaults.disabledContainerColor,
          disabledContentColor = defaults.disabledContentColor,
      )
    }
  }

val ColorScheme.warningButton: ButtonColors
  @Composable
  get() {
    val defaults = ButtonDefaults.buttonColors()
    if (LocalNight.current) {
      return ButtonColors(
          containerColor = Color(0xFFD97917), // yellow-300
          contentColor = Color(0xFFFFFFFF), // white
          disabledContainerColor = defaults.disabledContainerColor,
          disabledContentColor = defaults.disabledContentColor,
      )
    } else {
      return ButtonColors(
          containerColor = Color(0xFFE5993E), // yellow-200
          contentColor = Color(0xFFFFFFFF), // white
          disabledContainerColor = defaults.disabledContainerColor,
          disabledContentColor = defaults.disabledContentColor,
      )
    }
  }

val ColorScheme.defaultTextColor: Color
  @Composable
  get() =
      if (LocalNight.current) {
        Color.White
      } else {
        Color.Black
      }

val ColorScheme.exitNodeToggleButton: ButtonColors
  @Composable
  get() {
    val defaults = ButtonDefaults.buttonColors()
    return if (LocalNight.current) {
      ButtonColors(
          containerColor = Color(0xFF444342), // grey-600
          contentColor = Color(0xFFFFFFFF), // white
          disabledContainerColor = defaults.disabledContainerColor,
          disabledContentColor = defaults.disabledContentColor,
      )
    } else {
      ButtonColors(
          containerColor = Color(0xFFEDEBEA), // grey-300
          contentColor = Color(0xFF000000), // black
          disabledContainerColor = defaults.disabledContainerColor,
          disabledContentColor = defaults.disabledContentColor,
      )
    }
  }

val ColorScheme.disabled: Color
  get() = Color(0xFFAFACAB) // gray-400

val ColorScheme.searchBarColors: TextFieldColors
  @Composable
  get() {
    return OutlinedTextFieldDefaults.colors(
        focusedLeadingIconColor = MaterialTheme.colorScheme.onSurface,
        unfocusedLeadingIconColor = MaterialTheme.colorScheme.onSurface,
        focusedTextColor = MaterialTheme.colorScheme.onSurface,
        unfocusedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
        disabledTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
        focusedBorderColor = Color.Transparent,
        unfocusedBorderColor = Color.Transparent,
    )
  }

val TextStyle.short: TextStyle
  get() = copy(lineHeight = 20.sp)

val Typography.minTextSize: TextUnit
  get() = 10.sp
