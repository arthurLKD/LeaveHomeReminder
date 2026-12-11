// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openminis.leavehome.data.MonitoringAccess
import com.openminis.leavehome.data.OccurrenceStore
import com.openminis.leavehome.data.TaskOccurrenceKey
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 通知交互入口。
 *
 * 设计要点：
 * - **先写本地状态，再尽力通知服务**：通知操作发生在后台，Android 12+ 可能禁止后台启动服务，
 *   所以不能依赖“服务一定能被拉起”；
 * - 划掉提醒（deleteIntent）=> 忽略“当前轮”，epoch + round token 双校验，旧通知删不掉新轮；
 * - 完成（ACTION_COMPLETE）=> 只记录完成（窗口锁当天、不可撤销），绝不重发通知；
 * - 两种情况都不会恢复已作废的轮次。
 */
class ReminderActionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    if (intent == null) return
    try {
      when (intent.action) {
        MonitorIntents.ACTION_IGNORE -> handleIgnore(context, intent)
        MonitorIntents.ACTION_COMPLETE -> handleComplete(context, intent)
        else -> Unit
      }
    } catch (_: Throwable) {
      // 通知交互失败不允许崩溃。
    }
  }

  private fun handleIgnore(context: Context, intent: Intent) {
    val store = OccurrenceStore(context)
    val token = intent.getStringExtra(MonitorIntents.EXTRA_ROUND)
    val epoch = intent.getLongExtra(MonitorIntents.EXTRA_EPOCH, -1L)
    // 旧通知（旧 epoch / 旧轮次）不允许影响当前轮。
    if (epoch != -1L && epoch != MonitoringAccess.epoch(context)) return
    if (token != null && token != store.currentRoundToken()) return

    // 先落本地状态：即使服务拉不起来，本轮也确实被忽略了。
    runCatching { store.ignoreRound() }
    runCatching {
      context.getSystemService(NotificationManager::class.java)
        ?.cancel(MonitorIntents.NOTIFICATION_REMINDER_ID)
    }
    // 再尽力让活着的服务同步内存状态（失败无所谓，review 会收敛）。
    if (MonitorForegroundService.serviceRunning.value) {
      val next = Intent(context, MonitorForegroundService::class.java).apply {
        action = MonitorIntents.ACTION_IGNORE
        setPackage(context.packageName)
        putExtra(MonitorIntents.EXTRA_EPOCH, epoch)
        token?.let { putExtra(MonitorIntents.EXTRA_ROUND, it) }
      }
      runCatching { context.startService(next) }
    }
  }

  private fun handleComplete(context: Context, intent: Intent) {
    val taskId = intent.getStringExtra(MonitorIntents.EXTRA_TASK_ID) ?: return
    val windowId = intent.getStringExtra(MonitorIntents.EXTRA_WINDOW_ID) ?: return
    val date = intent.getStringExtra(MonitorIntents.EXTRA_DATE) ?: return
    val key = runCatching {
      TaskOccurrenceKey(taskId, windowId, LocalDate.parse(date))
    }.getOrNull() ?: return

    val store = OccurrenceStore(context)
    val now = LocalDateTime.now()
    val ok = runCatching { store.complete(key, now) }.getOrDefault(false)
    if (!ok) return

    val remaining = runCatching { store.remaining(now) }.getOrDefault(emptyList())
    if (remaining.isEmpty()) {
      runCatching {
        context.getSystemService(NotificationManager::class.java)
          ?.cancel(MonitorIntents.NOTIFICATION_REMINDER_ID)
      }
    }
    if (MonitorForegroundService.serviceRunning.value) {
      val next = Intent(context, MonitorForegroundService::class.java).apply {
        action = MonitorIntents.ACTION_COMPLETE
        setPackage(context.packageName)
        putExtra(MonitorIntents.EXTRA_TASK_ID, taskId)
        putExtra(MonitorIntents.EXTRA_WINDOW_ID, windowId)
        putExtra(MonitorIntents.EXTRA_DATE, date)
      }
      runCatching { context.startService(next) }
    }
  }
}
