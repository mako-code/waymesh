// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

// Resolve long account labels during measurement. Changing state from
// onTextLayout used to take one frame per size and could leave text hidden
// indefinitely when even the smallest size overflowed.
@Composable
internal fun AutoResizingText(
    text: String,
    minFontSize: TextUnit,
    style: TextStyle,
) {
  Text(
      text = text,
      style = style,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      autoSize = TextAutoSize.StepBased(minFontSize, style.fontSize, stepSize = 1.sp),
  )
}
