// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openminis.leavehome.data.MonitoringAccess

/**
 * 开机 / 应用更新后的 best effort 恢复。
 *
 * 这里只做“尝试”：后台启动前台服务可能被系统拒绝（Android 12+），
 * 强制停止后也不会被广播唤醒 —— 两种情况都只记录可用性说明，绝不自毁、不假装在运行。
 */
class MonitorBootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    if (action != Intent.ACTION_BOOT_COMPLETED &&
      action != Intent.ACTION_MY_PACKAGE_REPLACED &&
      action != "android.intent.action.QUICKBOOT_POWERON"
    ) return
    try {
      // 只检查硬性条件：没有启用的任务时不需要恢复监测（也不该报错）。
      val problems = MonitoringAccess.hardProblems(context)
      if (problems.isNotEmpty()) {
        MonitoringAccess.saveNote(context, "开机后未能恢复监测：" + problems.joinToString("；"))
        return
      }
      val hasTasks = runCatching {
        com.openminis.leavehome.data.TaskStore(context)
          .load().any { it.enabled && it.title.isNotBlank() }
      }.getOrDefault(false)
      if (!hasTasks) {
        MonitoringAccess.saveStatus(context, "未监测：没有启用的任务")
        return
      }
      val started = MonitorForegroundService.start(context, "boot:$action")
      if (!started) {
        MonitoringAccess.saveNote(context, "开机后未能恢复监测：系统限制后台启动，请打开应用")
      }
    } catch (_: Throwable) {
      runCatching { MonitoringAccess.saveNote(context, "开机恢复监测时出错，已保持关闭") }
    }
  }
}
