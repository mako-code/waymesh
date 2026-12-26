// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import org.junit.Assert.assertEquals
import org.junit.Test

class ShareActivityTest {
  private val link = "https://example.com/page#:~:text=selected%20text"

  @Test
  fun stripsOnlyTheLinkAtTheEndOfAQuotedSelection() {
    val snippet = "selected text\nfrom \"another\" line"
    assertEquals(snippet, stripChromeHighlightedTextShare("\"$snippet\"\r\n $link"))
  }

  @Test
  fun keepsOrdinaryMessagesWithTextFragmentLinksIntact() {
    for (message in
        listOf(
            "First paragraph\n$link\nLast paragraph",
            "\"A quote\"\n$link\nLast paragraph",
            "Unquoted text\n$link",
            "\"A quote\"\nhttps://example.com/page",
            "\"\"\n$link",
        )) {
      assertEquals(message, stripChromeHighlightedTextShare(message))
    }
  }
}
