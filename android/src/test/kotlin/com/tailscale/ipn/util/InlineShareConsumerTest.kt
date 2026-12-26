// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.withSettings
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

class InlineShareConsumerTest {
  @Test
  fun failedOrUnavailableDeleteIsLoggedWithoutUndoingASuccessfulOpen() {
    val context = mock<Context>()
    val link = mock<Uri> { on { scheme } doReturn "mailto" }
    val uri = mock<Uri>()
    val file = mock<DocumentFile> { on { delete() } doReturn false }
    val share =
        PendingInlineShare(
            kind = InlineShare.Kind.URL,
            content = "mailto:a@example.com",
            uri = "content://files/link.url",
        )
    val original = TSLog.libtailscaleWrapper
    val logger = mock<TSLog.LibtailscaleWrapper>()
    TSLog.libtailscaleWrapper = logger
    try {
      mockStatic(Uri::class.java).use { uris ->
        uris.`when`<Uri> { Uri.parse(share.content) }.thenReturn(link)
        uris.`when`<Uri> { Uri.parse(share.uri!!) }.thenReturn(uri)
        mockStatic(DocumentFile::class.java).use { docs ->
          docs
              .`when`<DocumentFile?> { DocumentFile.fromSingleUri(context, uri) }
              .thenReturn(file, null)
          mockConstruction(Intent::class.java, withSettings().defaultAnswer(RETURNS_SELF)).use {
              intents ->
            assertTrue(InlineShareConsumer.consume(context, share))
            verify(context).startActivity(intents.constructed().single())
          }
          verify(file).delete()
          InlineShareConsumer.dismiss(context, share)
          verify(logger, times(2)).sendLog("InlineShareConsumer", "deleteSavedFile failed")
        }
      }
    } finally {
      TSLog.libtailscaleWrapper = original
    }
  }
}
