// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskRulesTest {
  private val monday = LocalDate.parse("2026-12-14")
  private val window = TimeWindow("w", "07:00", "09:00")
  private val task = ReminderTask("t", "带饭", setOf(1), listOf(window))

  private fun eligible(tasks: List<ReminderTask> = listOf(task), time: String = "06:30",
    date: LocalDate = monday) = TaskRules.eligibleOccurrences(tasks, LocalTime.parse(time), date)

  @Test fun midnightIsIncludedAndStartIsAdvisory() {
    for (time in listOf("00:00", "06:30", "07:00", "08:59:59.999999999")) {
      assertEquals(listOf(TaskOccurrenceKey("t", "w", monday)), eligible(time = time))
    }
  }

  @Test fun endIsExclusiveForTheRestOfTheLocalDay() {
    for (time in listOf("09:00", "09:00:00.000000001", "23:59:59.999999999")) {
      assertTrue(eligible(time = time).isEmpty())
    }
  }

  @Test fun weekdaysAreTaskLevelAndApplyToEveryWindow() {
    val twoWindows = task.copy(windows = listOf(window, TimeWindow("pm", "18:00", "22:00")))
    assertEquals(2, eligible(listOf(twoWindows)).size)
    for (offset in 1L..6L) {
      assertTrue(eligible(listOf(twoWindows), date = monday.plusDays(offset)).isEmpty())
    }
  }

  @Test fun disabledTaskHasNoOccurrenceRegardlessOfTime() {
    assertTrue(eligible(listOf(task.copy(enabled = false)), "00:00").isEmpty())
    assertTrue(eligible(listOf(task.copy(enabled = false)), "08:00").isEmpty())
  }

  @Test fun multipleWindowsExpireIndependentlyAndMayBeEligibleBeforeStart() {
    val twoWindows = task.copy(windows = listOf(window, TimeWindow("pm", "18:00", "22:00")))
    assertEquals(listOf("w", "pm"), eligible(listOf(twoWindows), "06:00").map { it.windowId })
    assertEquals(listOf("pm"), eligible(listOf(twoWindows), "09:00").map { it.windowId })
    assertEquals(listOf("pm"), eligible(listOf(twoWindows), "17:00").map { it.windowId })
    assertTrue(eligible(listOf(twoWindows), "22:00").isEmpty())
  }

  @Test fun occurrenceIdentityIncludesTaskWindowAndPhoneLocalDate() {
    val everyDay = task.copy(weekdays = (1..7).toSet())
    val nextDay = eligible(listOf(everyDay), date = monday.plusDays(1)).single()
    val original = eligible(listOf(everyDay)).single()
    assertFalse(original == nextDay)
    assertEquals(monday.plusDays(1), nextDay.date)
    val otherTask = eligible(listOf(everyDay.copy(id = "other"))).single()
    assertFalse(original == otherTask)
    val otherWindow = eligible(listOf(everyDay.copy(windows = listOf(window.copy(id = "other"))))).single()
    assertFalse(original == otherWindow)
  }

  @Test fun repeatedTaskSnapshotsDoNotDuplicateOccurrenceKeys() {
    assertEquals(eligible(), eligible(listOf(task, task, task)))
  }

  @Test fun overlappingWindowsRemainSeparateOccurrences() {
    val overlap = task.copy(windows = listOf(window, TimeWindow("w2", "08:00", "09:00")))
    val keys = eligible(listOf(overlap), "08:30")
    assertEquals(listOf("w", "w2"), keys.map { it.windowId })
    assertEquals(2, keys.toSet().size)
  }

  @Test fun strictlyFormattedTimesAcceptOnlyActualClockMinutes() {
    for (value in listOf("00:00", "07:00", "12:34", "23:59")) {
      assertEquals(LocalTime.parse(value), TaskRules.parseTime(value))
    }
    for (value in listOf("", "7:00", "07:0", "07:00:00", "07:00:01", "07:00.0",
      " 07:00", "07:00 ", "07:00\n", "24:00", "23:60", "25:00", "-1:00",
      "07：00", "０７:００", "07:00Z", "07:00+08:00", "bad")) {
      assertNull("Unexpected valid time: $value", TaskRules.parseTime(value))
    }
  }

  @Test fun all1440ClockMinutesParseAndRoundTrip() {
    for (hour in 0..23) for (minute in 0..59) {
      val text = hour.toString().padStart(2, '0') + ":" + minute.toString().padStart(2, '0')
      assertEquals(LocalTime.of(hour, minute), TaskRules.parseTime(text))
    }
  }

  @Test fun equalReversedAndOvernightWindowsAreRejected() {
    for (invalid in listOf(window.copy(start = "09:00"), window.copy(start = "10:00"),
      window.copy(start = "22:00", end = "02:00"), window.copy(end = "00:00"))) {
      assertFalse(TaskRules.isValidWindow(invalid))
      assertTrue(eligible(listOf(task.copy(windows = listOf(invalid)))).isEmpty())
    }
  }

  @Test fun midnightStartAndLastMinuteEndAreValidWithoutMidnightRollover() {
    val allDay = window.copy(start = "00:00", end = "23:59")
    assertTrue(TaskRules.isValidWindow(allDay))
    assertEquals(1, eligible(listOf(task.copy(windows = listOf(allDay))), "00:00").size)
    assertEquals(1, eligible(listOf(task.copy(windows = listOf(allDay))), "23:58:59.999999999").size)
    assertTrue(eligible(listOf(task.copy(windows = listOf(allDay))), "23:59").isEmpty())
  }

  @Test fun emptyOrOutOfRangeWeekdaysAreInvalidAndNeverEligible() {
    for (days in listOf(emptySet(), setOf(0), setOf(8), setOf(1, 8))) {
      val invalid = task.copy(weekdays = days)
      assertFalse(TaskRules.isValidTask(invalid))
      assertTrue(eligible(listOf(invalid)).isEmpty())
    }
  }

  @Test fun blankTitlesAndIdentifiersAreRejectedWithoutConstructorExceptions() {
    for (invalid in listOf(task.copy(title = ""), task.copy(title = " \n"),
      task.copy(id = ""), task.copy(id = " "),
      task.copy(windows = listOf(window.copy(id = ""))))) {
      assertFalse(TaskRules.isValidTask(invalid))
      assertTrue(eligible(listOf(invalid)).isEmpty())
    }
    assertFalse(TaskRules.isValidWindow(window.copy(id = " ")))
  }

  @Test fun missingOrDuplicateWindowIdsCannotDescribeIndependentOccurrences() {
    for (windows in listOf(emptyList(), listOf(window, window.copy(start = "08:00")))) {
      val invalid = task.copy(windows = windows)
      assertFalse(TaskRules.isValidTask(invalid))
      assertTrue(eligible(listOf(invalid)).isEmpty())
    }
  }

  @Test fun taskValidationAllowsSharedWindowIdsBetweenDifferentTasksOnly() {
    assertTrue(TaskRules.isValidTask(task))
    assertTrue(TaskRules.isValidTasks(emptyList()))
    assertTrue(TaskRules.isValidTasks(listOf(task, task.copy(id = "other"))))
    assertFalse(TaskRules.isValidTasks(listOf(task, task.copy(title = "other"))))
    assertFalse(TaskRules.isValidTasks(listOf(task.copy(windows = emptyList()))))
  }

  @Test fun localSundayAndMondayUseIsoWeekdayNumbers() {
    val sundayOnly = task.copy(weekdays = setOf(7))
    assertEquals(1, eligible(listOf(sundayOnly), date = monday.minusDays(1)).size)
    assertTrue(eligible(listOf(sundayOnly), date = monday).isEmpty())
    assertEquals(1, eligible(date = monday).size)
    assertTrue(eligible(date = monday.minusDays(1)).isEmpty())
  }
}
