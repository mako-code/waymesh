// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextDnsTest {
  @Test
  fun acceptsEveryAddressNextDnsShows() {
    for (text in
        listOf(
            "00a1b2",
            " 00A1B2 ",
            "00a1b2.dns.nextdns.io",
            "my-phone-00a1b2.dns.nextdns.io",
            "  MY-TV-00A1B2.DNS.NEXTDNS.IO  ",
            "https://dns.nextdns.io/00a1b2",
            "HTTPS://DNS.NEXTDNS.IO/00A1B2/",
            "https://dns.nextdns.io/00a1b2/My%20Phone",
            "https://dns.nextdns.io/00a1b2/devices/phone",
        )) assertEquals(text, "00a1b2", nextDnsProfileId(text))
  }

  @Test
  fun rejectsAnythingElse() {
    for (text in
        listOf(
            "",
            "a1b2",
            "00a1b2c",
            "zzzzzz",
            "dns.nextdns.io",
            "00a1b2.dns.example",
            "00a1b2 x",
            "junk-00a1b2",
            "00a1b2/garbage",
            "00a1b2.dns.nextdns.io/path",
            "https://dns.nextdns.io/my-phone-00a1b2",
            "https://dns.nextdns.io/00a1b2.dns.nextdns.io",
            "https://dns.nextdns.io.example/00a1b2",
            "http://dns.nextdns.io/00a1b2",
        )) assertNull(
        text,
        nextDnsProfileId(text),
    )
  }

  @Test
  fun profileReplacesTheNetworksServers() {
    val network = listOf("192.0.2.1", "192.0.2.2")
    assertEquals("192.0.2.1 192.0.2.2 ", upstreamDns(null, false, network))
    assertEquals("https://dns.nextdns.io/00a1b2", upstreamDns("00a1b2", false, network))
    assertEquals("192.0.2.1 192.0.2.2 ", upstreamDns("00a1b2", true, network))
  }

  @Test
  fun saysWhatAnswersInsteadOfTheProfile() {
    fun status(
        profile: String? = "00a1b2",
        running: Boolean = true,
        privateDns: Boolean = false,
        tailscaleDns: Boolean = true,
        exitNode: Boolean = false,
        tailnetServers: Boolean? = false,
    ) = nextDnsStatus(profile, running, privateDns, tailscaleDns, exitNode, tailnetServers)
    assertEquals(NextDnsStatus.ON, status())
    assertEquals(NextDnsStatus.OFF, status(profile = null))
    assertEquals(NextDnsStatus.DISCONNECTED, status(running = false))
    assertEquals(NextDnsStatus.PRIVATE_DNS, status(privateDns = true, running = false))
    assertEquals(NextDnsStatus.TAILSCALE_DNS_OFF, status(tailscaleDns = false))
    assertEquals(NextDnsStatus.EXIT_NODE, status(exitNode = true))
    assertEquals(NextDnsStatus.TAILNET, status(tailnetServers = true))
    assertEquals(NextDnsStatus.UNKNOWN, status(tailnetServers = null))
    assertEquals(NextDnsStatus.OFF, status(profile = null, tailnetServers = null))
    assertEquals(NextDnsStatus.EXIT_NODE, status(exitNode = true, tailnetServers = null))
    assertEquals(NextDnsStatus.DISCONNECTED, status(running = false, tailnetServers = null))
  }
}
