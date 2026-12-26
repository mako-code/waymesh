// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.tailscale.ipn.R

class ComposableStringFormatter(
    @param:StringRes val stringRes: Int = R.string.template,
    private vararg val params: Any,
    val quantity: Quantity? = null,
) {
  data class Quantity(@param:PluralsRes val resource: Int, val count: Int)

  constructor(string: String) : this(stringRes = R.string.template, string)

  @Composable
  fun getString(): String =
      if (quantity == null) stringResource(id = stringRes, *params)
      else pluralStringResource(quantity.resource, quantity.count, quantity.count)
}
