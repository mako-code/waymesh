// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.tailscale.ipn.ui.dataSource.AuthKeyLoginDataSource
import com.tailscale.ipn.ui.dataSource.CustomControlURLLoginDataSource
import com.tailscale.ipn.ui.view.collectAccountCompletions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CustomLoginViewModelTest {
  private val pending = mutableListOf<(Result<Unit>) -> Unit>()

  private class Screen : LifecycleOwner {
    override val lifecycle = LifecycleRegistry.createUnsafe(this)
  }

  @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

  @After fun tearDown() = Dispatchers.resetMain()

  private fun keyForm() =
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

  @Test
  fun keyAcceptedBetweenActivitiesReturnsOnlyTheRecreatedDestinationHome() = runTest {
    val model = keyForm()
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val old = Screen()
    old.lifecycle.currentState = Lifecycle.State.RESUMED
    backgroundScope.launch(dispatcher) {
      old.lifecycle.collectAccountCompletions(model.completion, { fail("old activity") }) {
        fail()
      }
    }
    model.setAuthKey("key")
    old.lifecycle.currentState = Lifecycle.State.DESTROYED
    pending.single()(Result.success(Unit))
    val current = Screen()
    var homes = 0
    backgroundScope.launch(dispatcher) {
      current.lifecycle.collectAccountCompletions(model.completion, { homes++ }) { fail() }
    }
    current.lifecycle.currentState = Lifecycle.State.STARTED
    assertEquals(0, homes)
    current.lifecycle.currentState = Lifecycle.State.RESUMED
    assertEquals(1, homes)
    assertNull(model.completion.value)
    current.lifecycle.currentState = Lifecycle.State.STARTED
    current.lifecycle.currentState = Lifecycle.State.RESUMED
    assertEquals(1, homes)
    current.lifecycle.currentState = Lifecycle.State.DESTROYED
  }

  @Test
  fun authKeyDoubleSubmitStartsOneLoginUntilTheFirstFinishes() {
    val model = keyForm()

    model.setAuthKey("tskey-auth-a")
    model.setAuthKey("tskey-auth-a")
    assertEquals(1, pending.size)

    pending.single()(Result.failure(Exception("offline")))
    assertNull(model.completion.value)
    model.setAuthKey("tskey-auth-a")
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

    model.setControlURL("https://hs.example.com")
    model.setControlURL("https://hs.example.com")
    assertEquals(1, pending.size)

    pending.single()(Result.success(Unit))
    assertEquals(AccountCompletion.Home, model.completion.value)
    model.setControlURL("https://hs.example.com")
    assertEquals(2, pending.size)
  }
}
