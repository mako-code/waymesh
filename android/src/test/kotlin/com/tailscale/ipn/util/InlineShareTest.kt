// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InlineShareTest {
  private val basename = "0".repeat(32)

  @Test
  fun validUtf8RoundTripsEvenWithALiteralReplacementCharacter() {
    for (share in
        listOf(
            InlineShare(InlineShare.Kind.TEXT, "café \uFFFD"),
            InlineShare(InlineShare.Kind.URL, "https://example.com/?q=café&lang=fr"),
        )) {
      assertEquals(share, InlineShare.decode("$basename.${share.kind.extension}", share.encoded()))
    }
  }

  @Test
  fun malformedUtf8FallsBackToAnOrdinaryFile() {
    val invalid = byteArrayOf(0xff.toByte())
    assertNull(InlineShare.decode("$basename.txt", "text".toByteArray() + invalid))
    val shortcut = InlineShare(InlineShare.Kind.URL, "https://example.com").encoded()
    assertNull(InlineShare.decode("$basename.url", shortcut + invalid))
  }

  @Test
  fun shortcutUsesOnlyTheUrlFieldInTheInternetShortcutSection() {
    val shortcut =
        """
        [Other]
        URL=https://other.example
        [internetshortcut]
        ;URL=https://comment.example
        OtherURL=https://wrong.example
        uRl = https://right.example/?q=a=b
        """
            .trimIndent()
    assertEquals(
        InlineShare(InlineShare.Kind.URL, "https://right.example/?q=a=b"),
        InlineShare.decode("$basename.URL", shortcut.toByteArray()),
    )
  }

  @Test
  fun shortcutWithoutAUsableUrlFallsBackToAnOrdinaryFile() {
    for (entry in
        listOf(
            ";URL=https://comment.example",
            "OtherURL=https://wrong.example",
            "URL=  ",
            "[Other]\nURL=https://other.example",
        )) {
      assertNull(InlineShare.decode("$basename.url", "[InternetShortcut]\n$entry".toByteArray()))
    }
  }
}
