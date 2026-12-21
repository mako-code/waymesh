// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.dataSource

import com.tailscale.ipn.ui.model.IpnLocal.LoginProfile
import com.tailscale.ipn.ui.model.Tailcfg
import org.junit.Assert.*
import org.junit.Test

class LoginProfileTest {
  private val blank = LoginProfile("", "", "", Tailcfg.UserProfile(), LocalUserID = "")
  private val signedIn = blank.copy(ID = "one")
  private var added = 0
  private var result: Result<Unit>? = null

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
