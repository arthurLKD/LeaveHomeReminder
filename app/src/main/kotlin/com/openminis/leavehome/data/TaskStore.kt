// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Local-only private preferences store. Backup is disabled at app level. */
class TaskStore(context: Context) {
  private val prefs = context.getSharedPreferences("leave_home_local", Context.MODE_PRIVATE)

  fun load(): List<ReminderTask> {
    val raw = prefs.getString(KEY_TASKS, null) ?: return emptyList()
    return runCatching {
      val array = JSONArray(raw)
      buildList {
        for (i in 0 until array.length()) {
          val item = array.getJSONObject(i)
          val days = item.getJSONArray("weekdays").let { a ->
            buildSet { for (j in 0 until a.length()) add(a.getInt(j)) }
          }
          val windows = item.getJSONArray("windows").let { a ->
            buildList { for (j in 0 until a.length()) {
              val w = a.getJSONObject(j)
              add(TimeWindow(w.getString("id"), w.getString("start"), w.getString("end")))
            } }
          }
          add(ReminderTask(item.getString("id"), item.getString("title"), days, windows, item.optBoolean("enabled", true)))
        }
      }
    }.getOrElse { throw IllegalStateException("事项数据无法读取，请勿清除数据或覆盖保存。") }
  }

  fun save(tasks: List<ReminderTask>) {
    val array = JSONArray()
    require(tasks.map { it.id }.distinct().size == tasks.size) { "事项标识重复，未保存。" }
    tasks.forEach { task ->
      require(task.id.isNotBlank() && task.title.isNotBlank() && task.title.length <= 80) { "事项名称无效。" }
      require(task.weekdays.isNotEmpty() && task.weekdays.all { it in 1..7 }) { "请选择有效的适用星期。" }
      require(task.windows.isNotEmpty() && task.windows.all(TaskRules::isValidWindow) &&
        task.windows.all { it.id.isNotBlank() } && task.windows.map { it.id }.distinct().size == task.windows.size) { "事项时间窗口无效。" }
      val days = JSONArray().also { a -> task.weekdays.sorted().forEach(a::put) }
      val windows = JSONArray().also { a -> task.windows.forEach { w ->
        a.put(JSONObject().put("id", w.id).put("start", w.start).put("end", w.end))
      } }
      array.put(JSONObject().put("id", task.id).put("title", task.title).put("weekdays", days).put("windows", windows).put("enabled", task.enabled))
    }
    check(prefs.edit().putString(KEY_TASKS, array.toString()).commit()) { "事项未能保存，请重试。" }
  }

  companion object { private const val KEY_TASKS = "tasks_v1" }
}
