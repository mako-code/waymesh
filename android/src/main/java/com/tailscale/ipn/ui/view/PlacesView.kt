// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.location.LocationManagerCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.tailscale.ipn.R
import com.tailscale.ipn.places.*
import com.tailscale.ipn.ui.components.NetworkHero
import com.tailscale.ipn.ui.components.SettingsPage
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext

private val PlaceAction.label
  get() =
      when (this) {
        PlaceAction.CONNECT -> R.string.connect
        PlaceAction.DISCONNECT -> R.string.disconnect
        PlaceAction.KEEP -> R.string.places_keep
      }

private data class PlaceAccess(
    val available: Boolean,
    val precise: Boolean,
    val ready: Boolean,
    val locationOn: Boolean,
)

private data class PlacesSnapshot(
    val store: Places,
    val access: PlaceAccess,
    val rules: List<Place>,
    val failed: Boolean,
)

private fun Context.placeAccess(store: Places): PlaceAccess {
  val precise = hasPreciseLocation()
  val ready =
      precise &&
          (Build.VERSION.SDK_INT < 29 ||
              checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                  PackageManager.PERMISSION_GRANTED)
  val locationOn =
      getSystemService(LocationManager::class.java)?.let {
        LocationManagerCompat.isLocationEnabled(it)
      } == true
  return PlaceAccess(store.available, precise, ready, locationOn)
}

// Start loading during the entrance transition. Do not fetch everything
// again on its first RESUME, or redraw a blank editor during a refresh.
@Composable
private fun placesSnapshot(
    lifecycle: Lifecycle,
    accessRevision: MutableStateFlow<Int>,
): State<PlacesSnapshot?> {
  val app = LocalContext.current.applicationContext
  return produceState<PlacesSnapshot?>(null, app, lifecycle) {
    val store = withContext(Dispatchers.IO) { Places(app) }
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
      val prefsRevision = MutableStateFlow(0)
      val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        prefsRevision.value++
      }
      var paused = false
      val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) paused = true
        if (event == Lifecycle.Event.ON_RESUME && paused) {
          paused = false
          accessRevision.value++
        }
      }
      store.prefs.registerOnSharedPreferenceChangeListener(listener)
      lifecycle.addObserver(observer)
      try {
        var checked = -1
        var loaded = -1
        combine(accessRevision, prefsRevision) { access, prefs -> access to prefs }
            .collectLatest { (access, prefs) ->
              val previous = value
              val next =
                  withContext(Dispatchers.IO) {
                    val permissions =
                        if (checked == access && previous != null) previous.access
                        else app.placeAccess(store)
                    if (loaded == prefs && previous != null) previous.copy(access = permissions)
                    else PlacesSnapshot(store, permissions, store.places, store.failed)
                  }
              // Never publish an older read after a new edit or permission result.
              if (prefs == prefsRevision.value && access == accessRevision.value) {
                value = next
                checked = access
                loaded = prefs
              }
            }
      } finally {
        lifecycle.removeObserver(observer)
        store.prefs.unregisterOnSharedPreferenceChangeListener(listener)
      }
    }
  }
}

internal fun Context.openAppSettings(onFailure: () -> Unit) {
  runCatching {
    startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()),
    )
  }
      .onFailure { onFailure() }
}

@Composable
internal fun PlacesView(back: () -> Unit) {
  val context = LocalContext.current
  val launchFailed = rememberLaunchFailure()
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val accessRevision = remember { MutableStateFlow(0) }
  val snapshot by placesSnapshot(lifecycle, accessRevision)
  var asked by rememberSaveable { mutableStateOf(false) }
  var askedBackground by rememberSaveable { mutableStateOf(false) }
  var forgetId by rememberSaveable { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf(false) }
  var error by remember { mutableIntStateOf(0) }
  // Counts failures, so the same error twice still scrolls to the message.
  var failures by remember { mutableIntStateOf(0) }
  val scroll = rememberScrollState()
  val screen = snapshot
  val rules = screen?.rules.orEmpty()
  val permission =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.ACCESS_FINE_LOCATION] == false) asked = true
        // A permission dialog usually pauses this destination. In that case
        // the lifecycle observer performs the refresh as it resumes.
        if (lifecycle.currentState == Lifecycle.State.RESUMED) accessRevision.value++
      }
  fun openAppSettings() = context.openAppSettings(launchFailed)
  fun openLocationSettings() {
    runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        .onFailure { launchFailed() }
  }
  // Errors and new rules appear above the editor, often off-screen on compact phones.
  if (screen != null) {
    var previousCount by remember { mutableIntStateOf(rules.size) }
    LaunchedEffect(failures, rules.size) {
      val added = rules.size > previousCount
      previousCount = rules.size
      if (error != 0 || added) scroll.scrollTo(0)
    }
  }
  fun finish(ok: Boolean) {
    busy = false
    if (!ok) failures++
    error =
        when {
          ok -> 0
          screen?.store?.registrationError ==
              com.google.android.gms.location.GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE ->
              R.string.places_accuracy
          else -> R.string.places_failed
        }
  }
  screen
      ?.rules
      ?.firstOrNull { it.id == forgetId }
      ?.let { place ->
        AlertDialog(
            onDismissRequest = { forgetId = null },
            title = { Text(stringResource(R.string.places_forget_title, place.name)) },
            text = { Text(stringResource(R.string.places_forget_body)) },
            confirmButton = {
              TextButton(
                  enabled = !busy,
                  onClick = {
                    forgetId = null
                    screen.store.disable(place.id, true)
                    error = 0
                  },
              ) {
                Text(
                    stringResource(R.string.places_delete),
                    color = MaterialTheme.colorScheme.error,
                )
              }
            },
            dismissButton = {
              TextButton(onClick = { forgetId = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
      }
  SettingsPage(R.string.wm_places, back) {
    Column(
        Modifier.imePadding()
            // A short, still-loading column must not clamp a restored scroll position.
            .then(if (screen == null) Modifier else Modifier.verticalScroll(scroll))
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      NetworkHero(R.drawable.wm_place, Modifier.height(88.dp))
      Text(
          stringResource(R.string.places_intro),
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      if (screen == null) return@Column
      val store = screen.store
      val (available, precise, ready, locationOn) = screen.access
      if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
      if (error == R.string.places_accuracy)
          TextButton(onClick = ::openLocationSettings) {
            Text(stringResource(R.string.places_settings_location))
          }
      if (error != 0 || screen.failed)
          Text(
              stringResource(if (error != 0) error else R.string.places_failed),
              color = MaterialTheme.colorScheme.error,
          )
      for (place in rules) {
        Panel {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                place.name +
                    "  ·  " +
                    stringResource(
                        if (place.enabled) R.string.places_metres else R.string.places_paused,
                        place.radius,
                    ),
                style = MaterialTheme.typography.titleMedium,
            )
            for ((event, action) in
                listOf(
                    R.string.places_arrive to place.arrival,
                    R.string.places_leave to place.departure,
                )) {
              Row {
                Text(stringResource(event), Modifier.weight(1f))
                Text(stringResource(action.label), color = MaterialTheme.colorScheme.primary)
              }
            }
            Row {
              TextButton(
                  enabled = !busy && (place.enabled || (available && ready && locationOn)),
                  onClick = {
                    if (busy) return@TextButton
                    error = 0
                    if (place.enabled) store.disable(place.id, false)
                    else {
                      busy = true
                      store.enable(
                          place.copy(
                              enabled = true,
                              inside = null,
                              id = UUID.randomUUID().toString(),
                          ),
                          place.id,
                          ::finish,
                      )
                    }
                  },
              ) {
                Text(
                    stringResource(
                        if (place.enabled) R.string.places_pause else R.string.places_resume,
                    ),
                )
              }
              TextButton(enabled = !busy, onClick = { forgetId = place.id }) {
                Text(
                    stringResource(R.string.places_delete),
                    color = MaterialTheme.colorScheme.error,
                )
              }
            }
          }
        }
      }
      if (available) {
        if (rules.size < MAX_PLACES)
            PlaceEditor(
                store,
                rules,
                busy,
                ready && locationOn,
                {
                  busy = it
                  error = 0
                },
                {
                  busy = false
                  error = it
                  failures++
                },
                ::finish,
            )
        else Text(stringResource(R.string.places_limit))
      }
      Text(stringResource(R.string.places_privacy), style = MaterialTheme.typography.bodyMedium)
      Text(
          stringResource(R.string.places_delay),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      when {
        !available -> Text(stringResource(R.string.places_missing))
        !precise && !asked ->
            Button(
                onClick = {
                  permission.launch(
                      arrayOf(
                          Manifest.permission.ACCESS_COARSE_LOCATION,
                          Manifest.permission.ACCESS_FINE_LOCATION,
                      ),
                  )
                },
            ) {
              Text(stringResource(R.string.places_precise))
            }
        !ready && precise && !askedBackground && Build.VERSION.SDK_INT == 29 ->
            Button(
                onClick = {
                  askedBackground = true
                  permission.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                },
            ) {
              Text(stringResource(R.string.places_background))
            }
        !ready -> {
          Text(stringResource(R.string.places_background_help))
          Button(onClick = ::openAppSettings) { Text(stringResource(R.string.places_settings)) }
        }
        !locationOn ->
            Button(onClick = ::openLocationSettings) { Text(stringResource(R.string.places_gps)) }
        else -> {
          if (screen.failed)
              TextButton(
                  enabled = !busy,
                  onClick = {
                    busy = true
                    store.restore(::finish)
                  },
              ) {
                Text(stringResource(R.string.try_again))
              }
        }
      }
      if (ready) {
        TextButton(onClick = ::openAppSettings, enabled = !busy) {
          Text(stringResource(R.string.places_manage))
        }
      }
      Spacer(Modifier.height(20.dp))
    }
  }
}

@SuppressLint("MissingPermission")
@Composable
private fun PlaceEditor(
    store: Places,
    rules: List<Place>,
    busy: Boolean,
    canSave: Boolean,
    setBusy: (Boolean) -> Unit,
    fail: (Int) -> Unit,
    finish: (Boolean) -> Unit,
) {
  val context = LocalContext.current.applicationContext
  val focus = LocalFocusManager.current
  val latestRules by rememberUpdatedState(rules)
  var current by rememberSaveable { mutableStateOf(false) }
  var address by
      rememberSaveable(
          stateSaver =
              listSaver<PlaceAddress?, Any>(
                  save = { if (it == null) emptyList() else listOf(it.label, it.lat, it.lon) },
                  restore = {
                    if (it.isEmpty()) null
                    else PlaceAddress(it[0] as String, it[1] as Double, it[2] as Double)
                  },
              ),
      ) {
        mutableStateOf<PlaceAddress?>(null)
      }
  var name by rememberSaveable { mutableStateOf("") }
  var radius by rememberSaveable { mutableIntStateOf(250) }
  var arrive by rememberSaveable { mutableStateOf(PlaceAction.KEEP) }
  var leave by rememberSaveable { mutableStateOf(PlaceAction.CONNECT) }
  var pending by remember { mutableStateOf<CancellationTokenSource?>(null) }
  // Stop the one-shot high-accuracy fix as soon as the editor leaves the
  // foreground. A late task must not save a rule for a newer attempt.
  LifecycleStartEffect(Unit) {
    onStopOrDispose {
      pending?.let {
        pending = null
        it.cancel()
        setBusy(false)
      }
    }
  }
  Panel {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Text(stringResource(R.string.places_new), style = MaterialTheme.typography.titleMedium)
      AddressField(address, current, !busy) { value, here ->
        address = value
        current = here
      }
      if (!current && address == null) return@Column
      OutlinedTextField(
          name,
          { name = it.take(40) },
          shape = RoundedCornerShape(14.dp),
          placeholder = { Text(stringResource(R.string.places_name_hint)) },
          enabled = !busy,
          modifier = Modifier.fillMaxWidth(),
          singleLine = true,
          label = { Text(stringResource(R.string.places_name)) },
          keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
          keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
      )
      Text(stringResource(R.string.places_radius))
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (m in listOf(150, 250, 500, 1000)) FilterChip(
            m == radius,
            { radius = m },
            { Text(stringResource(R.string.places_metres, m)) },
            enabled = !busy,
        )
      }
      for (entering in listOf(true, false)) {
        Text(stringResource(if (entering) R.string.places_arrive else R.string.places_leave))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          for (action in PlaceAction.entries) {
            if (action == PlaceAction.DISCONNECT && Build.VERSION.SDK_INT < 29) continue
            FilterChip(
                (if (entering) arrive else leave) == action,
                { if (entering) arrive = action else leave = action },
                { Text(stringResource(action.label)) },
                enabled = !busy,
            )
          }
        }
      }
      if (arrive == PlaceAction.DISCONNECT || leave == PlaceAction.DISCONNECT) {
        Text(
            stringResource(R.string.places_disconnect_warning),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(stringResource(R.string.places_protected), style = MaterialTheme.typography.bodySmall)
      }
      val hasAction = arrive != PlaceAction.KEEP || leave != PlaceAction.KEEP
      if (!hasAction)
          Text(
              stringResource(R.string.places_choose_action),
              style = MaterialTheme.typography.bodySmall,
          )
      if (canSave)
          Button(
              modifier = Modifier.fillMaxWidth(),
              enabled = !busy && name.isNotBlank() && hasAction,
              onClick = {
                if (pending != null) return@Button
                focus.clearFocus()
                if (!context.hasPlacePermissions()) {
                  fail(R.string.places_failed)
                  return@Button
                }
                if (latestRules.any { it.name.equals(name.trim(), true) }) {
                  fail(R.string.places_duplicate)
                  return@Button
                }
                setBusy(true)
                fun save(lat: Double, lon: Double) {
                  val rule =
                      Place(
                          UUID.randomUUID().toString(),
                          name.trim(),
                          lat,
                          lon,
                          radius,
                          arrive,
                          leave,
                      )
                  if (latestRules.any { it.overlaps(rule) }) {
                    fail(R.string.places_overlap)
                    return
                  }
                  store.enable(rule) { ok ->
                    if (ok) {
                      name = ""
                      address = null
                      current = false
                    }
                    finish(ok)
                  }
                }
                address?.let {
                  save(it.lat, it.lon)
                  return@Button
                }
                val token = CancellationTokenSource()
                pending = token
                val request =
                    CurrentLocationRequest.Builder()
                        .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                        .setMaxUpdateAgeMillis(15000)
                        .setDurationMillis(35000)
                        .build()
                try {
                  LocationServices.getFusedLocationProviderClient(context)
                      .getCurrentLocation(request, token.token)
                      .addOnCompleteListener { task ->
                        if (pending !== token || token.token.isCancellationRequested)
                            return@addOnCompleteListener
                        pending = null
                        val point = if (task.isSuccessful) task.result else null
                        if (point == null || !point.hasAccuracy()) {
                          fail(R.string.places_no_fix)
                          return@addOnCompleteListener
                        }
                        if (point.accuracy > radius) {
                          fail(R.string.places_fix)
                          return@addOnCompleteListener
                        }
                        save(point.latitude, point.longitude)
                      }
                } catch (_: SecurityException) {
                  pending = null
                  fail(R.string.places_failed)
                }
              },
          ) {
            Text(stringResource(if (busy) R.string.places_saving else R.string.places_save))
          }
    }
  }
}
