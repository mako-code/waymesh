// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal.LoginProfile
import com.tailscale.ipn.ui.model.Tailcfg
import org.junit.Assert.*
import org.junit.Test

class LoginProfileTest {
  private val blank = LoginProfile("", "", "", Tailcfg.UserProfile(), LocalUserID = "")
  private val signedIn = blank.copy(ID = "one")
  private var added = 0
  private var result: Result<LoginProfile>? = null

  private fun prepare(current: Result<LoginProfile>, add: Result<String> = Result.success("")) =
      useBlankProfile(
          { it(current) },
          {
            added++
            it(add)
          },
      ) {
        result = it
      }

  @Test
  fun signedInAccountIsKeptByAddingAProfileFirst() {
    prepare(Result.success(signedIn))
    assertEquals(1, added)
    assertTrue(result!!.isSuccess)
  }

  @Test
  fun blankProfileKeepsItsServer() {
    prepare(Result.success(blank))
    assertEquals(0, added)
    assertTrue(result!!.isSuccess)
  }

  @Test
  fun authKeyForAnExpiredAccountKeepsItsServer() {
    val expired = signedIn.copy(ControlURL = "https://headscale.example")
    prepare(Result.success(expired))
    val previous = result!!.getOrThrow()
    val prefs = authKeyPrefs(previous, Ipn.State.NeedsLogin)!!
    assertEquals("https://headscale.example", prefs.ControlURL)
    assertEquals(true, prefs.ControlURLSet)
    // While signed in, the key adds an account on the default server.
    assertNull(authKeyPrefs(previous, Ipn.State.Running))
    // A blank profile already holds its server.
    assertNull(authKeyPrefs(blank, Ipn.State.NeedsLogin))
  }

  @Test
  fun formNamesTheServerThatGetsTheKey() {
    val own = "https://headscale.example:8443"
    val tailscale = "controlplane.tailscale.com"
    assertEquals("headscale.example", authKeyHost(Ipn.State.NeedsLogin, own, null))
    assertEquals(tailscale, authKeyHost(Ipn.State.Running, own, null))
    assertEquals("managed.example", authKeyHost(Ipn.State.Running, own, "https://managed.example"))
    assertEquals(tailscale, authKeyHost(Ipn.State.NeedsLogin, null, null))
  }

  @Test
  fun failuresNeverContinueToLogin() {
    val error = IllegalStateException()
    prepare(Result.failure(error))
    assertEquals(0, added)
    assertSame(error, result!!.exceptionOrNull())
    prepare(Result.success(signedIn), Result.failure(error))
    assertEquals(1, added)
    assertSame(error, result!!.exceptionOrNull())
  }
}
