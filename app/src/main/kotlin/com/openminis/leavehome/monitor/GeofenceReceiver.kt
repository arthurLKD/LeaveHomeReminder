// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import com.google.android.gms.location.Geofence
import com.openminis.leavehome.data.HomeProfileStore
import com.openminis.leavehome.data.LocationSupport
import com.openminis.leavehome.data.MonitoringAccess
import com.openminis.leavehome.data.Presence

/**
 * 地理围栏回调入口。
 *
 * 严格约束：
 * - 收到 EXIT 绝不等于“现在在外面”。必须拿到 triggeringLocation，且它足够新鲜、
 *   经半径判定确实是 OUTSIDE，才允许继续；
 * - requestId 里带 epoch：与当前 epoch 不一致的迟到回调直接丢弃；
 * - 只把结论路由给“活着的”前台服务（服务内还会再校验 Wi-Fi 身份）；
 * - 服务已被系统杀掉时不重建武装状态，也不补发旧提醒 —— 直接丢弃，
 *   等用户下次打开应用重新走“在家稳定 2 分钟”。
 */
class GeofenceReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    if (intent == null || intent.action != MonitorIntents.ACTION_GEOFENCE) return
    try {
      val event = com.google.android.gms.location.GeofencingEvent.fromIntent(intent) ?: return
      if (event.hasError()) return
      val type = event.geofenceTransition
      val triggering = event.triggeringLocation ?: return
      // 延迟投递的旧事件：超时即丢弃。
      if (LocationSupport.ageMs(triggering) > MAX_EVENT_AGE_MS) return

      // 围栏 requestId 里的 epoch 必须与当前一致（旧代际回调不允许影响新轮）。
      val epoch = epochOf(event.triggeringGeofences)
      if (epoch != null && epoch != MonitoringAccess.epoch(context)) return
      if (epoch == null && type != Geofence.GEOFENCE_TRANSITION_ENTER) {
        // 无法确认代际时只允许“无害的 ENTER 重新采样”，不允许 EXIT 触发提醒。
        return
      }

      val profile = HomeProfileStore(context).load() ?: return
      if (type == Geofence.GEOFENCE_TRANSITION_EXIT &&
        LocationSupport.presence(profile, triggering, MAX_EVENT_AGE_MS) != Presence.OUTSIDE
      ) {
        return
      }
      if (type != Geofence.GEOFENCE_TRANSITION_EXIT && type != Geofence.GEOFENCE_TRANSITION_ENTER) return

      if (!MonitorForegroundService.serviceRunning.value) {
        // 服务不在 => 没有武装轮次，绝不补发通知。
        MonitoringAccess.saveNote(context, "收到围栏事件但监测未运行，已忽略（不会补发旧提醒）")
        return
      }
      // epoch 未知（理论上不应发生）时传 -1，服务端会跳过代际校验。
      forward(context, intent, triggering, type, epoch ?: -1L)
    } catch (_: Throwable) {
      // 广播里任何异常都不能让应用崩掉。
    }
  }

  private fun epochOf(geofences: List<Geofence>?): Long? {
    val id = geofences?.firstOrNull()?.requestId ?: return null
    if (!id.startsWith(GeofenceSupport.PREFIX + ":")) return null
    return id.substringAfterLast(':').toLongOrNull()
  }

  private fun forward(context: Context, source: Intent, location: Location, type: Int, epoch: Long) {
    val next = Intent(context, MonitorForegroundService::class.java).apply {
      action = MonitorIntents.ACTION_GEOFENCE
      setPackage(context.packageName)
      putExtra(MonitorIntents.EXTRA_GEOFENCE_TYPE, type)
      putExtra(MonitorIntents.EXTRA_EPOCH, epoch)
      // 来源 intent 里 GMS 的原始 extra 一并带上（服务端解析更完整）。
      source.extras?.let { putExtras(it) }
      putExtra(MonitorIntents.EXTRA_TRIGGER_LOCATION, location)
      putExtra(MonitorIntents.EXTRA_GEOFENCE_TYPE, type)
      putExtra(MonitorIntents.EXTRA_EPOCH, epoch)
    }
    runCatching { context.startService(next) }
  }

  private companion object {
    const val MAX_EVENT_AGE_MS = 120_000L
  }
}
