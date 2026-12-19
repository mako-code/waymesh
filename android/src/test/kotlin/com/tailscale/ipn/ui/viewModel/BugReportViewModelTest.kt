// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BugReportViewModelTest {
  @Test
  fun generatesNoReportIdWhileLogUploadIsOff() {
    val model = BugReportViewModel(loggingEnabled = { false })

    model.retry()

    assertFalse(model.logsUploaded)
    assertFalse(model.loading.value)
    assertFalse(model.failed.value)
    assertEquals("", model.bugReportID.value)
  }
}
