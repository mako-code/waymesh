// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.dataSource.SubnetRoutingDataSource
import com.tailscale.ipn.ui.dataSource.advertisedRouteEdits
import com.tailscale.ipn.ui.dataSource.currentRoutePrefs
import com.tailscale.ipn.ui.dataSource.routePrefsRequest
import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/** The subnet list and the local exit switch both display AdvertiseRoutes. */
internal class AdvertisedRouteState(
    private val source: SubnetRoutingDataSource,
    private val scope: CoroutineScope,
) {
  private val _routes = MutableStateFlow(source.prefs.value?.AdvertiseRoutes.orEmpty())
  val routes = _routes.asStateFlow()
  private var saves = 0L

  init {
    scope.launch {
      // The bus has no revision. After a save, a different list could be an older
      // notification or a newer external edit. Check the backend to distinguish them.
      source.prefs
          .map { prefs -> prefs?.let { it.AdvertiseRoutes.orEmpty() } }
          .distinctUntilChanged()
          .collectLatest { observed ->
            val before = saves
            if (observed == null || before == 0L) _routes.value = observed.orEmpty()
            else if (observed != _routes.value) {
              val current = read().getOrDefault(observed)
              // A newer PATCH can finish while this notification is being checked.
              if (saves == before) _routes.value = current
            }
          }
    }
  }

  suspend fun read() = source.currentRoutePrefs(scope).map { it.AdvertiseRoutes.orEmpty() }

  fun applied(prefs: Ipn.Prefs) {
    saves++
    if (source.prefs.value != null) _routes.value = prefs.AdvertiseRoutes.orEmpty()
  }
}

class SubnetRoutingViewModel(
    private val dataSource: SubnetRoutingDataSource,
) : ViewModel() {
  private val TAG = "SubnetRoutingViewModel"

  private val _routeAll = MutableStateFlow(dataSource.prefs.value?.RouteAll == true)
  val routeAll: StateFlow<Boolean> = _routeAll.asStateFlow()

  private val routeState = AdvertisedRouteState(dataSource, viewModelScope)
  val advertisedRoutes = routeState.routes

  private val _isPresentingDialog = MutableStateFlow(false)
  val isPresentingDialog: StateFlow<Boolean> = _isPresentingDialog.asStateFlow()

  // The original route, or empty when adding a new one.
  private var editingRoute = ""

  private val _dialogTextFieldValue = MutableStateFlow("")
  val dialogTextFieldValue: StateFlow<String> = _dialogTextFieldValue.asStateFlow()

  /**
   * True if the value currently entered in the dialog text field is valid, false otherwise. If the
   * text field is empty, this returns true as we don't want to display an error state when the user
   * hasn't entered anything.
   */
  private val _isTextFieldValueValid = MutableStateFlow(true)
  val isTextFieldValueValid: StateFlow<Boolean> = _isTextFieldValueValid.asStateFlow()

  /** Why the last commit from the add/edit dialog was not applied, or null. */
  private val _dialogError = MutableStateFlow<Int?>(null)
  val dialogError: StateFlow<Int?> = _dialogError.asStateFlow()

  /**
   * If an error occurred while saving the ipn.Prefs to the backend this value is non-null.
   * Subsequent successful attempts to save will clear it.
   */
  private val _currentError = MutableStateFlow<String?>(null)
  val currentError: StateFlow<String?> = _currentError.asStateFlow()

  init {
    viewModelScope.launch {
      dialogTextFieldValue.collect { newValue ->
        _isTextFieldValueValid.value = newValue.isEmpty() || isValidCIDR(newValue)
      }
    }

    // Observing a preference must never write it back. The initial local
    // RouteAll default could override a saved off setting when opening this page.
    viewModelScope.launch {
      dataSource.prefs.collect { prefs -> _routeAll.value = prefs?.RouteAll == true }
    }
  }

  private val _saving = MutableStateFlow(false)
  val saving = _saving.asStateFlow()

  fun toggleUseSubnets(enabled: Boolean) {
    val prefs = dataSource.prefs.value ?: return
    if (prefs.RouteAll == enabled) return
    save { Ipn.MaskedPrefs().apply { RouteAll = enabled } }
  }

  fun updateDialogTextFieldValue(value: String) {
    _dialogTextFieldValue.value = value
    _dialogError.value = null
  }

  /**
   * Deletes the given subnet route from the list of advertised routes. Calling this function will
   * cause the backend preferences to be updated in the background.
   *
   * @param route The route string to be deleted from the list of advertised routes. If the route
   *   does not exist in the list, no changes are made.
   */
  fun deleteRoute(route: String) {
    editRoute(route, null)
  }

  fun startEditingRoute(route: String) {
    Log.d(TAG, "startEditingRoute: $route")
    editingRoute = route
    _dialogTextFieldValue.value = route
    _isPresentingDialog.value = true
  }

  /** Commits the changes made so far in the editing dialog, or keeps it open with an error. */
  fun doneEditingRoute(newValue: String) {
    Log.d(TAG, "doneEditingRoute: $newValue")
    editRoute(editingRoute, newValue)
  }

  fun stopEditingRoute() {
    Log.d(TAG, "stopEditingRoute")
    _isPresentingDialog.value = false
    _dialogTextFieldValue.value = ""
    editingRoute = ""
    _dialogError.value = null
  }

  // PATCH replaces the entire list, including any exit routes. Apply just the requested
  // change to a fresh read even when the previous PATCH has not reached the notification bus.
  private fun editRoute(oldRoute: String, newRoute: String?) {
    val prefix = newRoute?.let { parsePrefix(it) }
    if (newRoute != null && prefix == null) {
      _dialogError.value = R.string.enter_valid_route
      return
    }
    val started = save {
      val routes =
          routeState
              .read()
              .getOrElse {
                if (newRoute != null) _dialogError.value = R.string.route_not_saved
                else _currentError.value = it.localizedMessage ?: it.toString()
                return@save null
              }
              .toMutableList()
      val index = routes.indexOf(oldRoute)
      if ((oldRoute.isNotEmpty() || newRoute == null) && index == -1) {
        if (newRoute != null) _dialogError.value = R.string.route_no_longer_advertised
        return@save null
      }
      if (newRoute == null) {
        routes.removeAt(index)
      } else {
        if (prefix == parsePrefix(oldRoute)) {
          stopEditingRoute()
          return@save null
        }
        if (routes.any { parsePrefix(it) == prefix }) {
          _dialogError.value = R.string.route_already_exists
          return@save null
        }
        if (oldRoute.isEmpty()) routes.add(newRoute) else routes[index] = newRoute
        stopEditingRoute()
      }
      Ipn.MaskedPrefs().apply { AdvertiseRoutes = routes }
    }
    if (!started && newRoute != null) _dialogError.value = R.string.route_not_saved
  }

  /** Serialize the read and the write. A completed write need not wait for a bus notification. */
  private fun save(prepare: suspend () -> Ipn.MaskedPrefs?): Boolean {
    if (dataSource.prefs.value == null || !_saving.compareAndSet(false, true)) return false
    // Begin the request in the tap handler, including RouteAll changes that need no read.
    viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
      try {
        advertisedRouteEdits.withLock {
          val prefs = prepare() ?: return@launch
          val result = routePrefsRequest { dataSource.editPrefs(viewModelScope, prefs, it) }
          _currentError.value =
              result.fold(
                  onSuccess = {
                    if (prefs.AdvertiseRoutesSet == true) routeState.applied(it)
                    if (prefs.RouteAllSet == true && prefs.RouteAll != it.RouteAll)
                        "The subnet routing setting was not applied."
                    else null
                  },
                  onFailure = { it.localizedMessage ?: it.toString() },
              )
        }
      } finally {
        _saving.value = false
      }
    }
    return true
  }

  fun onErrorDismissed() {
    _currentError.value = null
  }

  companion object RouteValidation {
    // Words keep IPv4 (two) distinct from IPv6 (eight), including IPv4-mapped IPv6.
    private data class Prefix(val words: List<Int>, val bits: Int)

    fun isValidCIDR(newRoute: String): Boolean = parsePrefix(newRoute) != null

    /** Match Go's netip.ParsePrefix and the backend's checkAdvertiseRoutes without DNS lookups. */
    private fun parsePrefix(route: String): Prefix? {
      if (route.length > 49) return null // Six IPv6 words, dotted IPv4 and /128.
      val length = route.substringAfter('/', "")
      val bits = length.toIntOrNull() ?: return null
      if (length != bits.toString()) return null // No signs, leading zeroes or non-ASCII digits.
      val address = route.substringBefore('/')
      val words = (if (':' in address) ipv6Words(address) else ipv4Words(address)) ?: return null
      if (bits !in 0..words.size * 16) return null

      // Advertised routes must have all host bits clear.
      for ((index, word) in words.withIndex()) {
        val networkBits = (bits - 16 * index).coerceIn(0, 16)
        if ((word and (0xffff ushr networkBits)) != 0) return null
      }
      return Prefix(words, bits)
    }

    private fun ipv4Words(address: String): List<Int>? {
      val parts = address.split('.')
      if (parts.size != 4) return null
      val octets = parts.map {
        val value = it.toIntOrNull() ?: return null
        if (value !in 0..255 || it != value.toString()) return null
        value
      }
      return listOf((octets[0] shl 8) or octets[1], (octets[2] shl 8) or octets[3])
    }

    private val hexWord = Regex("[0-9a-fA-F]{1,4}")

    private fun ipv6Words(address: String): List<Int>? {
      // Only the last two words can be written as dotted IPv4.
      if ('.' in address.substringBeforeLast(':')) return null
      fun words(part: String): List<Int>? {
        if (part.isEmpty()) return emptyList()
        return part.split(':').flatMap {
          when {
            hexWord.matches(it) -> listOf(it.toInt(16))
            '.' in it -> ipv4Words(it) ?: return null
            else -> return null
          }
        }
      }

      val halves = address.split("::", limit = 2)
      val left = words(halves[0]) ?: return null
      if (halves.size == 1) return left.takeIf { it.size == 8 }
      val right = words(halves[1]) ?: return null
      val zeros = 8 - left.size - right.size
      if (zeros < 1) return null
      return left + List(zeros) { 0 } + right
    }
  }
}
