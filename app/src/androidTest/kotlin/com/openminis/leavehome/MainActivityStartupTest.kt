// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import com.openminis.leavehome.data.MonitoringAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 冷启动冒烟测试：只验证 `com.openminis.leavehome.MainActivity` 能被系统拉起，
 * 且内容视图里确实挂载了 ComposeView（Compose 主题/导航装配成功）。
 *
 * 明确不做的事：
 *  * 不发真实通知（只断言“监测未就绪时”通知栏没有提醒渠道的通知）；
 *  * 不申请/不授予任何权限（沿用测试进程当前授权状态）；
 *  * 不主动启动监测服务、不注册地理围栏；
 *  * 不调用任何 Location API，也不读取用户真实事项/家庭档案内容
 *    （只比对 prefs 文件的存在性与字节长度）。
 *
 * 这里刻意不用 Compose 测试规则：首页有 3 秒轮询刷新，Compose 的 idle 判定可能被
 * 持续重组拖住。ActivityScenario + 直接遍历 decorView 更稳定，也不依赖语义树。
 *
 * 前提说明：若该设备上用户已录入家庭档案并已授权定位，首页的 `reconcile` 可能真的
 * 拉起前台服务并写轮次数据。此时“启动无副作用”不成立，因此相关断言只在
 * **监测明显未就绪**（没有真实数据文件，或没有精确位置权限）时执行。
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class MainActivityStartupTest {

  @Test
  fun mainActivityStartsAndHostsComposeContent() {
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      scenario.onActivity { activity ->
        assertEquals(
          "启动的必须是 com.openminis.leavehome 包内的 MainActivity",
          "com.openminis.leavehome.MainActivity",
          activity.componentName.className,
        )
        assertEquals("com.openminis.leavehome", activity.packageName)
        assertNotNull("启动后应有内容视图", activity.window.decorView)
      }

      // 等首帧组合完成（最多 5 秒），每轮都在真实 View 树上重新查找 ComposeView
      var composeView: ComposeView? = null
      val deadline = System.currentTimeMillis() + 5_000
      while (System.currentTimeMillis() < deadline) {
        scenario.onActivity { composeView = findComposeView(it.window.decorView) }
        if ((composeView?.childCount ?: 0) > 0) break
        Thread.sleep(100)
      }

      assertNotNull("内容视图应包含 ComposeView（Compose 已挂载）", composeView)
      assertTrue("ComposeView 必须已有子节点（内容已组合）", (composeView?.childCount ?: 0) > 0)
    }
  }

  @Test
  fun startupDoesNotPostReminderNotificationWhenMonitoringNotReady() {
    val context: Context = ApplicationProvider.getApplicationContext()
    val manager = context.getSystemService(NotificationManager::class.java)
    val ready = likelyMonitoringReady(context)

    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      scenario.onActivity { assertEquals("com.openminis.leavehome", it.packageName) }
      if (ready) return@use

      val ours = manager?.activeNotifications.orEmpty().filter { it.packageName == context.packageName }
      val reminders = if (Build.VERSION.SDK_INT >= 26) {
        ours.filter { it.notification.channelId == MonitoringAccess.CHANNEL_REMINDER }
      } else {
        // API 24/25 没有渠道概念；未就绪时本就不该有任何本应用通知
        ours
      }
      assertEquals("监测未就绪时，启动首页不得发出提醒通知", 0, reminders.size)
    }
  }

  /**
   * 启动不得写入用户真实家庭数据文件 `leave_home_local.xml`。
   * 只比对“是否存在 + 字节长度”，从不读取内容。
   */
  @Test
  fun startupLeavesHomeDataFileUntouchedWhenMonitoringNotReady() {
    val context: Context = ApplicationProvider.getApplicationContext()
    val ready = likelyMonitoringReady(context)
    val before = RealPrefsGuard.fingerprint(context)

    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      scenario.onActivity { assertNotNull(it.window.decorView) }
      if (!ready) {
        assertEquals("监测未就绪时，启动不得改动家庭数据文件", before, RealPrefsGuard.fingerprint(context))
      }
    }

    if (!ready) {
      assertEquals("退出后家庭数据文件指纹必须与启动前一致", before, RealPrefsGuard.fingerprint(context))
    }
  }

  /**
   * 保守的“可能已就绪”判定：只看真实数据文件是否存在 + 是否已有精确位置权限。
   * 不读取 prefs 内容，也不探测系统状态，宁可多跳过断言也不误报。
   */
  private fun likelyMonitoringReady(context: Context): Boolean {
    val hasData = RealPrefsGuard.fingerprint(context) != "absent"
    val hasFine = ContextCompat.checkSelfPermission(
      context,
      Manifest.permission.ACCESS_FINE_LOCATION,
    ) == PackageManager.PERMISSION_GRANTED
    return hasData && hasFine
  }

  private fun findComposeView(root: View): ComposeView? {
    if (root is ComposeView) return root
    if (root is ViewGroup) {
      for (i in 0 until root.childCount) {
        findComposeView(root.getChildAt(i))?.let { return it }
      }
    }
    return null
  }
}
