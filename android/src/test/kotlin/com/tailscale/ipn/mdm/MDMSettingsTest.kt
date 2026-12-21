// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.mdm

import java.io.File
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.isSubclassOf
import kotlin.reflect.jvm.jvmErasure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MDMSettingsTest {
  @Test
  fun everyDeclaredSettingIsLoaded() {
    val declared =
        MDMSettings::class
            .declaredMemberProperties
            .filter {
              it.visibility == KVisibility.PUBLIC &&
                  it.returnType.jvmErasure.isSubclassOf(MDMSetting::class)
            }
            .map { (it.call(MDMSettings) as MDMSetting<*>).key }
    assertTrue(declared.isNotEmpty())
    assertEquals(declared.sorted(), MDMSettings.allSettings.map { it.key }.sorted())
  }

  @Test
  fun consolesAreOfferedOnlyKnownPoliciesIncludingTheExpiryNotice() {
    val schema = File("src/main/res/xml/app_restrictions.xml").readText()
    val offered =
        Regex("android:key=\"([^\"]+)\"").findAll(schema).map { it.groupValues[1] }.toSet()
    assertEquals(emptySet<String>(), offered - MDMSettings.allSettingsByKey.keys)
    assertTrue(MDMSettings.keyExpirationNotice.key in offered)
  }
}
