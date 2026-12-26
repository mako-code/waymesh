// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.places

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.tailscale.ipn.Event
import com.tailscale.ipn.Everyday
import com.tailscale.ipn.IPNService
import com.tailscale.ipn.UninitializedApp
import com.tailscale.ipn.isAnotherVpnActive
import com.tailscale.ipn.toolsPrefs
import com.tailscale.ipn.update.UpdateReconnect
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal enum class PlaceAction {
  KEEP,
  CONNECT,
  DISCONNECT,
}

internal const val MAX_PLACES = 8

@Serializable
internal data class Place(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val radius: Int,
    val arrival: PlaceAction,
    val departure: PlaceAction,
    val enabled: Boolean = true,
    val inside: Boolean? = null,
) {
  fun actionFor(entered: Boolean): PlaceAction =
      when {
        !enabled || inside == entered -> PlaceAction.KEEP
        entered -> arrival
        else -> departure
      }

  fun overlaps(other: Place) =
      metresBetween(lat, lon, other.lat, other.lon) <= radius + other.radius
}

// Haversine on a spherical Earth. Its error (under 0.5%) is a few metres at place radii.
internal fun metresBetween(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
  val dLat = Math.toRadians(lat2 - lat1)
  val dLon = Math.toRadians(lon2 - lon1)
  val a =
      sin(dLat / 2).pow(2) +
          cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
  return 2 * 6_371_008.8 * asin(sqrt(a.coerceAtMost(1.0)))
}

// A Google Play services callback may arrive after the editor has been recreated,
// another save has completed, or the paused place was forgotten. Validate against
// the current list on the main thread immediately before committing.
internal fun List<Place>.canEnable(place: Place, replaceId: String? = null): Boolean {
  if (replaceId == null && size >= MAX_PLACES) return false
  if (replaceId != null && none { it.id == replaceId && !it.enabled }) return false
  return none {
    it.id == place.id ||
        (it.id != replaceId && (it.name.equals(place.name, true) || it.overlaps(place)))
  }
}

internal data class Crossing(val rules: List<Place>, val action: PlaceAction)

// Play services can batch several transitions. Apply every changed boundary once,
// but issue at most one VPN command. Prefer keeping traffic protected on conflict.
internal fun List<Place>.crossing(ids: Set<String>, entered: Boolean): Crossing? {
  var changed = false
  var action = PlaceAction.KEEP
  val updated = map { rule ->
    if (!rule.enabled || rule.id !in ids || rule.inside == entered) return@map rule
    changed = true
    val next = rule.actionFor(entered)
    if (action == PlaceAction.KEEP || next == PlaceAction.CONNECT) action = next
    rule.copy(inside = entered)
  }
  return if (changed) Crossing(updated, action) else null
}

private val placesJson = Json { ignoreUnknownKeys = true }

// Null means stored rules exist but this version cannot read them. Saving over
// them would discard every rule, for example after a downgrade.
internal fun decodePlaces(raw: String?): List<Place>? =
    if (raw == null) emptyList()
    else runCatching { placesJson.decodeFromString<List<Place>>(raw) }.getOrNull()

internal fun Context.hasPreciseLocation() =
    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

internal fun Context.hasPlacePermissions() =
    hasPreciseLocation() &&
        (Build.VERSION.SDK_INT < 29 ||
            checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                PackageManager.PERMISSION_GRANTED)

// Only the centre, rule and most recent side of the boundary are retained.
// No samples, location history, analytics or periodic background jobs.
internal class Places(private val context: Context) {
  val prefs = context.getSharedPreferences("waymesh-places", Context.MODE_PRIVATE)
  val available
    get() =
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) ==
            ConnectionResult.SUCCESS

  private fun stored() = decodePlaces(prefs.getString("rules", null))

  val places: List<Place>
    get() = stored().orEmpty()

  var registrationError: Int? = null

  val failed
    get() = prefs.getBoolean("failed", false)

  fun markFailure() {
    if (!failed && places.any { it.enabled }) prefs.edit { putBoolean("failed", true) }
  }

  private fun save(items: List<Place>): Boolean {
    if (stored() == null) return false
    prefs.edit { putString("rules", placesJson.encodeToString(items)) }
    return true
  }

  fun disable(id: String, delete: Boolean) {
    // Invalidate queued events before calling the external service.
    save(
        places.mapNotNull {
          if (it.id != id) it else if (delete) null else it.copy(enabled = false, inside = null)
        },
    )
    unregister(listOf(id))
    if (places.none { it.enabled }) prefs.edit { remove("failed") }
  }

  private fun unregister(ids: List<String>) {
    if (ids.isNotEmpty() && available)
        try {
          LocationServices.getGeofencingClient(context).removeGeofences(ids)
        } catch (_: SecurityException) {
          /* Local removal already invalidated this ID. */
        }
  }

  // A fresh ID for a resumed rule rejects any late broadcasts from before the pause.
  fun enable(place: Place, replaceId: String? = null, done: (Boolean) -> Unit) {
    registrationError = null
    if (!places.canEnable(place, replaceId)) {
      done(false)
      return
    }
    register(listOf(place)) { ok ->
      if (ok) {
        val current = places
        if (
            context.hasPlacePermissions() &&
                current.canEnable(place, replaceId) &&
                save(
                    if (replaceId == null) current + place
                    else current.map { if (it.id == replaceId) place else it },
                )
        ) {
          done(true)
        } else {
          if (current.none { it.id == place.id && it.enabled }) unregister(listOf(place.id))
          done(false)
        }
      } else done(false)
    }
  }

  fun restore(done: (Boolean) -> Unit) {
    val rules = places
    val active = rules.filter { it.enabled }
    if (active.isEmpty()) {
      prefs.edit { remove("failed") }
      done(true)
      return
    }
    // Fences may have been missing, so the saved side can be wrong and would
    // swallow the next real crossing. No initial event resyncs it.
    if (rules.any { it.inside != null }) save(rules.map { it.copy(inside = null) })
    register(active) { ok ->
      // Registration and pause/forget can finish in either order. Never leave
      // a stale fence monitored or report failure for an already removed rule.
      val current = places.filter { it.enabled }.map { it.id }.toSet()
      val ids = active.map { it.id }
      if (ok) unregister(ids.filterNot { it in current })
      if (ids.none { it in current }) {
        done(true)
        return@register
      }
      val restored = ok && context.hasPlacePermissions()
      prefs.edit { putBoolean("failed", !restored) }
      done(restored)
    }
  }

  @SuppressLint(
      "MissingPermission",
  ) // Foreground + background grants checked immediately before registration.
  private fun register(rules: List<Place>, done: (Boolean) -> Unit) {
    registrationError = null
    if (!context.hasPlacePermissions() || !available) {
      done(false)
      return
    }
    val event = Intent(context, PlaceReceiver::class.java).setAction(EVENT)
    val flags =
        PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
    val intent = PendingIntent.getBroadcast(context, 0, event, flags)
    val request =
        GeofencingRequest.Builder()
            .setInitialTrigger(0) // Saving a rule must not change the current connection.
            .addGeofences(
                rules.map { place ->
                  Geofence.Builder()
                      .setRequestId(place.id)
                      .setCircularRegion(place.lat, place.lon, place.radius.toFloat())
                      .setTransitionTypes(
                          Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT,
                      )
                      .setNotificationResponsiveness(120_000)
                      .setExpirationDuration(Geofence.NEVER_EXPIRE)
                      .build()
                },
            )
            .build()
    // Both the editor and a goAsync boot receiver use this request. A stalled
    // Play services task must release the UI and the pending broadcast. Task
    // callbacks and the timeout are serialized on the main looper.
    val main = Handler(Looper.getMainLooper())
    var expired = false
    val timeout = Runnable {
      expired = true
      done(false)
    }
    main.postDelayed(timeout, 8_000L)
    try {
      LocationServices.getGeofencingClient(context)
          .addGeofences(request, intent)
          .addOnCompleteListener {
            main.removeCallbacks(timeout)
            if (expired) {
              if (it.isSuccessful) {
                val current =
                    places.filter { place -> place.enabled }.map { place -> place.id }.toSet()
                val ids = rules.map { place -> place.id }
                unregister(ids.filterNot { id -> id in current })
                // The timeout already reported failure. Every enabled rule is monitored now.
                if (ids.containsAll(current) && context.hasPlacePermissions())
                    prefs.edit { remove("failed") }
              }
              return@addOnCompleteListener
            }
            registrationError =
                (it.exception as? com.google.android.gms.common.api.ApiException)?.statusCode
            if (!it.isSuccessful)
                android.util.Log.w(
                    "Places",
                    "Geofence registration failed (status $registrationError)",
                )
            done(it.isSuccessful)
          }
    } catch (_: SecurityException) {
      main.removeCallbacks(timeout)
      done(false)
    }
  }

  fun crossing(ids: Set<String>, entered: Boolean) {
    val (updated, action) = places.crossing(ids, entered) ?: return
    save(updated)
    if (action == PlaceAction.KEEP) return
    val app = UninitializedApp.get()
    // A disconnected app may be cold. Merely checking this state must not
    // start the Go engine, register network monitors or start a service.
    val shouldConnect = action == PlaceAction.CONNECT
    if (app.hasActiveVpn() == shouldConnect) return
    if (Everyday.paused() || (shouldConnect && Everyday.held())) return
    // prepare() would disconnect the other VPN. Only the user may do that.
    if (shouldConnect && context.isAnotherVpnActive()) return
    if (!app.isAbleToStartVPN()) {
      Everyday.blocked()
      return
    }
    val dispatched =
        when {
          shouldConnect -> app.startAutomaticVPN()
          Build.VERSION.SDK_INT < 29 -> false
          else ->
              try {
                context.startService(
                    Intent(context, IPNService::class.java)
                        .setAction(IPNService.ACTION_STOP_AT_PLACE),
                ) != null
              } catch (_: IllegalStateException) {
                false
              } catch (_: SecurityException) {
                false
              }
        }
    if (dispatched) Everyday.log(if (shouldConnect) Event.PLACE_CONNECT else Event.PLACE_STOP)
    else {
      if (!shouldConnect) markFailure()
      Everyday.blocked()
    }
  }

  companion object {
    const val EVENT = "app.waymesh.android.PLACE_EVENT"

    // Play services drops fences on force stop, on a data clear and while location
    // is off (GEOFENCE_NOT_AVAILABLE). None of these reach a manifest receiver, so
    // re-register when the process starts and when location returns while it runs.
    // Rule edits happen on the main thread.
    fun monitor(context: Context) {
      val app = context.applicationContext
      Handler(Looper.getMainLooper()).post {
        val store = Places(app)
        if (store.places.any { it.enabled }) store.restore {}
        ContextCompat.registerReceiver(
            app,
            object : BroadcastReceiver() {
              override fun onReceive(context: Context, intent: Intent) {
                val current = Places(app)
                val on =
                    app.getSystemService(LocationManager::class.java)?.let {
                      LocationManagerCompat.isLocationEnabled(it)
                    } == true
                if (on && current.failed) current.restore {}
              }
            },
            IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
      }
    }
  }
}

class PlaceReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val store = Places(context.applicationContext)
    val app = UninitializedApp.get()
    when (intent.action) {
      // A reboot ends the session that an update would restore. Always-on may already be back.
      Intent.ACTION_BOOT_COMPLETED -> {
        if (!app.hasActiveVpn()) app.tunnelWasActive = false
        UpdateReconnect.clear(app.toolsPrefs())
      }
      Intent.ACTION_MY_PACKAGE_REPLACED ->
          UpdateReconnect.afterReplacement(
              app.toolsPrefs(),
              app.hasActiveVpn(),
              app.tunnelWasActive,
          ) {
            Everyday.reconnectAfterUpdate(app, wasActive = true)
          }
    }
    when (intent.action) {
      Intent.ACTION_BOOT_COMPLETED,
      Intent.ACTION_MY_PACKAGE_REPLACED -> {
        if (store.places.none { it.enabled }) return
        val pending = goAsync()
        store.restore { pending.finish() }
      }
      Places.EVENT -> {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError() || !context.hasPlacePermissions()) {
          store.markFailure()
          return
        }
        val entered =
            when (event.geofenceTransition) {
              Geofence.GEOFENCE_TRANSITION_ENTER -> true
              Geofence.GEOFENCE_TRANSITION_EXIT -> false
              else -> return
            }
        store.crossing(event.triggeringGeofences.orEmpty().map { it.requestId }.toSet(), entered)
      }
    }
  }
}
