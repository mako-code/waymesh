// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui

object Links {
  const val WAYMESH_PROJECT = "https://github.com/mako-code/waymesh"
  const val WAYMESH_ISSUES = "$WAYMESH_PROJECT/issues/new/choose"
  const val SERVER_URL = "https://login.tailscale.com"
  const val ADMIN_URL = SERVER_URL + "/admin"
  const val PRIVACY_POLICY_URL = "https://tailscale.com/privacy-policy/"
  const val TERMS_URL = "https://tailscale.com/terms"
  const val LICENSES_URL = "https://tailscale.com/licenses/android"
  const val DELETE_ACCOUNT_URL =
      "https://login.tailscale.com/login?next_url=%2Fadmin%2Fsettings%2Fgeneral"
  const val TAILNET_LOCK_KB_URL = "https://tailscale.com/kb/1226/tailnet-lock/"
  const val SUPPORT_URL = "https://tailscale.com/contact/support#support-form"
  const val TAILDROP_KB_URL = "https://tailscale.com/kb/1106/taildrop"
  const val SUBNET_ROUTERS_KB_URL = "https://tailscale.com/kb/1019/subnets"
}
