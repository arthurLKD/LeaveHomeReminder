// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.leavehome.IsolatedPrefsContext
import com.openminis.leavehome.RealPrefsGuard
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalDateTime

/** 只读写 test_iso_ prefs；不启动服务、不发送通知、不使用真实家庭数据。 */
@RunWith(AndroidJUnit4::class)
class OccurrenceStoreInstrumentedTest {
  private lateinit var isolated: IsolatedPrefsContext
  private lateinit var store: OccurrenceStore
  private lateinit var task: ReminderTask
  private lateinit var now: LocalDateTime
  private var realPrefsBefore = ""
  private val date: LocalDate get() = now.toLocalDate()
  private fun key(window: String = "fixture-am") = TaskOccurrenceKey(task.id, window, date)
  private fun save(tasks: List<ReminderTask> = listOf(task)) = TaskStore(isolated).save(tasks)
  private fun open(keys: List<TaskOccurrenceKey> = listOf(key()), token: String = "fixture-round") {
    assertTrue(store.openRound(keys, token, now))
  }

  @Before fun setUp() {
    val base = InstrumentationRegistry.getInstrumentation().targetContext
    realPrefsBefore = RealPrefsGuard.fingerprint(base)
    isolated = IsolatedPrefsContext(base)
    isolated.cleanup()
    now = LocalDate.now().atTime(8, 0)
    task = ReminderTask(
      id = "fixture-task", title = "Fixture private title", weekdays = setOf(date.dayOfWeek.value),
      windows = listOf(
        TimeWindow("fixture-am", "07:00", "10:00"),
        TimeWindow("fixture-pm", "17:00", "18:00"),
      ),
    )
    save()
    store = OccurrenceStore(isolated)
  }

  @After fun tearDown() {
    val names = isolated.usedNames()
    isolated.cleanup()
    assertEquals(realPrefsBefore, RealPrefsGuard.fingerprint(InstrumentationRegistry.getInstrumentation().targetContext))
    names.forEach { assertFalse(isolated.prefsFile(it.removePrefix(IsolatedPrefsContext.PREFIX)).exists()) }
  }

  @Test fun unopenedOccurrencesCannotBeDisplayedOrCompleted() {
    assertTrue(store.activeItems(listOf(task), now).isEmpty())
    assertTrue(store.remaining(now).isEmpty())
    assertFalse(store.complete(key(), now))
    assertFalse(store.completeRound(now))
    assertFalse(store.isCompleted(key()))
  }

  @Test fun newTasksAndSameTokenNeverAppendOrReopenOldRound() {
    open()
    val before = store.currentRound()!!
    val added = task.copy(id = "fixture-added", title = "Fixture added")
    save(listOf(task, added))
    assertTrue(store.ignoreRound())
    assertTrue(store.openRound(listOf(key("fixture-pm"), TaskOccurrenceKey(added.id, "fixture-am", date)), before.id, now))
    assertTrue(store.openRound(emptyList(), before.id, now))
    assertEquals(before.openedAtMs, store.currentRound()!!.openedAtMs)
    assertEquals(listOf(key()), store.snapshotItems().map { it.key })
    assertEquals(listOf(key()), store.activeItems(listOf(task, added), now).map { it.key })
    assertTrue(store.isRoundIgnored())
  }

  @Test fun windowsCompleteIndependentlyAndPersistAcrossInstancesAndRounds() {
    open(listOf(key(), key("fixture-pm")))
    assertTrue(store.complete(key(), now))
    val fresh = OccurrenceStore(isolated)
    assertTrue(fresh.isCompleted(key()))
    assertFalse(fresh.isCompleted(key("fixture-pm")))
    assertEquals(listOf(key("fixture-pm")), fresh.remaining(now).map { it.key })
    assertTrue(fresh.activeItems(listOf(task), now).first { it.key == key() }.completed)
    assertTrue(fresh.closeRound())
    assertTrue(fresh.isCompleted(key()))
    assertFalse(fresh.openRound(listOf(key()), "only-completed", now))
    assertTrue(fresh.openRound(listOf(key(), key("fixture-pm")), "next-round", now))
    assertEquals(listOf(key("fixture-pm")), fresh.snapshotItems().map { it.key })
  }

  @Test fun ignoreIsRoundOnlyAndDoesNotRemoveCompletionEntry() {
    open(listOf(key(), key("fixture-pm")))
    assertTrue(store.ignoreRound())
    assertEquals(2, store.activeItems(listOf(task), now).size)
    assertTrue(store.complete(key(), now))
    assertTrue(store.isRoundIgnored())
    assertTrue(store.closeRound())
    open(listOf(key("fixture-pm")), "next-round")
    assertFalse(store.isRoundIgnored())
    assertTrue(store.isCompleted(key()))
    assertTrue(store.completeRound(now))
    assertTrue(OccurrenceStore(isolated).isCompleted(key("fixture-pm")))
  }

  @Test fun endIsExclusiveAndDateMustMatchEvenForCompletedEntries() {
    open()
    assertFalse(store.complete(key().copy(date = date.plusDays(1)), now))
    assertTrue(store.complete(key(), date.atTime(9, 59, 59)))
    assertFalse(store.complete(key(), date.atTime(10, 0)))
    assertFalse(store.complete(key(), now.plusDays(1)))
    assertTrue(store.remaining(date.atTime(10, 0)).isEmpty())
    assertTrue(store.activeItems(listOf(task), date.atTime(10, 0)).isEmpty())
    assertFalse(store.completeRound(date.atTime(10, 0)))
  }

  @Test fun startIsAdvisoryAndDoesNotDelayAnEligibleDeparture() {
    val early = date.atTime(0, 1)
    assertTrue(store.openRound(listOf(key("fixture-pm")), "early-round", early))
    assertTrue(store.complete(key("fixture-pm"), early))
  }

  private fun assertOldEntryInvalid(next: List<ReminderTask>) {
    save(next)
    assertTrue(store.remaining(now).isEmpty())
    assertTrue(store.activeItems(next, now).isEmpty())
    assertFalse(store.complete(key(), now))
    assertFalse(store.completeRound(now))
    assertTrue(store.reconcileCurrent(next))
    assertTrue(store.snapshotItems().isEmpty())
    assertEquals("fixture-round", store.currentRoundToken())
    // 复原/重新启用也不得复活旧轮条目。
    save()
    val fresh = OccurrenceStore(isolated)
    assertTrue(fresh.remaining(now).isEmpty())
    assertFalse(fresh.complete(key(), now))
    assertTrue(fresh.openRound(listOf(key()), "next-round", now))
    assertEquals(listOf(key()), fresh.remaining(now).map { it.key })
  }

  @Test fun changingStartInvalidatesAndPermanentlyPrunesOldEntry() {
    open()
    assertOldEntryInvalid(listOf(task.copy(windows = task.windows.map {
      if (it.id == "fixture-am") it.copy(start = "07:30") else it
    })))
  }

  @Test fun changingEndInvalidatesAndPermanentlyPrunesOldEntry() {
    open()
    assertOldEntryInvalid(listOf(task.copy(windows = task.windows.map {
      if (it.id == "fixture-am") it.copy(end = "11:00") else it
    })))
  }

  @Test fun removingOriginalWeekdayInvalidatesOldEntry() {
    open()
    assertOldEntryInvalid(listOf(task.copy(weekdays = setOf(date.plusDays(1).dayOfWeek.value))))
  }

  @Test fun disablingThenEnablingOnlyAffectsNextRound() {
    open()
    val disabled = listOf(task.copy(enabled = false))
    save(disabled)
    // 必须在停用时同步；即使期间没有读取清单也不能在重新启用后复活。
    assertTrue(store.reconcileCurrent(disabled))
    assertOldEntryInvalid(disabled)
  }

  @Test fun deletingThenRestoringOnlyAffectsNextRound() {
    open()
    assertTrue(store.reconcileCurrent(emptyList()))
    assertOldEntryInvalid(emptyList())
  }

  @Test fun removingWindowInvalidatesOldEntry() {
    open()
    assertOldEntryInvalid(listOf(task.copy(windows = task.windows.filterNot { it.id == "fixture-am" })))
  }

  @Test fun completedEntryStillRequiresUnchangedCurrentRules() {
    open()
    assertTrue(store.complete(key(), now))
    val changed = listOf(task.copy(enabled = false))
    save(changed)
    assertFalse(store.complete(key(), now))
    assertTrue(store.activeItems(changed, now).isEmpty())
    assertTrue(store.isCompleted(key()))
  }

  @Test fun openFiltersMissingDisabledExpiredWrongDateAndDuplicates() {
    val disabled = task.copy(id = "fixture-disabled", enabled = false)
    val wrongDay = task.copy(id = "fixture-other-day", weekdays = setOf(date.plusDays(1).dayOfWeek.value))
    save(listOf(task, disabled, wrongDay))
    val invalid = listOf(
      key().copy(taskId = "missing"), key("missing"), key().copy(date = date.minusDays(1)),
      key().copy(date = date.plusDays(1)), key().copy(taskId = disabled.id), key().copy(taskId = wrongDay.id),
    )
    assertFalse(store.openRound(invalid, "invalid-round", now))
    assertNull(store.currentRound())
    assertFalse(store.openRound(listOf(key()), " ", now))
    assertFalse(store.openRound(listOf(key()), "expired-round", date.atTime(10, 0)))
    assertTrue(store.openRound(invalid + listOf(key(), key()), "valid-round", now))
    assertEquals(listOf(key()), store.snapshotItems().map { it.key })
    val round = store.currentRound()
    assertFalse(store.openRound(invalid, "invalid-replacement", now))
    assertEquals(round, store.currentRound())
  }

  @Test fun corruptTasksFailClosedWithoutPendingOrCompletion() {
    open()
    isolated.rawPrefs().edit().putString("tasks_v1", "{broken").commit()
    assertTrue(store.remaining(now).isEmpty())
    assertFalse(store.complete(key(), now))
    assertFalse(store.completeRound(now))
    assertFalse(store.openRound(listOf(key()), "new-round", now))
    assertFalse(store.isCompleted(key()))
  }

  @Test fun malformedTaskRulesFailClosed() {
    open()
    val tasks = JSONArray(isolated.rawPrefs().getString("tasks_v1", "[]"))
    tasks.getJSONObject(0).put("weekdays", JSONArray().put(99))
    isolated.rawPrefs().edit().putString("tasks_v1", tasks.toString()).commit()
    assertTrue(store.remaining(now).isEmpty())
    assertTrue(store.activeItems(TaskStore(isolated).load(), now).isEmpty())
    assertFalse(store.complete(key(), now))
  }

  @Test fun corruptRoundTimesNeverBecomeAllDayWindows() {
    open()
    val valid = isolated.rawPrefs().getString("round_v1", null)!!
    val corruptions = listOf<Pair<String, Any?>>(
      "start" to "bad", "end" to "24:00", "start" to "7:00", "end" to "07:00",
      "end" to null, "date" to "not-a-date", "windowId" to "", "title" to "",
    )
    corruptions.forEach { (field, value) ->
      val round = JSONObject(valid)
      round.getJSONArray("items").getJSONObject(0).put(field, value ?: JSONObject.NULL)
      isolated.rawPrefs().edit().putString("round_v1", round.toString()).commit()
      assertNull("corrupt $field", store.currentRound())
      assertNull(store.currentRoundToken())
      assertTrue(store.remaining(now).isEmpty())
      assertTrue(store.activeItems(listOf(task), now).isEmpty())
      assertFalse(store.complete(key(), now))
    }
    listOf("{truncated", "{}", "[]").forEach {
      isolated.rawPrefs().edit().putString("round_v1", it).commit()
      assertNull(store.currentRound())
      assertTrue(store.remaining(now).isEmpty())
    }
    isolated.rawPrefs().edit().putInt("round_v1", 42).commit()
    assertNull(store.currentRound())
    assertTrue(store.remaining(now).isEmpty())
  }
}
