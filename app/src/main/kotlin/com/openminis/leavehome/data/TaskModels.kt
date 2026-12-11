// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

data class TimeWindow(
  val id: String = UUID.randomUUID().toString(),
  val start: String = "07:00",
  val end: String = "09:00",
)

data class ReminderTask(
  val id: String = UUID.randomUUID().toString(),
  val title: String,
  val weekdays: Set<Int> = setOf(1, 2, 3, 4, 5, 6, 7),
  val windows: List<TimeWindow> = listOf(TimeWindow()),
  val enabled: Boolean = true,
)

data class TaskOccurrenceKey(val taskId: String, val windowId: String, val date: LocalDate)

object TaskRules {
  private val clockPattern = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

  fun isValidWindow(window: TimeWindow): Boolean {
    if (window.id.isBlank()) return false
    val start = parseTime(window.start) ?: return false
    val end = parseTime(window.end) ?: return false
    return end > start
  }

  /** Strict, ASCII HH:mm only; seconds, whitespace and 24:00 are not supported. */
  fun parseTime(value: String): LocalTime? = if (clockPattern.matches(value)) {
    LocalTime.of(value.substring(0, 2).toInt(), value.substring(3, 5).toInt())
  } else null

  fun isValidTask(task: ReminderTask): Boolean = task.id.isNotBlank() &&
    task.title.isNotBlank() && task.weekdays.isNotEmpty() &&
    task.weekdays.all { it in 1..7 } && task.windows.isNotEmpty() &&
    task.windows.all(::isValidWindow) &&
    task.windows.map { it.id }.distinct().size == task.windows.size

  fun isValidTasks(tasks: List<ReminderTask>): Boolean = tasks.all(::isValidTask) &&
    tasks.map { it.id }.distinct().size == tasks.size

  /**
   * Pass the phone's local time and date. Each window is eligible on [00:00, end);
   * start is advisory. Weekdays are shared by the task; overnight windows are invalid.
   * Invalid tasks fail closed, and repeated input never duplicates an occurrence key.
   */
  fun eligibleOccurrences(tasks: List<ReminderTask>, now: LocalTime, date: LocalDate): List<TaskOccurrenceKey> {
    val weekday = date.dayOfWeek.value
    return tasks.asSequence()
      .filter { it.enabled && isValidTask(it) && weekday in it.weekdays }
      .flatMap { task ->
        task.windows.asSequence()
          .filter { window -> parseTime(window.end)?.let { now < it } == true }
          .map { window -> TaskOccurrenceKey(task.id, window.id, date) }
      }
      .distinct()
      .toList()
  }
}
