// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

/** 服务/广播之间共享的 action 与 extra 名。全部显式组件 + 包内广播，不导出。 */
object MonitorIntents {
  const val ACTION_RECONCILE = "com.openminis.leavehome.action.RECONCILE"
  const val ACTION_REFRESH = "com.openminis.leavehome.action.REFRESH"
  const val ACTION_STOP = "com.openminis.leavehome.action.STOP"
  const val ACTION_GEOFENCE = "com.openminis.leavehome.action.GEOFENCE"
  const val ACTION_GEOFENCE_EXIT = "com.openminis.leavehome.action.GEOFENCE_EXIT"
  const val ACTION_IGNORE = "com.openminis.leavehome.action.IGNORE"
  const val ACTION_COMPLETE = "com.openminis.leavehome.action.COMPLETE"
  const val ACTION_BOOT = "com.openminis.leavehome.action.BOOT"

  const val EXTRA_REASON = "reason"
  const val EXTRA_EPOCH = "epoch"
  const val EXTRA_ROUND = "round"
  const val EXTRA_GEOFENCE_TYPE = "geofence_type"
  const val EXTRA_TRIGGER_LOCATION = "trigger_location"
  const val EXTRA_TASK_ID = "task_id"
  const val EXTRA_WINDOW_ID = "window_id"
  const val EXTRA_DATE = "date"

  const val NOTIFICATION_REMINDER_ID = 1001
  const val NOTIFICATION_SERVICE_ID = 1002

  /** 单轮提醒有效期上限（5 分钟后的 follow-up 只做“静默更新/清除”，不承诺精确 5 分钟）。 */
  const val FOLLOW_UP_DELAY_MS = 5 * 60 * 1000L
}
