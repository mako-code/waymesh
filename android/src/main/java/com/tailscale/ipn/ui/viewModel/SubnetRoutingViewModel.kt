// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.viewModel

import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.dataSource.SubnetRoutingDataSource
import com.tailscale.ipn.ui.model.Ipn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SubnetRoutingViewModelFactory(
    private val dataSource: SubnetRoutingDataSource,
) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(SubnetRoutingViewModel::class.java)) {
      return SubnetRoutingViewModel(dataSource) as T
    }
    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
  }
}

/**
 * SubnetRoutingViewModel is responsible for managing the content of the subnet router management
 * view. This class watches the backend preferences and updates the UI accordingly whenever the
 * advertised routes change. It also handles the state of the editing dialog, and updates the
 * preferences stored in the backend when the routes are edited in the UI.
 */
class SubnetRoutingViewModel(
    private val dataSource: SubnetRoutingDataSource,
) : ViewModel() {
  private val TAG = "SubnetRoutingViewModel"

  /** Matches the value of the "RouteAll" backend preference. */
  private val _routeAll = MutableStateFlow(dataSource.prefs.value?.RouteAll == true)
  val routeAll: StateFlow<Boolean> = _routeAll.asStateFlow()

  /**
   * The advertised routes displayed at any point in time in the UI. The class observes this value
   * for changes, and updates the backend preferences accordingly.
   */
  private val _advertisedRoutes = MutableStateFlow<List<String>>(emptyList())
  val advertisedRoutes: StateFlow<List<String>> = _advertisedRoutes.asStateFlow()

  /** Whether we are presenting the add/edit dialog to set/change the value of a route. */
  private val _isPresentingDialog = MutableStateFlow(false)
  val isPresentingDialog: StateFlow<Boolean> = _isPresentingDialog.asStateFlow()

  /**
   * When editing a route, this stores the initial value. It is used to determine which of the
   * previously existing routes needs to be updated. This starts as empty, and dismissing the edit
   * dialog should reset it to empty as well. If the user is adding a new route, this will be empty
   * despite isPresentingDialog being true.
   */
  private val _editingRoute = MutableStateFlow("")

  /** The value currently entered in the add/edit dialog text field. */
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
      // Any time the value entered by the user in the add/edit dialog changes, we determine
      // whether it is valid or invalid, and set isTextFieldValueValid accordingly.
      dialogTextFieldValue.collect { newValue ->
        if (newValue.isEmpty()) {
          _isTextFieldValueValid.value = true
          return@collect
        }
        val isValid = isValidCIDR(newValue)
        _isTextFieldValueValid.value = isValid
        return@collect
      }
    }

    // Observing a preference must never write it back. The initial local
    // RouteAll default could override a saved off setting when opening this page.
    viewModelScope.launch {
      dataSource.prefs.collect { prefs ->
        _routeAll.value = prefs?.RouteAll == true
        _advertisedRoutes.value = prefs?.AdvertiseRoutes.orEmpty()
      }
    }
  }

  private val _saving = MutableStateFlow(false)
  val saving = _saving.asStateFlow()

  fun toggleUseSubnets(enabled: Boolean) {
    val prefs = dataSource.prefs.value ?: return
    if (prefs.RouteAll == enabled) return
    save(Ipn.MaskedPrefs().apply { RouteAll = enabled })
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
    val currentRoutes = dataSource.prefs.value?.AdvertiseRoutes.orEmpty().toMutableList()
    if (!currentRoutes.contains(route)) {
      Log.e(TAG, "Attempted to delete route, but it does not exist: $route")
      return
    }
    currentRoutes.remove(route)
    save(Ipn.MaskedPrefs().apply { AdvertiseRoutes = currentRoutes })
  }

  /**
   * Starts editing the given subnet route. Called when the user taps the 'pencil' button on a route
   * in the list.
   */
  fun startEditingRoute(route: String) {
    Log.d(TAG, "startEditingRoute: $route")
    _editingRoute.value = route
    _dialogTextFieldValue.value = route
    _isPresentingDialog.value = true
  }

  /** Commits the changes made so far in the editing dialog, or keeps it open with an error. */
  fun doneEditingRoute(newValue: String) {
    Log.d(TAG, "doneEditingRoute: $newValue")
    val error = editRoute(_editingRoute.value, newValue)
    if (error == null) stopEditingRoute() else _dialogError.value = error
  }

  /** Cancels any current editing session and closes the dialog. */
  fun stopEditingRoute() {
    Log.d(TAG, "stopEditingRoute")
    _isPresentingDialog.value = false
    _dialogTextFieldValue.value = ""
    _editingRoute.value = ""
    _dialogError.value = null
  }

  /**
   * This makes the actual changes whenever adding or editing a route. If adding a new route,
   * oldRoute will be empty. This function validates the input before making any changes, and
   * returns the message to show when it does not apply them.
   */
  @StringRes
  private fun editRoute(oldRoute: String, newRoute: String): Int? {
    val currentRoutes = dataSource.prefs.value?.AdvertiseRoutes.orEmpty().toMutableList()
    if (oldRoute == newRoute) return null
    if (currentRoutes.contains(newRoute)) return R.string.route_already_exists
    if (!isValidCIDR(newRoute)) return R.string.enter_valid_route
    val index = currentRoutes.indexOf(oldRoute)
    if (index == -1) currentRoutes.add(newRoute) else currentRoutes[index] = newRoute
    return if (save(Ipn.MaskedPrefs().apply { AdvertiseRoutes = currentRoutes })) null
    else R.string.route_not_saved
  }

  /** Returns false without writing when preferences are unknown or another write is running. */
  private fun save(prefs: Ipn.MaskedPrefs): Boolean {
    if (dataSource.prefs.value == null || !_saving.compareAndSet(false, true)) return false
    dataSource.editPrefs(viewModelScope, prefs) { result ->
      _saving.value = false
      _currentError.value = result.exceptionOrNull()?.let { it.localizedMessage ?: it.toString() }
      // The preference flow is authoritative, even on rejected or delayed writes.
    }
    return true
  }

  fun onErrorDismissed() {
    _currentError.value = null
  }

  companion object RouteValidation {
    /** Returns true if the given String is a valid IPv4 or IPv6 CIDR range, false otherwise. */
    private val cidrPattern =
        Regex(
            "(([0-9]|[1-9][0-9]|1[0-9]{2}|2[0-4][0-9]|25[0-5])\\.){3}([0-9]|[1-9][0-9]|1[0-9]{2}|2[0-4][0-9]|25[0-5])/(\\d+)",
        ) // IPv4 CIDR
    private val ipv6CidrPattern =
        Regex(
            "(([0-9a-fA-F]{1,4}:){7,7}[0-9a-fA-F]{1,4}|([0-9a-fA-F]{1,4}:){1,7}:|([0-9a-fA-F]{1,4}:){1,6}:[0-9a-fA-F]{1,4}|([0-9a-fA-F]{1,4}:){1,5}(:[0-9a-fA-F]{1,4}){1,2}|([0-9a-fA-F]{1,4}:){1,4}(:[0-9a-fA-F]{1,4}){1,3}|([0-9a-fA-F]{1,4}:){1,3}(:[0-9a-fA-F]{1,4}){1,4}|([0-9a-fA-F]{1,4}:){1,2}(:[0-9a-fA-F]{1,4}){1,5}|[0-9a-fA-F]{1,4}:((:[0-9a-fA-F]{1,4}){1,6})|:((:[0-9a-fA-F]{1,4}){1,7}|:)|fe80:(:[0-9a-fA-F]{0,4}){0,4}%[0-9a-zA-Z]{1,}|::(ffff(:0{1,4}){0,1}:){0,1}((25[0-5]|(2[0-4]|1{0,1}[0-9]){0,1}[0-9])\\.){3,3}(25[0-5]|(2[0-4]|1{0,1}[0-9]){0,1}[0-9])|([0-9a-fA-F]{1,4}:){1,4}:((25[0-5]|(2[0-4]|1{0,1}[0-9]){0,1}[0-9])\\.){3,3}(25[0-5]|(2[0-4]|1{0,1}[0-9]){0,1}[0-9]))/(\\d+)",
        ) // IPv6 CIDR

    fun isValidCIDR(newRoute: String): Boolean {
      val prefix = newRoute.substringAfterLast('/', "").toIntOrNull() ?: return false
      return if (':' in newRoute) prefix in 0..128 && ipv6CidrPattern.matches(newRoute)
      else prefix in 0..32 && cidrPattern.matches(newRoute)
    }
  }
}
