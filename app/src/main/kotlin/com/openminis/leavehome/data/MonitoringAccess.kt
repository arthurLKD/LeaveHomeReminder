// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * 监测可用性判定。UI 与服务共用同一套结论，避免“看起来在跑其实跑不了”。
 *
 * [problems] 为空才允许启动前台服务；任何一条不为空都必须明确告知用户，禁止静默降级。
 */
object MonitoringAccess {
  const val CHANNEL_SERVICE = "monitor_service_v1"
  const val CHANNEL_REMINDER = "monitor_reminder_v1"

  private const val PREFS = "leave_home_monitor"
  private const val KEY_NOTE = "availability_note"
  private const val KEY_STATUS = "last_status"
  private const val KEY_EPOCH = "epoch"

  const val PROBLEM_NO_HOME = "还没有设置家庭 Wi-Fi 与位置"
  const val PROBLEM_TASKS_UNREADABLE = "事项数据无法读取，监测已暂停"
  const val PROBLEM_NO_TASKS = "没有启用的任务"
  const val PROBLEM_NO_GMS = "设备没有可用的 Google Play 服务，无法后台定位"
  const val PROBLEM_NO_FINE = "缺少精确位置权限"
  const val PROBLEM_NO_BACKGROUND = "缺少“始终允许”的后台位置权限"
  const val PROBLEM_LOCATION_OFF = "系统定位服务已关闭"
  const val PROBLEM_NO_NOTIFICATION = "通知不可用（权限关闭或渠道被屏蔽）"

  /** 与“有没有任务”无关的硬性条件（权限 / GMS / 定位开关 / 通知 / 家庭档案 / 数据可读）。 */
  fun hardProblems(context: Context): List<String> = buildList {
    if (HomeProfileStore(context).load() == null) add(PROBLEM_NO_HOME)
    if (runCatching { TaskStore(context).load() }.isFailure) add(PROBLEM_TASKS_UNREADABLE)
    if (!LocationSupport.hasGms(context)) add(PROBLEM_NO_GMS)
    if (!LocationSupport.hasFine(context)) add(PROBLEM_NO_FINE)
    if (!LocationSupport.hasBackground(context)) add(PROBLEM_NO_BACKGROUND)
    if (!LocationSupport.enabled(context)) add(PROBLEM_LOCATION_OFF)
    if (!notificationsUsable(context)) add(PROBLEM_NO_NOTIFICATION)
  }

  /** 全部问题（UI 展示用）。空列表 = 可以运行。 */
  fun problems(context: Context): List<String> = buildList {
    addAll(hardProblems(context))
    val tasks = runCatching { TaskStore(context).load() }.getOrNull()
    if (tasks != null && tasks.none { it.enabled && it.title.isNotBlank() }) add(PROBLEM_NO_TASKS)
  }

  fun isReady(context: Context): Boolean = problems(context).isEmpty()

  /** 通知权限 + 通知总开关 + 渠道未被屏蔽。渠道不存在视为可用（服务启动时会创建）。 */
  fun notificationsUsable(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 33 &&
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    if (Build.VERSION.SDK_INT >= 26) {
      for (id in listOf(CHANNEL_SERVICE, CHANNEL_REMINDER)) {
        val channel = runCatching { manager.getNotificationChannel(id) }.getOrNull() ?: continue
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false
      }
    }
    return true
  }

  /** 幂等创建两个渠道：常驻静默 + 提醒（可响铃，锁屏不泄露内容）。 */
  fun ensureChannels(context: Context) {
    if (Build.VERSION.SDK_INT < 26) return
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val service = NotificationChannel(CHANNEL_SERVICE, "监测状态", NotificationManager.IMPORTANCE_LOW).apply {
      description = "后台监测运行时的常驻通知"
      setShowBadge(false)
      enableVibration(false)
      setSound(null, null)
      lockscreenVisibility = android.app.Notification.VISIBILITY_SECRET
    }
    val reminder = NotificationChannel(CHANNEL_REMINDER, "离家待办提醒", NotificationManager.IMPORTANCE_HIGH).apply {
      description = "离开家时提醒当前待办"
      setShowBadge(true)
      enableVibration(true)
      lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
    }
    runCatching {
      manager.createNotificationChannel(service)
      manager.createNotificationChannel(reminder)
    }
  }

  // ---- 可用性说明 / 状态持久化（供 UI 冷启动读取） ----

  fun saveNote(context: Context, note: String) {
    prefs(context).edit().putString(KEY_NOTE, note).commit()
  }

  fun note(context: Context): String? = prefs(context).getString(KEY_NOTE, null)

  fun clearNote(context: Context) {
    prefs(context).edit().remove(KEY_NOTE).apply()
  }

  fun saveStatus(context: Context, status: String) {
    prefs(context).edit().putString(KEY_STATUS, status).commit()
  }

  fun lastStatus(context: Context): String = prefs(context).getString(KEY_STATUS, "未启动") ?: "未启动"

  /** 服务代际号：用于让旧通知/旧地理围栏回调失效。 */
  fun epoch(context: Context): Long = prefs(context).getLong(KEY_EPOCH, 0L)

  fun newEpoch(context: Context): Long {
    val next = maxOf(System.currentTimeMillis(), epoch(context) + 1)
    // commit：epoch 必须在本次进程内立刻持久化，否则旧通知可能在新进程里仍被判为“当前”。
    prefs(context).edit().putLong(KEY_EPOCH, next).commit()
    return next
  }

  private fun prefs(context: Context) =
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
