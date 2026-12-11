// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.leavehome.IsolatedPrefsContext
import com.openminis.leavehome.RealPrefsGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TaskStore 往返保存的仪器测试（真实 SharedPreferences 实现，跑在设备上）。
 *
 * 全部读写走 [IsolatedPrefsContext]，因此不会读到用户真实事项，也不会覆盖真实数据。
 * fixture 为虚构值：标题、星期、时间段与真实生活无关，且不含任何真实 Wi-Fi / 坐标。
 *
 * 断言对齐当前实现（并行核心代理版）：
 *  * `load()` 遇到损坏数据会抛 IllegalStateException（避免静默丢数据）；
 *  * `save()` 会校验 id 唯一、标题非空、星期 1..7、窗口合法且 id 唯一。
 */
@RunWith(AndroidJUnit4::class)
class TaskStoreInstrumentedTest {

  private lateinit var isolated: IsolatedPrefsContext
  private var realPrefsBefore = ""

  private val fixtureTasks = listOf(
    ReminderTask(
      id = "fixture-task-a",
      title = "Fixture A",
      weekdays = setOf(1, 3, 5),
      windows = listOf(
        TimeWindow(id = "fixture-window-a1", start = "06:15", end = "08:45"),
        TimeWindow(id = "fixture-window-a2", start = "17:30", end = "21:00"),
      ),
      enabled = true,
    ),
    ReminderTask(
      id = "fixture-task-b",
      title = "Fixture B",
      weekdays = setOf(7),
      windows = listOf(TimeWindow(id = "fixture-window-b1", start = "00:05", end = "23:55")),
      enabled = false,
    ),
  )

  @Before
  fun setUp() {
    val base = InstrumentationRegistry.getInstrumentation().targetContext
    realPrefsBefore = RealPrefsGuard.fingerprint(base)
    isolated = IsolatedPrefsContext(base)
    isolated.cleanup()
  }

  @After
  fun tearDown() {
    val names = isolated.usedNames()
    isolated.cleanup()
    val base = InstrumentationRegistry.getInstrumentation().targetContext
    assertEquals("测试不得改动真实 prefs 文件", realPrefsBefore, RealPrefsGuard.fingerprint(base))
    names.forEach { name ->
      assertFalse(
        "测试 prefs 文件应已删除: $name",
        isolated.prefsFile(name.removePrefix(IsolatedPrefsContext.PREFIX)).exists(),
      )
    }
  }

  @Test
  fun emptyStoreLoadsEmptyList() {
    assertTrue(TaskStore(isolated).load().isEmpty())
  }

  @Test
  fun saveThenLoadRoundTripsEveryField() {
    TaskStore(isolated).save(fixtureTasks)

    // 用新的 Store 实例读取，确保走的是持久化路径而不是内存缓存
    val loaded = TaskStore(isolated).load()

    assertEquals(2, loaded.size)
    assertEquals(fixtureTasks.map { it.id }, loaded.map { it.id })
    assertEquals(fixtureTasks.map { it.title }, loaded.map { it.title })
    assertEquals(fixtureTasks.map { it.enabled }, loaded.map { it.enabled })
    assertEquals(fixtureTasks.map { it.weekdays }, loaded.map { it.weekdays })
    assertEquals(
      fixtureTasks.map { task -> task.windows.map { Triple(it.id, it.start, it.end) } },
      loaded.map { task -> task.windows.map { Triple(it.id, it.start, it.end) } },
    )
  }

  @Test
  fun saveReplacesPreviousContentInsteadOfAppending() {
    val store = TaskStore(isolated)
    store.save(fixtureTasks)
    store.save(listOf(fixtureTasks.first().copy(title = "Fixture A2")))

    val loaded = store.load()
    assertEquals(1, loaded.size)
    assertEquals("Fixture A2", loaded.single().title)
    assertEquals("fixture-task-a", loaded.single().id)
  }

  @Test
  fun savingEmptyListClearsStoredTasks() {
    val store = TaskStore(isolated)
    store.save(fixtureTasks)
    store.save(emptyList())
    assertTrue(TaskStore(isolated).load().isEmpty())
  }

  @Test
  fun storeWritesOnlyToIsolatedPrefsFile() {
    TaskStore(isolated).save(fixtureTasks)
    val isolatedFile = isolated.prefsFile()
    assertTrue("隔离 prefs 文件应已生成", isolatedFile.exists())
    assertTrue("隔离文件名必须带 test 前缀", isolatedFile.name.startsWith(IsolatedPrefsContext.PREFIX))
    assertFalse("测试内容不得进入真实 prefs 文件", isolatedFile.name == "leave_home_local.xml")
  }

  @Test
  fun corruptPayloadFailsLoudlyInsteadOfSilentlyDroppingData() {
    val store = TaskStore(isolated)
    store.save(fixtureTasks)
    // 模拟外部损坏（升级迁移失败/文件被截断）：必须抛错让上层提示，而不是返回空列表
    isolated.rawPrefs().edit().putString("tasks_v1", "{not-json").commit()
    assertThrows(IllegalStateException::class.java) { store.load() }
  }

  @Test
  fun missingEnabledFieldFallsBackToTrue() {
    isolated.rawPrefs().edit().putString(
      "tasks_v1",
      """[{"id":"fixture-task-c","title":"Fixture C","weekdays":[2],"windows":[{"id":"fixture-window-c1","start":"09:00","end":"10:00"}]}]""",
    ).commit()

    val loaded = TaskStore(isolated).load()
    assertEquals(1, loaded.size)
    assertTrue("缺省 enabled 应为 true", loaded.single().enabled)
    assertEquals(setOf(2), loaded.single().weekdays)
    assertEquals("fixture-window-c1", loaded.single().windows.single().id)
  }

  @Test
  fun saveRejectsDuplicateTaskIds() {
    val duplicated = listOf(fixtureTasks.first(), fixtureTasks.first().copy(title = "Fixture A-dup"))
    assertThrows(IllegalArgumentException::class.java) { TaskStore(isolated).save(duplicated) }
    // 被拒后不应留下半截数据
    assertTrue(TaskStore(isolated).load().isEmpty())
  }

  @Test
  fun saveRejectsInvalidWindow() {
    val invalid = listOf(
      fixtureTasks.first().copy(windows = listOf(TimeWindow(id = "fixture-window-x", start = "22:00", end = "02:00"))),
    )
    assertThrows(IllegalArgumentException::class.java) { TaskStore(isolated).save(invalid) }
    assertTrue(TaskStore(isolated).load().isEmpty())
  }

  @Test
  fun saveRejectsBlankTitleAndEmptyWeekdays() {
    assertThrows(IllegalArgumentException::class.java) {
      TaskStore(isolated).save(listOf(fixtureTasks.first().copy(title = "   ")))
    }
    assertThrows(IllegalArgumentException::class.java) {
      TaskStore(isolated).save(listOf(fixtureTasks.first().copy(weekdays = emptySet())))
    }
    assertTrue(TaskStore(isolated).load().isEmpty())
  }
}
