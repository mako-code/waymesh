// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.places

import org.junit.Assert.*
import org.junit.Test

class PlaceRulesTest {
  private val home =
      Place("home", "Home", 0.0, 0.0, 250, PlaceAction.DISCONNECT, PlaceAction.CONNECT)
  private val office = home.copy(id = "office", name = "Office", arrival = PlaceAction.CONNECT)

  @Test
  fun duplicateFirstIdDoesNotHideAnotherTransition() {
    val rules = listOf(home.copy(inside = true), office)
    val ids = setOf(home.id, office.id)
    val result = rules.crossing(ids, true)!!
    assertEquals(PlaceAction.CONNECT, result.action)
    assertTrue(result.rules.all { it.inside == true })
    assertNull(result.rules.crossing(ids, true))
  }

  @Test
  fun conflictingActionsPreferConnectRegardlessOfOrder() {
    val rules = listOf(home, office)
    for (batch in listOf(rules, rules.reversed())) {
      val result = batch.crossing(setOf(home.id, office.id), true)!!
      assertEquals(PlaceAction.CONNECT, result.action)
      assertTrue(result.rules.all { it.inside == true })
    }
  }

  @Test
  fun pausedForgottenAndDuplicateCrossingsDoNoWork() {
    val rules = listOf(home.copy(enabled = false), office.copy(inside = false))
    assertNull(rules.crossing(setOf("old", home.id, office.id), false))
    assertNull(rules.crossing(emptySet(), true))
  }

  @Test
  fun keepStillUpdatesStateForTheNextDeparture() {
    val rules = listOf(home.copy(arrival = PlaceAction.KEEP, inside = false))
    val arrival = rules.crossing(setOf(home.id), true)!!
    assertEquals(PlaceAction.KEEP, arrival.action)
    assertEquals(PlaceAction.CONNECT, arrival.rules.crossing(setOf(home.id), false)?.action)
  }

  @Test
  fun staleResumeCannotReplaceANewRuleOrRestoreADeletedOne() {
    val resume = home.copy(id = "resumed")
    assertTrue(listOf(home.copy(enabled = false)).canEnable(resume, home.id))
    assertFalse(emptyList<Place>().canEnable(resume, home.id))
    assertFalse(listOf(home).canEnable(resume, home.id))
    assertFalse(listOf(resume).canEnable(resume, home.id))
  }

  @Test
  fun duplicateAndOverLimitCallbacksAreRejected() {
    assertTrue(emptyList<Place>().canEnable(home))
    assertFalse(listOf(home).canEnable(home))
    assertFalse(listOf(home).canEnable(home.copy(id = "new", name = "HOME")))
    assertFalse(List(MAX_PLACES) { office.copy(id = it.toString()) }.canEnable(home))
  }

  @Test
  fun overlappingAreaIsRejectedButAdjacentOneIsAllowed() {
    // 0.004 degrees of latitude is about 445 m, inside the 500 m of both radii.
    val near = office.copy(id = "near", name = "Near", lat = 0.004)
    val apart = near.copy(lat = 0.005)
    assertFalse(listOf(home).canEnable(near))
    assertTrue(listOf(home).canEnable(apart))
    assertTrue(listOf(home).canEnable(near.copy(radius = 150)))
  }

  @Test
  fun distanceMatchesKnownCityPairs() {
    // Paris to London is about 343.5 km along a great circle.
    assertEquals(343_500.0, metresBetween(48.8566, 2.3522, 51.5074, -0.1278), 1_500.0)
    assertEquals(0.0, metresBetween(10.0, 20.0, 10.0, 20.0), 0.0)
  }

  @Test
  fun storedRulesFromANewerVersionStillLoad() {
    val raw =
        """[{"id":"home","name":"Home","lat":0.0,"lon":0.0,"radius":250,""" +
            """"arrival":"DISCONNECT","departure":"CONNECT","schedule":"weekdays"}]"""
    assertEquals(listOf(home), decodePlaces(raw))
    assertEquals(emptyList<Place>(), decodePlaces(null))
  }

  @Test
  fun unreadableRulesAreNotMistakenForAnEmptyList() {
    assertNull(decodePlaces("""[{"id":"home","arrival":"SNOOZE"}]"""))
    assertNull(decodePlaces("not json"))
  }
}
