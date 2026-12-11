// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.openminis.leavehome.MainActivity
import com.openminis.leavehome.R
import com.openminis.leavehome.data.MonitoringAccess
import com.openminis.leavehome.data.TaskOccurrenceKey

/**
 * 通知构建。
 *
 * 隐私约束：
 * - 锁屏只显示通用文案（"有离家待办"），不含任务名、不含地点；
 * - 唯一的操作是“打开清单” → MainActivity（PendingIntent.getActivity），
 *   不做“完成/忽略”按钮，避免锁屏误操作与信息泄露；
 * - 划掉提醒 = 忽略本轮，通过 deleteIntent 带 epoch + round token，旧通知删不掉新轮。
 */
object NotificationHelper {
  const val PUBLIC_TITLE = "有离家待办"
  const val PUBLIC_TEXT = "打开清单查看"

  fun openAppIntent(context: Context): PendingIntent {
    val intent = Intent(context, MainActivity::class.java).apply {
      action = Intent.ACTION_MAIN
      addCategory(Intent.CATEGORY_LAUNCHER)
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    }
    return PendingIntent.getActivity(context, 0, intent, immutableFlags())
  }

  private fun immutableFlags(): Int =
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

  /** 常驻前台服务通知：静默、低优先级、锁屏隐藏内容。 */
  fun buildServiceNotification(context: Context, status: String): Notification {
    MonitoringAccess.ensureChannels(context)
    return NotificationCompat.Builder(context, MonitoringAccess.CHANNEL_SERVICE)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(context.getString(R.string.monitor_running))
      .setContentText(status)
      .setOngoing(true)
      .setSilent(true)
      .setOnlyAlertOnce(true)
      .setShowWhen(false)
      .setLocalOnly(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .setVisibility(NotificationCompat.VISIBILITY_SECRET)
      .setContentIntent(openAppIntent(context))
      .build()
  }

  /**
   * 单轮提醒通知。系统界面只显示通用文案与数量，任务名仅在 App 解锁后查看。
   * @param titles 本轮仍未完成的待办标题（仅取数量；为空时不构建）
   * @param completions 兼容旧调用方，永不渲染为系统通知操作。
   */
  @Suppress("UNUSED_PARAMETER")
  fun buildReminderNotification(
    context: Context,
    titles: List<String>,
    roundToken: String,
    epoch: Long,
    silent: Boolean = false,
    completions: List<CompletionAction> = emptyList(),
  ): Notification? {
    if (titles.isEmpty()) return null
    MonitoringAccess.ensureChannels(context)
    val body = "$PUBLIC_TEXT · ${titles.size} 项待办"
    val deleteIntent = PendingIntent.getBroadcast(
      context,
      // 每轮独立 request code：旧通知的 deleteIntent 永远带旧 token。
      2001 + (roundToken.hashCode() and 0xFFFF),
      Intent(context, ReminderActionReceiver::class.java).apply {
        action = MonitorIntents.ACTION_IGNORE
        setPackage(context.packageName)
        putExtra(MonitorIntents.EXTRA_EPOCH, epoch)
        putExtra(MonitorIntents.EXTRA_ROUND, roundToken)
      },
      immutableFlags(),
    )
    val builder = NotificationCompat.Builder(context, MonitoringAccess.CHANNEL_REMINDER)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(PUBLIC_TITLE)
      .setContentText(body)
      .setSubText(PUBLIC_TEXT)
      .setAutoCancel(false)
      // 内容刷新必须显式静默；仅 setOnlyAlertOnce 无法抑制渠道首次发声。
      .setSilent(silent)
      .setOnlyAlertOnce(silent)
      .setLocalOnly(true)
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setCategory(NotificationCompat.CATEGORY_REMINDER)
      .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
      .setContentIntent(openAppIntent(context))
      .setDeleteIntent(deleteIntent)

    val publicVersion = NotificationCompat.Builder(context, MonitoringAccess.CHANNEL_REMINDER)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(PUBLIC_TITLE)
      .setContentText(PUBLIC_TEXT)
      .setLocalOnly(true)
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setCategory(NotificationCompat.CATEGORY_REMINDER)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .setContentIntent(openAppIntent(context))
      .build()
    // O+ 由提醒渠道提供声音/振动，旧版需显式启用默认提醒。
    if (!silent && Build.VERSION.SDK_INT < 26) {
      builder.setDefaults(Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE)
    }
    // completions 仅保留源代码兼容；系统通知永不提供完成/忽略按钮。
    builder.setPublicVersion(publicVersion)
    return builder.build()
  }

  /** 单条待办的“完成”操作（标题过长时截断，避免撑爆通知）。 */
  data class CompletionAction(val key: TaskOccurrenceKey, val label: String) {
    companion object {
      fun of(key: TaskOccurrenceKey, title: String): CompletionAction {
        val trimmed = title.trim().ifBlank { "待办" }
        val short = if (trimmed.length <= 12) trimmed else trimmed.take(11) + "…"
        return CompletionAction(key, "完成：$short")
      }
    }
  }
}
