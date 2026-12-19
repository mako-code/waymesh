// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import com.tailscale.ipn.ui.dataSource.AuthKeyLoginDataSource
import com.tailscale.ipn.ui.dataSource.CustomControlURLLoginDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CustomLoginViewModelTest {
  private val pending = mutableListOf<(Result<Unit>) -> Unit>()

  @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

  @After fun tearDown() = Dispatchers.resetMain()

  @Test
  fun authKeyDoubleSubmitStartsOneLoginUntilTheFirstFinishes() {
    val model =
        LoginWithAuthKeyViewModel(
            object : AuthKeyLoginDataSource {
              override fun loginWithAuthKey(
                  scope: CoroutineScope,
                  authKey: String,
                  completionHandler: (Result<Unit>) -> Unit,
              ) {
                pending += completionHandler
              }
            },
        )

    model.setAuthKey("tskey-auth-a") {}
    model.setAuthKey("tskey-auth-a") {}
    assertEquals(1, pending.size)

    pending.single()(Result.failure(Exception("offline")))
    model.setAuthKey("tskey-auth-a") {}
    assertEquals(2, pending.size)
  }

  @Test
  fun controlUrlDoubleSubmitStartsOneLoginUntilTheFirstFinishes() {
    val model =
        LoginWithCustomControlURLViewModel(
            object : CustomControlURLLoginDataSource {
              override fun loginWithCustomControlURL(
                  scope: CoroutineScope,
                  controlURL: String,
                  completionHandler: (Result<Unit>) -> Unit,
              ) {
                pending += completionHandler
              }
            },
        )

    model.setControlURL("https://hs.example.com") {}
    model.setControlURL("https://hs.example.com") {}
    assertEquals(1, pending.size)

    pending.single()(Result.success(Unit))
    model.setControlURL("https://hs.example.com") {}
    assertEquals(2, pending.size)
  }
}
