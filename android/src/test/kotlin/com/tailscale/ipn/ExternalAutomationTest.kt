// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.mdm.withTestPolicies
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

class ExternalAutomationTest {
  private val context: Context = mock {
    val prefs = MemoryPreferences()
    on { getSharedPreferences(any(), any()) } doReturn prefs
  }

  @Test
  fun rejectsOtherAppsUntilTheUserOptsIn() = withTestPolicies { policyPrefs ->
    MDMSettings.loadFrom(policyPrefs, null)

    assertFalse(ExternalAutomation.allowed(context))
    ExternalAutomation.setAllowed(context, true)
    assertTrue(ExternalAutomation.allowed(context))
    ExternalAutomation.setAllowed(context, false)
    assertFalse(ExternalAutomation.allowed(context))
  }

  @Test
  fun managedDeviceRejectsOtherAppsEvenAfterOptIn() = withTestPolicies { policyPrefs ->
    MDMSettings.loadFrom(policyPrefs, null)
    ExternalAutomation.setAllowed(context, true)
    assertTrue(ExternalAutomation.allowed(context))

    MDMSettings.loadFrom(policyPrefs, mock<Bundle> { on { isEmpty } doReturn false })

    assertFalse(ExternalAutomation.allowed(context))
  }
}

internal class MemoryPreferences : SharedPreferences {
  private val values = mutableMapOf<String, Any?>()
  var commitResult = true
  var commitError: RuntimeException? = null

  override fun getAll(): Map<String, *> = values.toMap()

  override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue

  override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? = defValues

  override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue

  override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue

  override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue

  override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue

  override fun contains(key: String) = key in values

  override fun edit(): SharedPreferences.Editor = Editor()

  override fun registerOnSharedPreferenceChangeListener(
      listener: SharedPreferences.OnSharedPreferenceChangeListener,
  ) {}

  override fun unregisterOnSharedPreferenceChangeListener(
      listener: SharedPreferences.OnSharedPreferenceChangeListener,
  ) {}

  private inner class Editor : SharedPreferences.Editor {
    private val pending = mutableMapOf<String, Any?>()

    override fun putString(key: String, value: String?) = apply { pending[key] = value }

    override fun putStringSet(key: String, values: Set<String>?) = apply { pending[key] = values }

    override fun putInt(key: String, value: Int) = apply { pending[key] = value }

    override fun putLong(key: String, value: Long) = apply { pending[key] = value }

    override fun putFloat(key: String, value: Float) = apply { pending[key] = value }

    override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }

    override fun remove(key: String) = apply { pending[key] = null }

    override fun clear() = apply { values.clear() }

    override fun commit(): Boolean {
      // Android updates the in-memory values even if the disk write fails.
      apply()
      commitError?.let { throw it }
      return commitResult
    }

    override fun apply() {
      pending.forEach { (key, value) ->
        if (value == null) values.remove(key) else values[key] = value
      }
      pending.clear()
    }
  }
}
