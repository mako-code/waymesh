// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
internal fun runViewModelTest(test: suspend TestScope.() -> Unit) = runTest {
  Dispatchers.setMain(StandardTestDispatcher(testScheduler))
  try {
    test()
  } finally {
    Dispatchers.resetMain()
  }
}

// A timed-out test is already cancelled. Finish teardown before releasing the Main dispatcher.
internal suspend fun ViewModel.stopAndJoin(observer: Job? = null) {
  withContext(NonCancellable) {
    observer?.cancelAndJoin()
    viewModelScope.coroutineContext.job.cancelAndJoin()
  }
}
