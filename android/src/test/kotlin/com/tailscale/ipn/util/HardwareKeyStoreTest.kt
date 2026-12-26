// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.util

import java.security.KeyStore
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify

class HardwareKeyStoreTest {
  @Test
  fun missingAliasReportsNoSuchKey() {
    val store = mock<KeyStore>()
    mockStatic(KeyStore::class.java).use { stores ->
      stores.`when`<KeyStore> { KeyStore.getInstance("AndroidKeyStore") }.thenReturn(store)
      val keys = HardwareKeyStore()
      assertThrows(NoSuchKeyException::class.java) { keys.load("missing") }
      verify(store).getEntry("missing", null)
    }
  }
}
