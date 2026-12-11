// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.openminis.leavehome.data.HomeProfile
import com.openminis.leavehome.data.LocationSupport

/**
 * 地理围栏备用通道（半径 150m，ENTER + EXIT）。
 *
 * - 只在“已武装”轮次注册；回家/停止/关 Wi-Fi/进入 BLOCKED 立刻撤销；
 * - 注册失败不降级：调用方必须进入 BLOCKED（仅 Wi-Fi 判定被明确视为不可用）；
 * - requestId 带 epoch：旧代际的迟到回调可以被识别并丢弃；
 * - PendingIntent 必须显式且 mutable（API 31+），GMS 需要往里写 triggeringLocation。
 */
object GeofenceSupport {
  const val PREFIX = "home_geofence_v1"
  @Deprecated("Display fallback only; registration uses the stored profile radius.")
  const val RADIUS_METERS = 150f

  fun requestId(epoch: Long): String = "$PREFIX:$epoch"

  fun pendingIntent(context: Context): PendingIntent {
    val intent = Intent(context, GeofenceReceiver::class.java).apply {
      action = MonitorIntents.ACTION_GEOFENCE
      setPackage(context.packageName)
    }
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
      if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
    return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
  }

  private const val REQUEST_CODE = 4711

  private fun client(context: Context): GeofencingClient = LocationServices.getGeofencingClient(context)

  fun register(context: Context, profile: HomeProfile, epoch: Long, callback: (Boolean) -> Unit) {
    if (!LocationSupport.hasGms(context) || !LocationSupport.hasFine(context) || !LocationSupport.enabled(context)) {
      callback(false)
      return
    }
    val geofence = Geofence.Builder()
      .setRequestId(requestId(epoch))
      .setCircularRegion(profile.latitude, profile.longitude, profile.radiusMeters.coerceIn(100f, 500f))
      .setExpirationDuration(Geofence.NEVER_EXPIRE)
      .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
      .build()
    val request = GeofencingRequest.Builder()
      .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
      .addGeofence(geofence)
      .build()
    try {
      client(context).addGeofences(request, pendingIntent(context))
        .addOnSuccessListener { callback(true) }
        .addOnFailureListener { callback(false) }
    } catch (_: SecurityException) {
      // Permission may be revoked after the availability check.
      callback(false)
    } catch (_: Exception) {
      callback(false)
    }
  }

  fun unregister(context: Context, callback: (Boolean) -> Unit = {}) {
    if (!LocationSupport.hasGms(context)) {
      callback(false)
      return
    }
    runCatching {
      client(context).removeGeofences(pendingIntent(context))
        .addOnSuccessListener { callback(true) }
        .addOnFailureListener { callback(false) }
    }.onFailure { callback(false) }
  }
}
