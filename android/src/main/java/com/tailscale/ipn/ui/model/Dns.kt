// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.model

import kotlinx.serialization.Serializable

class DnsType {
  @Serializable
  data class Resolver(var Addr: String? = null, var BootstrapResolution: List<Addr>? = null)
}
