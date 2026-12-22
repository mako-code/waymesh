// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.junit.Test
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

class TaildropSendServiceTest {
  @Test
  fun accessIsHeldUntilTheLastTransferEnds() {
    val context = mock<Context>()
    val clip = mock<ClipData>()
    mockStatic(ClipData::class.java).use { clips ->
      clips.`when`<ClipData> { ClipData.newRawUri(any(), any()) }.thenReturn(clip)
      mockConstruction(ClipData.Item::class.java).use {
        mockConstruction(Intent::class.java).use { intents ->
          TaildropSendService.holdAccess(context, emptyList())()
          verify(context, never()).startService(any())

          val first = TaildropSendService.holdAccess(context, List(3) { mock<Uri>() })
          verify(clip, times(2)).addItem(any())
          verify(intents.constructed().single()).clipData = clip
          verify(intents.constructed().single()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
          val second = TaildropSendService.holdAccess(context, listOf(mock<Uri>()))
          verify(context, times(2)).startService(any())

          second()
          verify(context, never()).stopService(any())
          first()
          verify(context).stopService(any())
        }
      }
    }
  }
}
