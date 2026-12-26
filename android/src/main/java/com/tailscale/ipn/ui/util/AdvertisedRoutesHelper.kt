// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.util

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Prefix

internal fun List<Prefix>?.hasBothDefaultRoutes(): Boolean =
    this != null && "0.0.0.0/0" in this && "::/0" in this

object AdvertisedRoutesHelper {
  fun exitNodeOnFromPrefs(prefs: Ipn.Prefs): Boolean = prefs.AdvertiseRoutes.hasBothDefaultRoutes()
}
