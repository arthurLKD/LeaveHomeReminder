// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** 单条待办（UI 展示用）。 */
data class ReminderOccurrence(
  val key: TaskOccurrenceKey,
  val title: String,
  val start: LocalTime,
  val end: LocalTime,
  val completed: Boolean,
) {
  fun isWindowValid(now: LocalDateTime): Boolean =
    now.toLocalDate() == key.date && now.toLocalTime() < end
}

/** 本轮快照条目：标题/时间冻结；规则失效则永久剔除，不向旧轮追加新规则。 */
data class RoundItem(
  val key: TaskOccurrenceKey,
  val title: String,
  val start: LocalTime,
  val end: LocalTime,
  val completed: Boolean,
) {
  /** 窗口锁定在开轮当天：跨日 / 过点即失效，不再补发。 */
  fun isWindowValid(now: LocalDateTime): Boolean =
    now.toLocalDate() == key.date && now.toLocalTime() < end
}

data class RoundSnapshot(
  val id: String,
  val openedAtMs: Long,
  val ignored: Boolean,
  val items: List<RoundItem>,
)

/**
 * 待办完成状态 + “当前轮次”存储。
 *
 * 契约：
 * - [activeItems] 只返回**当前轮快照**里仍然有效的条目（含已完成标记）；
 *   没触发过就没有条目，因此新建/编辑任务不可能补发到当前轮；
 * - [complete] 要求：属于当前轮 + 任务仍存在且启用 + 同一窗口且规则未变 + 窗口在当天仍有效；
 * - 完成不可撤销，跨日自然失效（key 里带日期）；
 * - 所有读改写共用 companion 的全局锁（跨实例安全），写入用 commit() 并核验结果。
 */
class OccurrenceStore(context: Context) {
  private val appContext: Context = context.applicationContext ?: context
  private val prefs = appContext.getSharedPreferences("leave_home_local", Context.MODE_PRIVATE)

  // ---- 读 ----

  /** 当前轮中仍然有效的条目（含已完成）。没有轮次 => 空列表。 */
  fun activeItems(tasks: List<ReminderTask>, now: LocalDateTime = LocalDateTime.now()): List<ReminderOccurrence> {
    return synchronized(LOCK) {
      if (!reconcileCurrent(tasks)) return emptyList()
      val round = currentRoundLocked() ?: return emptyList()
      val completed = completedKeysLocked()
      round.items.mapNotNull { item ->
        if (!item.isWindowValid(now)) return@mapNotNull null
        if (!windowStillValid(tasks, item) || !windowRuleUnchanged(tasks, item)) return@mapNotNull null
        ReminderOccurrence(
          key = item.key,
          title = item.title,
          start = item.start,
          end = item.end,
          completed = item.completed || completed.contains(keyToString(item.key)),
        )
      }
    }
  }

  /** 与 [activeItems] 相同（保留旧名，UI 可显示勾选态）。 */
  fun items(tasks: List<ReminderTask>, now: LocalDateTime = LocalDateTime.now()): List<ReminderOccurrence> =
    activeItems(tasks, now)

  /**
   * 当前轮快照的原始条目（不过滤窗口过期），仅用于 UI 显示“本轮已结束”的收尾状态。
   * 不要用它判断能否完成 —— 完成请走 [complete]。
   */
  fun snapshotItems(): List<RoundItem> = currentRound()?.items.orEmpty()

  /**
   * 开新轮前取候选（唯一会“看全部任务”的入口）。
   * 只用于开轮，不会返回给 UI 作为可完成清单。
   */
  fun eligibleItems(tasks: List<ReminderTask>, now: LocalDateTime): List<ReminderOccurrence> {
    val completed = synchronized(LOCK) { completedKeysLocked() }
    val eligible = TaskRules.eligibleOccurrences(tasks, now.toLocalTime(), now.toLocalDate())
    val byId = tasks.associateBy { it.id }
    return eligible.mapNotNull { key ->
      if (completed.contains(keyToString(key))) return@mapNotNull null
      val task = byId[key.taskId] ?: return@mapNotNull null
      val window = task.windows.firstOrNull { it.id == key.windowId } ?: return@mapNotNull null
      val start = TaskRules.parseTime(window.start) ?: return@mapNotNull null
      val end = TaskRules.parseTime(window.end) ?: return@mapNotNull null
      ReminderOccurrence(key, task.title, start, end, false)
    }
  }

  fun isCompleted(key: TaskOccurrenceKey): Boolean = synchronized(LOCK) {
    completedKeysLocked().contains(keyToString(key))
  }

  /** 当前打开的轮次 id；无轮次返回 null。 */
  fun currentRoundToken(): String? = synchronized(LOCK) { currentRoundLocked()?.id }

  fun currentRound(): RoundSnapshot? = synchronized(LOCK) { currentRoundLocked() }

  fun isRoundIgnored(): Boolean = synchronized(LOCK) { currentRoundLocked()?.ignored == true }

  fun roundItem(key: TaskOccurrenceKey): RoundItem? =
    currentRound()?.items?.firstOrNull { it.key == key }

  // ---- 轮次 ----

  /**
   * 开轮：冻结本轮 keys（含标题与窗口时间）。同 id 幂等；不同 id 会覆盖旧轮
   * （调用方负责先 closeRound，避免跨轮误用）。
   */
  fun openRound(keys: List<TaskOccurrenceKey>, roundId: String, now: LocalDateTime = LocalDateTime.now()): Boolean {
    return synchronized(LOCK) {
      if (roundId.isBlank()) return false
      // 同 token 只承认已持久化快照，绝不把新任务追加进旧轮或重置 ignored。
      if (currentRoundLocked()?.id == roundId) return true
      val tasks = loadTasksOrNull() ?: return false
      val eligible = eligibleItems(tasks, now).map { it.key }.toSet()
      val accepted = keys.distinct().filter { it in eligible }
      if (accepted.isEmpty()) return false
      val byId = tasks.associateBy { it.id }
      val array = JSONArray()
      accepted.forEach { key ->
        val task = byId.getValue(key.taskId)
        val window = task.windows.first { it.id == key.windowId }
        array.put(
          JSONObject()
            .put("taskId", key.taskId)
            .put("windowId", key.windowId)
            .put("date", key.date.toString())
            .put("title", task.title)
            .put("start", window.start)
            .put("end", window.end),
        )
      }
      val json = JSONObject()
        .put("id", roundId)
        .put("openedAtMs", System.currentTimeMillis())
        .put("ignored", false)
        .put("items", array)
      prefs.edit().putString(KEY_ROUND, json.toString()).commit()
    }
  }

  /** 忽略本轮：只影响当前轮，后续轮次照常。返回是否写入成功。 */
  fun ignoreRound(): Boolean {
    return synchronized(LOCK) {
      val round = readRoundLocked() ?: return false
      if (round.optBoolean("ignored", false)) return true
      round.put("ignored", true)
      prefs.edit().putString(KEY_ROUND, round.toString()).commit()
    }
  }

  /** 关闭本轮（回家 / 手动停止）：保留完成记录，清空轮次。 */
  fun closeRound(): Boolean = synchronized(LOCK) {
    prefs.edit().remove(KEY_ROUND).commit()
  }

  // ---- 完成 ----

  /**
   * 完成某条待办。仅在以下条件全部满足时成功：
   * - 属于当前轮快照；
   * - 任务仍存在且 enabled；
   * - 窗口仍存在、规则（start/end）与本轮快照一致；
   * - 窗口在当天仍有效；
   * - 尚未完成（已完成直接返回 true，不可撤销）。
   * commit 失败返回 false，调用方不得据此发声。
   */
  fun complete(key: TaskOccurrenceKey, now: LocalDateTime): Boolean {
    return synchronized(LOCK) {
      // 必须重新确认任务与本轮窗口；已完成也不能绕过失效校验。
      val tasks = loadTasksOrNull() ?: return false
      if (!reconcileCurrent(tasks)) return false
      val round = currentRoundLocked() ?: return false
      val item = round.items.firstOrNull { it.key == key } ?: return false
      if (!item.isWindowValid(now)) return false
      if (!windowStillValid(tasks, item) || !windowRuleUnchanged(tasks, item)) return false
      if (item.completed || isCompletedLocked(key)) return true
      val set = completedKeysLocked().toMutableSet()
      set.add(keyToString(key))
      pruneCompletedLocked(set)
      prefs.edit().putStringSet(KEY_COMPLETED, set).commit()
    }
  }

  /** 本轮全部完成（“都做完了”入口）。不会触发任何通知。 */
  fun completeRound(now: LocalDateTime): Boolean {
    return synchronized(LOCK) {
      val tasks = loadTasksOrNull() ?: return false
      if (!reconcileCurrent(tasks)) return false
      val round = currentRoundLocked() ?: return false
      val valid = round.items.filter { item ->
        item.isWindowValid(now) && windowStillValid(tasks, item) && windowRuleUnchanged(tasks, item)
      }
      if (valid.isEmpty()) return false
      val set = completedKeysLocked().toMutableSet()
      valid.forEach { item -> set.add(keyToString(item.key)) }
      pruneCompletedLocked(set)
      prefs.edit().putStringSet(KEY_COMPLETED, set).commit()
    }
  }

  /**
   * 本轮仍值得提醒的条目：未完成、窗口当天有效、任务仍启用且窗口规则未改。
   * 用于决定是否重发/静默清除通知。
   */
  fun remaining(now: LocalDateTime = LocalDateTime.now()): List<RoundItem> {
    return synchronized(LOCK) {
      val tasks = loadTasksOrNull() ?: return emptyList()
      if (!reconcileCurrent(tasks)) return emptyList()
      val round = currentRoundLocked() ?: return emptyList()
      val completed = completedKeysLocked()
      round.items.filter { item ->
        !item.completed &&
          !completed.contains(keyToString(item.key)) &&
          item.isWindowValid(now) &&
          windowStillValid(tasks, item) &&
          windowRuleUnchanged(tasks, item)
      }
    }
  }

  /**
   * 同步当前任务规则：永久剔除本轮已失效条目，保留轮次 token / ignored 与完成记录。
   * 保存任务编辑、删除、停用后应立刻调用；重新启用只可在下一轮加入。
   * 返回 false 表示持久化失败，调用方不得继续发声。
   */
  fun reconcileCurrent(tasks: List<ReminderTask>): Boolean = synchronized(LOCK) {
    val round = currentRoundLocked() ?: return true
    val retained = round.items.filter { windowStillValid(tasks, it) && windowRuleUnchanged(tasks, it) }
    if (retained.size == round.items.size) return true
    val json = readRoundLocked() ?: return false
    val retainedKeys = retained.map { it.key }.toSet()
    val source = json.getJSONArray("items")
    val items = JSONArray()
    round.items.forEachIndexed { index, item ->
      if (item.key in retainedKeys) items.put(source.getJSONObject(index))
    }
    json.put("items", items)
    prefs.edit().putString(KEY_ROUND, json.toString()).commit()
  }

  // ---- 内部 ----

  /** 任务数据不可信时失败关闭，不再返回可提醒/可完成条目。 */
  private fun windowStillValid(tasks: List<ReminderTask>, item: RoundItem): Boolean {
    val task = tasks.firstOrNull { it.id == item.key.taskId } ?: return false
    if (!task.enabled || !TaskRules.isValidTask(task)) return false
    return task.windows.any { it.id == item.key.windowId && TaskRules.isValidWindow(it) }
  }

  /**
   * 完成所要求的更严格条件：窗口 start/end 必须与本轮快照一致
   * （用户改过时间 => 本轮不再接受完成，下一轮按新规则）。
   */
  private fun windowRuleUnchanged(tasks: List<ReminderTask>, item: RoundItem): Boolean {
    val task = tasks.firstOrNull { it.id == item.key.taskId } ?: return false
    val window = task.windows.firstOrNull { it.id == item.key.windowId } ?: return false
    val start = TaskRules.parseTime(window.start) ?: return false
    val end = TaskRules.parseTime(window.end) ?: return false
    return item.key.date.dayOfWeek.value in task.weekdays &&
      start == item.start && end == item.end && end > start
  }

  /** 读不到任务数据时返回 null（调用方据此避免误判）。 */
  private fun loadTasksOrNull(): List<ReminderTask>? =
    runCatching { TaskStore(appContext).load().takeIf(TaskRules::isValidTasks) }.getOrNull()

  private fun completedKeysLocked(): Set<String> = prefs.getStringSet(KEY_COMPLETED, emptySet()).orEmpty()

  private fun isCompletedLocked(key: TaskOccurrenceKey): Boolean = completedKeysLocked().contains(keyToString(key))

  private fun readRoundLocked(): JSONObject? = runCatching {
    prefs.getString(KEY_ROUND, null)?.let(::JSONObject)
  }.getOrNull()

  private fun currentRoundLocked(): RoundSnapshot? = readRoundLocked()?.let(::parseRound)

  private fun parseRound(json: JSONObject): RoundSnapshot? = runCatching {
    val id = json.getString("id").also { require(it.isNotBlank()) }
    val array = json.getJSONArray("items")
    val items = buildList {
      for (i in 0 until array.length()) {
        val item = array.getJSONObject(i)
        val key = TaskOccurrenceKey(
          item.getString("taskId").also { require(it.isNotBlank()) },
          item.getString("windowId").also { require(it.isNotBlank()) },
          LocalDate.parse(item.getString("date")),
        )
        val start = requireNotNull(TaskRules.parseTime(item.getString("start")))
        val end = requireNotNull(TaskRules.parseTime(item.getString("end")))
        require(end > start)
        add(
          RoundItem(
            key = key,
            title = item.getString("title").also { require(it.isNotBlank()) },
            start = start,
            end = end,
            completed = item.optBoolean("completed", false),
          ),
        )
      }
    }
    require(items.map { it.key }.distinct().size == items.size)
    RoundSnapshot(
      id = id,
      openedAtMs = json.optLong("openedAtMs", 0L),
      ignored = json.optBoolean("ignored", false),
      items = items,
    )
  }.getOrNull()

  /** 只保留最近 3 天的完成记录，避免无限增长。 */
  private fun pruneCompletedLocked(set: MutableSet<String>) {
    val cutoff = LocalDate.now().minusDays(3)
    set.removeAll { raw ->
      val date = raw.substringAfterLast('|', "")
      runCatching { LocalDate.parse(date) }.getOrNull()?.isBefore(cutoff) ?: true
    }
  }

  companion object {
    private const val KEY_ROUND = "round_v1"
    private const val KEY_COMPLETED = "completed_v1"

    /** 跨实例全局锁：服务、UI、广播可能各自 new 一个 store。 */
    private val LOCK = Any()

    private fun keyToString(key: TaskOccurrenceKey): String = "${key.taskId}|${key.windowId}|${key.date}"

    fun create(context: Context): OccurrenceStore = OccurrenceStore(context)
  }
}
