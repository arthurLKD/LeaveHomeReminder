// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File

/**
 * 仪器测试专用 Context：把 SharedPreferences 重定向到带 `test_iso_` 前缀的独立文件。
 *
 * 目的：
 *  * 测试绝不读写用户真实的 `leave_home_local.xml`（家庭 BSSID / 坐标属于敏感数据）；
 *  * 每个用例开始前清理、结束后删除测试文件，测试之间互不污染，也不留残留。
 *
 * 只覆盖 `getSharedPreferences` 与 `getApplicationContext`，其余能力（包名、dataDir、
 * 系统服务）完全透传真实 Context。
 */
class IsolatedPrefsContext(base: Context) : ContextWrapper(base) {

  private val usedNames = LinkedHashSet<String>()

  override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
    val isolatedName = testPrefsName(name ?: "null")
    usedNames += isolatedName
    return super.getSharedPreferences(isolatedName, mode)
  }

  /**
   * 返回自身而不是真实 Application。
   *
   * 关键：部分 Store（如 `OccurrenceStore`）内部会用 `context.applicationContext` 取
   * SharedPreferences，若这里透传真实 Application，隔离就会被绕过、直接读到用户真实数据。
   */
  override fun getApplicationContext(): Context = this

  /** 绕过重定向，直接拿到隔离文件的 SharedPreferences（用于构造损坏数据/断言原始内容）。 */
  fun rawPrefs(name: String = DEFAULT_STORE): SharedPreferences =
    super.getSharedPreferences(testPrefsName(name), Context.MODE_PRIVATE)

  /** 隔离文件的磁盘路径（shared_prefs 目录下）。 */
  fun prefsFile(name: String = DEFAULT_STORE): File =
    File(File(baseContext.applicationInfo.dataDir, "shared_prefs"), "${testPrefsName(name)}.xml")

  fun usedNames(): List<String> = usedNames.toList()

  /** 清空并删除全部测试 prefs 文件；不触碰真实 prefs。 */
  fun cleanup() {
    val names = (usedNames + testPrefsName(DEFAULT_STORE)).toSet()
    names.filter { it.startsWith(PREFIX) }.forEach { name ->
      runCatching { baseContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit() }
      runCatching { baseContext.deleteSharedPreferences(name) }
      runCatching { File(File(baseContext.applicationInfo.dataDir, "shared_prefs"), "$name.xml").delete() }
    }
    usedNames.clear()
  }

  companion object {
    const val PREFIX = "test_iso_"

    /** 被测 Store 内部使用的 prefs 文件名（见 TaskStore / HomeProfileStore）。 */
    const val DEFAULT_STORE = "leave_home_local"

    fun testPrefsName(name: String): String = PREFIX + name
  }
}

/**
 * 真实 prefs 文件的“元数据指纹”：只取是否存在与字节长度，**不读取内容**。
 * 用于断言测试没有写入用户真实数据。
 */
object RealPrefsGuard {
  private const val REAL_FILE = "leave_home_local.xml"

  fun fingerprint(context: Context): String {
    val file = File(File(context.applicationInfo.dataDir, "shared_prefs"), REAL_FILE)
    return if (!file.exists()) "absent" else "present:${file.length()}"
  }
}
