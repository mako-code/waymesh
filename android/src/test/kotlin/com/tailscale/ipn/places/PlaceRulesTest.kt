// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.places

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PlaceRulesTest {
  private val home =
      Place("home", "Home", 0.0, 0.0, 250, PlaceAction.DISCONNECT, PlaceAction.CONNECT)
  private val office = home.copy(id = "office", name = "Office", arrival = PlaceAction.CONNECT)

  @Test
  fun placeActionsOnlyRunAtNewCrossings() {
    val rules = listOf(home)
    val ids = setOf(home.id)
    assertEquals(PlaceAction.CONNECT, rules.crossing(ids, false)?.action)
    assertEquals(PlaceAction.DISCONNECT, rules.crossing(ids, true)?.action)
    val paused = listOf(home.copy(enabled = false))
    for (entered in listOf(true, false)) {
      assertNull(listOf(home.copy(inside = entered)).crossing(ids, entered))
      assertNull(paused.crossing(ids, entered))
    }
  }

  @Test
  fun duplicateFirstIdDoesNotHideAnotherTransition() {
    val rules = listOf(home.copy(inside = true), office)
    val ids = setOf(home.id, office.id)
    val result = rules.crossing(ids, true)!!
    assertEquals(PlaceAction.CONNECT, result.action)
    assertEquals(rules.map { it.copy(inside = true) }, result.rules)
    assertNull(result.rules.crossing(ids, true))
  }

  @Test
  fun conflictingActionsPreferConnectRegardlessOfOrder() {
    val rules = listOf(home, office)
    for (batch in listOf(rules, rules.reversed())) {
      val result = batch.crossing(setOf(home.id, office.id), true)!!
      assertEquals(PlaceAction.CONNECT, result.action)
      assertEquals(batch.map { it.copy(inside = true) }, result.rules)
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
    assertEquals(rules.single().copy(inside = true), arrival.rules.single())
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
  fun duplicateIdOrNameIsRejectedEvenWhenAreasAreSeparate() {
    val candidate = office.copy(lat = 0.01)
    val rules = listOf(home)
    assertTrue(emptyList<Place>().canEnable(home))
    assertTrue(rules.canEnable(candidate))
    assertFalse(rules.canEnable(candidate.copy(id = home.id)))
    assertFalse(rules.canEnable(candidate.copy(name = "HOME")))
  }

  @Test
  fun newPlaceIsRejectedOnlyAtTheLimit() {
    val rules =
        List(MAX_PLACES) { i ->
          office.copy(id = "office$i", name = "Office $i", lat = (i + 1) * 0.01)
        }
    assertTrue(rules.dropLast(1).canEnable(home))
    assertFalse(rules.canEnable(home))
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
    val stored = Json.encodeToString(listOf(home))
    assertEquals(listOf(home), decodePlaces(stored))
    assertNull(decodePlaces(stored.replace("DISCONNECT", "SNOOZE")))
    assertNull(decodePlaces("not json"))
  }
}
