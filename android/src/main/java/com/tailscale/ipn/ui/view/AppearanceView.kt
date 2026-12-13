// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.os.Build
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.components.*
import com.tailscale.ipn.ui.theme.LocalAppearance
import com.tailscale.ipn.ui.theme.LocalNight
import com.tailscale.ipn.ui.theme.Palette
import com.tailscale.ipn.ui.theme.motionEnabled
import com.tailscale.ipn.ui.theme.paletteColors
import kotlin.math.hypot

@Composable
fun AppearanceView(back: () -> Unit) {
  val appearance = LocalAppearance.current
  val motion = motionEnabled()
  var center by remember { mutableStateOf(Offset.Zero) }
  val frame = rememberGraphicsLayer()
  var radius by remember { mutableFloatStateOf(1f) }
  val systemDark = isSystemInDarkTheme()
  val dark = LocalNight.current
  // The chosen mode takes effect synchronously. A second tap during the reveal
  // cancels the old animation and publishes the latest choice immediately.
  LaunchedEffect(appearance.mode, appearance.palette, motion) {
    if (motion && radius < 1f) {
      animate(0f, 1f, animationSpec = tween(610, easing = WaymeshGlide)) { t, _ -> radius = t }
    }
    radius = 1f
  }
  val path = remember { Path() }
  val colors = MaterialTheme.colorScheme
  SettingsPage(
      R.string.wm_appearance,
      back,
      modifier =
          Modifier.drawWithContent {
            // Reuse a display list, without taking a screenshot or retaining a bitmap.
            if (!motion) {
              drawContent()
            } else if (radius >= 1f) {
              frame.record { this@drawWithContent.drawContent() }
              drawLayer(frame)
            } else {
              drawLayer(frame)
              path.reset()
              path.addOval(
                  Rect(
                      center,
                      hypot(
                          maxOf(center.x, size.width - center.x),
                          maxOf(center.y, size.height - center.y),
                      ) * radius,
                  ),
              )
              clipPath(path) { this@drawWithContent.drawContent() }
            }
          },
  ) {
    fun choose(palette: Palette, origin: Offset) {
      if (appearance.palette == palette) return
      center = origin
      radius = if (motion && radius >= 1f) 0f else 1f
      appearance.choose(palette)
    }

    Column(
        Modifier.verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(bottom = 16.dp),
    ) {
      NetworkHero(R.drawable.waymesh_mark, Modifier.height(114.dp))
      Panel {
        Row(Modifier.fillMaxWidth().selectableGroup().padding(5.dp)) {
          listOf(R.string.wm_system, R.string.wm_light, R.string.wm_dark).forEachIndexed { index, id
            ->
            val selected = appearance.mode == index
            val origin = remember { mutableStateOf(Offset.Zero) }
            Box(
                Modifier.weight(1f)
                    .trackCenter(origin)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (selected) colors.primaryContainer else colors.surface)
                    .selectable(selected, role = Role.RadioButton) {
                      if (!selected) {
                        center = origin.value
                        val targetDark = index == 2 || (index == 0 && systemDark)
                        radius = if (motion && radius >= 1f && targetDark != dark) 0f else 1f
                        appearance.select(index)
                      }
                    }
                    .heightIn(min = 48.dp)
                    .padding(6.dp),
                contentAlignment = Alignment.Center,
            ) {
              Text(
                  stringResource(id),
                  color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                  style = MaterialTheme.typography.bodyMedium,
                  textAlign = TextAlign.Center,
              )
            }
          }
        }
      }
      PaletteRow(::choose)
      Spacer(Modifier.height(18.dp))
      Panel {
        if (appearance.palette == Palette.Solstice) {
          ListItemSwitch(
              R.string.wm_snowfall,
              subtitle =
                  stringResource(
                      if (motion || !appearance.snowfall) R.string.wm_snowfall_hint
                      else R.string.wm_snow_still,
                  ),
              isOn = appearance.snowfall,
              onToggle = appearance::showSnow,
          )
        }
        ListItemSwitch(
            R.string.wm_motion,
            subtitle = stringResource(R.string.wm_motion_hint),
            isOn = appearance.motion,
            onToggle = appearance::animate,
        )
      }
    }
  }
}

private fun Modifier.trackCenter(state: MutableState<Offset>) = onGloballyPositioned {
  state.value = it.positionInRoot() + Offset(it.size.width * .5f, it.size.height * .5f)
}

@Composable
private fun Swatch(colors: ColorScheme, modifier: Modifier) {
  Canvas(modifier) {
    drawCircle(colors.secondary)
    drawArc(colors.primary, startAngle = 180f, sweepAngle = 180f, useCenter = true)
    drawArc(colors.tertiary, startAngle = 0f, sweepAngle = 90f, useCenter = true)
  }
}

@Composable
private fun PaletteRow(choose: (Palette, Offset) -> Unit) {
  val choices = remember { Palette.available(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) }
  Text(
      stringResource(R.string.wm_colors),
      Modifier.padding(start = 5.dp, top = 18.dp, bottom = 9.dp).semantics { heading() },
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
  )
  Row(
      Modifier.fillMaxWidth().selectableGroup().height(IntrinsicSize.Min),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    for (palette in choices) {
      val origin = remember { mutableStateOf(Offset.Zero) }
      val selected = palette == LocalAppearance.current.palette
      val swatch = paletteColors(palette, LocalNight.current)
      val c = MaterialTheme.colorScheme
      Surface(
          modifier = Modifier.weight(1f).fillMaxHeight(),
          shape = RoundedCornerShape(20.dp),
          color =
              if (selected) c.primary.copy(alpha = .09f).compositeOver(c.surface) else c.surface,
          border =
              if (selected) BorderStroke(2.dp, c.primary) else BorderStroke(1.dp, c.outlineVariant),
      ) {
        Column(
            Modifier.fillMaxHeight()
                .trackCenter(origin)
                .selectable(selected, role = Role.RadioButton) { choose(palette, origin.value) }
                .padding(vertical = 13.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Box(Modifier.fillMaxWidth().height(42.dp), contentAlignment = Alignment.Center) {
            if (palette == Palette.Solstice)
                Icon(
                    painterResource(R.drawable.wm_snow),
                    null,
                    Modifier.align(Alignment.TopEnd).padding(end = 5.dp).size(15.dp),
                    tint = swatch.tertiary,
                )
            Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
              Swatch(swatch, Modifier.fillMaxSize())
              if (selected)
                  Icon(
                      painterResource(R.drawable.check_circle),
                      null,
                      Modifier.size(23.dp)
                          .background(c.onPrimary, androidx.compose.foundation.shape.CircleShape),
                      tint = c.primary,
                  )
            }
          }
          Box(Modifier.weight(1f, fill = false), contentAlignment = Alignment.Center) {
            Text(
                stringResource(palette.title),
                style = MaterialTheme.typography.bodyMedium,
                color = c.onSurface,
                textAlign = TextAlign.Center,
            )
          }
        }
      }
    }
  }
}

@Composable
internal fun WaymeshLink(icon: Int, title: Int, onClick: () -> Unit, detail: String? = null) {
  val c = MaterialTheme.colorScheme
  Row(
      Modifier.fillMaxWidth()
          .clickable(onClick = onClick)
          .heightIn(min = 55.dp)
          .padding(horizontal = 16.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Icon(painterResource(icon), null, Modifier.size(21.dp), tint = c.onSurfaceVariant)
    Text(
        stringResource(title),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.weight(1f),
    )
    detail?.let {
      Text(
          it,
          Modifier.widthIn(max = 140.dp),
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          style = MaterialTheme.typography.bodySmall,
          color = c.onSurfaceVariant,
      )
    }
    Icon(painterResource(R.drawable.wm_next), null, Modifier.size(17.dp), tint = c.onSurfaceVariant)
  }
}

@Composable
internal fun SectionLabel(id: Int) {
  Text(
      stringResource(id),
      Modifier.padding(start = 5.dp, top = 18.dp, bottom = 8.dp),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
  )
}
