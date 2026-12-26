// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import android.os.Bundle
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.withTestPolicies
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.mockito.kotlin.mock

class BugReportViewModelTest {
  @Test
  fun generatesNoReportIfUploadWasDisabledWhileTheScreenWasOpen() = runTest {
    withTestPolicies { policyPrefs ->
      MDMSettings.loadFrom(policyPrefs, mock<Bundle>())
      val model = BugReportViewModel { MDMSettings.isMDMConfigured }
      val observed = mutableListOf<Boolean>()
      backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        model.logsUploaded.take(2).toList(observed)
      }
      MDMSettings.loadFrom(policyPrefs, null)
      yield()
      model.retry()

      assertEquals(listOf(true, false), observed)
      assertFalse(model.loading.value)
      assertFalse(model.failed.value)
      assertEquals("", model.bugReportID.value)
    }
  }
}
