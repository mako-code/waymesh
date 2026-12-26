// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnLocal.LoginProfile
import com.tailscale.ipn.ui.model.Tailcfg
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class LoginProfileTest {
  private val blank = LoginProfile("", "", "", Tailcfg.UserProfile(), LocalUserID = "")
  private val signedIn = blank.copy(ID = "one")
  private var added = 0

  private suspend fun prepare(
      current: Result<LoginProfile>,
      add: Result<String> = Result.success(""),
  ) =
      useBlankProfile(
          { it(current) },
          {
            added++
            it(add)
          },
      )

  @Test
  fun signedInAccountIsKeptByAddingAProfileFirst() = runTest {
    assertEquals(signedIn, prepare(Result.success(signedIn)).getOrThrow())
    assertEquals(1, added)
  }

  @Test
  fun blankProfileKeepsItsServer() = runTest {
    val profile = blank.copy(ControlURL = "https://headscale.example")
    val previous = prepare(Result.success(profile)).getOrThrow()
    assertEquals(0, added)
    assertTrue(previous.isEmpty())
    assertEquals("https://headscale.example", previous.ControlURL)
    assertNull(authKeyPrefs(previous, Ipn.State.NeedsLogin))
  }

  @Test
  fun authKeyForAnExpiredAccountKeepsItsServer() = runTest {
    val expired = signedIn.copy(ControlURL = "https://headscale.example")
    val previous = prepare(Result.success(expired)).getOrThrow()
    val prefs = authKeyPrefs(previous, Ipn.State.NeedsLogin)!!
    assertEquals("https://headscale.example", prefs.ControlURL)
    assertEquals(true, prefs.ControlURLSet)
    // While signed in, the key adds an account on the default server.
    assertNull(authKeyPrefs(previous, Ipn.State.Running))
  }

  @Test
  fun accountLabelsOnlyShowCustomServers() {
    fun hostname(server: String?) = signedIn.copy(ControlURL = server).customControlServerHostname()
    assertNull(hostname(null))
    assertNull(hostname(""))
    for (host in listOf("login.tailscale.com", "controlplane.tailscale.com")) {
      assertNull(hostname("https://$host"))
      assertNull(hostname("https://$host/"))
      assertEquals(host, hostname("https://$host:8443"))
      assertEquals(host, hostname("https://$host/custom"))
    }
    assertEquals("headscale.example", hostname("https://headscale.example:8443/"))
    assertNull(hostname("invalid"))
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
  fun failuresNeverContinueToLogin() = runTest {
    val readError = IllegalStateException("profile read")
    assertSame(readError, prepare(Result.failure(readError)).exceptionOrNull())
    assertEquals(0, added)
    val addError = IllegalStateException("profile add")
    assertSame(
        addError,
        prepare(Result.success(signedIn), Result.failure(addError)).exceptionOrNull(),
    )
    assertEquals(1, added)
  }
}
