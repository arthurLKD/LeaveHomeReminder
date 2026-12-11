// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 定位能力封装。只做“低频、低精度、按需”取位：
 * - 不主动轮询；调用方按状态机需要请求一次 fix；
 * - 任何返回的 Location 都必须通过 [presence] 的新鲜度/精度判定，过期数据一律视为 UNKNOWN；
 * - 无 GMS 时明确不可用（返回 null），不做静默降级。
 */
object LocationSupport {
  /** 超过该精度的定位不参与判定。 */
  const val MAX_ACCURACY_METERS = 150f

  /** 位置“新鲜”的默认时限（2 分钟）。 */
  const val DEFAULT_MAX_AGE_MS = 120_000L

  /** 单次 fix 的等待上限。 */
  const val FIX_TIMEOUT_MS = 20_000L

  fun hasFine(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

  fun hasBackground(context: Context): Boolean = Build.VERSION.SDK_INT < 29 ||
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

  fun enabled(context: Context): Boolean {
    val manager = context.getSystemService(LocationManager::class.java) ?: return false
    return try {
      if (Build.VERSION.SDK_INT >= 28) {
        manager.isLocationEnabled
      } else {
        manager.isProviderEnabled(LocationManager.GPS_PROVIDER) || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
      }
    } catch (_: Throwable) {
      false
    }
  }

  /** Google Play 服务是否可用（只查本地状态，不触发任何网络/弹窗）。 */
  fun hasGms(context: Context): Boolean = try {
    GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
  } catch (_: Throwable) {
    false
  }

  /** 单调时钟优先的年龄计算，避免系统时间被改动导致“新鲜”误判。 */
  fun ageMs(location: Location): Long {
    val nowElapsed = SystemClock.elapsedRealtimeNanos()
    val elapsed = location.elapsedRealtimeNanos
    if (elapsed > 0L && nowElapsed >= elapsed) return (nowElapsed - elapsed) / 1_000_000L
    return (System.currentTimeMillis() - location.time).coerceAtLeast(0L)
  }

  fun isFresh(location: Location?, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Boolean =
    location != null && ageMs(location) <= maxAgeMs

  fun distanceMeters(profile: HomeProfile, location: Location): Float {
    val result = FloatArray(1)
    Location.distanceBetween(profile.latitude, profile.longitude, location.latitude, location.longitude, result)
    return result[0]
  }

  /**
   * 三态映射：精度不足 / 过期 / 落在半径与精度之间的模糊带 => UNKNOWN（不触发任何“离家”判断）。
   */
  fun presence(profile: HomeProfile, location: Location?, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Presence {
    if (location == null) return Presence.UNKNOWN
    if (!location.hasAccuracy()) return Presence.UNKNOWN
    if (location.accuracy <= 0f || location.accuracy > MAX_ACCURACY_METERS) return Presence.UNKNOWN
    if (ageMs(location) > maxAgeMs) return Presence.UNKNOWN
    val distance = distanceMeters(profile, location)
    if (!distance.isFinite()) return Presence.UNKNOWN
    if (distance <= profile.radiusMeters) return Presence.HOME
    val margin = location.accuracy.coerceAtMost(50f)
    return if (distance > profile.radiusMeters + margin) Presence.OUTSIDE else Presence.UNKNOWN
  }

  /** 兼容旧调用：按默认超时取一次当前位置。 */
  fun current(context: Context, executor: Executor, callback: (Location?) -> Unit) {
    currentWithTimeout(context, executor, FIX_TIMEOUT_MS, callback)
  }

  fun currentWithTimeout(context: Context, executor: Executor, timeoutMs: Long, callback: (Location?) -> Unit) {
    if (!hasFine(context) || !enabled(context) || !hasGms(context)) {
      executor.execute { callback(null) }
      return
    }
    val delivered = AtomicBoolean(false)
    val cancellation = CancellationTokenSource()
    val handler = Handler(Looper.getMainLooper())
    val finish: (Location?) -> Unit = { location ->
      if (delivered.compareAndSet(false, true)) {
        handler.removeCallbacksAndMessages(null)
        callback(location)
      }
    }
    try {
      val client = LocationServices.getFusedLocationProviderClient(context)
      val task = client.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cancellation.token)
      if (timeoutMs > 0L) {
        // 超时必须回调 null，否则调用方的 in-flight 标记会永久卡住。
        handler.postDelayed({
          runCatching { cancellation.cancel() }
          finish(null)
        }, timeoutMs)
      }
      task.addOnSuccessListener(executor) { location -> finish(location) }
        .addOnFailureListener(executor) { finish(null) }
    } catch (_: SecurityException) {
      executor.execute { finish(null) }
    } catch (_: Throwable) {
      executor.execute { finish(null) }
    }
  }

  /** 最近一次缓存位置（可能过期，调用方需自行判新鲜度）。 */
  fun last(context: Context, executor: Executor, callback: (Location?) -> Unit) {
    if (!hasFine(context) || !hasGms(context)) {
      executor.execute { callback(null) }
      return
    }
    try {
      LocationServices.getFusedLocationProviderClient(context).lastLocation
        .addOnSuccessListener(executor) { location -> callback(location) }
        .addOnFailureListener(executor) { callback(null) }
    } catch (_: SecurityException) {
      executor.execute { callback(null) }
    } catch (_: Exception) {
      executor.execute { callback(null) }
    }
  }
}
