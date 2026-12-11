// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.leavehome.IsolatedPrefsContext
import com.openminis.leavehome.RealPrefsGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * HomeProfileStore 本机往返测试（真实 SharedPreferences 实现，跑在设备上）。
 *
 * 虚构家庭记录：BSSID 使用明显虚构的 aa:bb:… 序列，坐标为不指向真实地点的测试值。
 * 断言重点是“仅本机私有文件往返”，不做任何定位调用，也不读写用户真实家庭数据。
 *
 * 断言对齐当前实现（并行核心代理版）：
 *  * `save()` 返回“档案是否发生变化”（UI 据此触发 reconcile）；
 *  * 读取时半径会被夹取到 50..1000 米，缺省 150。
 */
@RunWith(AndroidJUnit4::class)
class HomeProfileStoreInstrumentedTest {

  private lateinit var isolated: IsolatedPrefsContext
  private var realPrefsBefore = ""

  private val fixtureProfile = HomeProfile(
    bssid = "aa:bb:cc:dd:ee:01",
    latitude = 12.345678,
    longitude = -98.765432,
    radiusMeters = 150f,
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
    isolated.cleanup()
    val base = InstrumentationRegistry.getInstrumentation().targetContext
    assertEquals("测试不得改动真实 prefs 文件", realPrefsBefore, RealPrefsGuard.fingerprint(base))
    assertFalse(
      "隔离 prefs 文件应已删除",
      isolated.prefsFile(IsolatedPrefsContext.DEFAULT_STORE).exists(),
    )
  }

  @Test
  fun noProfileMeansNull() {
    assertNull(HomeProfileStore(isolated).load())
  }

  @Test
  fun saveThenLoadRoundTripsProfile() {
    HomeProfileStore(isolated).save(fixtureProfile)

    val loaded = HomeProfileStore(isolated).load()
    assertNotNull("保存后应能读回家庭档案", loaded)
    assertEquals(fixtureProfile, loaded)
    assertEquals("aa:bb:cc:dd:ee:01", loaded?.bssid)
    assertEquals(150.0, (loaded?.radiusMeters ?: 0f).toDouble(), 0.001)
  }

  @Test
  fun firstSaveReportsChangedAndIdenticalSaveReportsUnchanged() {
    val store = HomeProfileStore(isolated)
    assertTrue("首次保存应报告档案发生变化", store.save(fixtureProfile))
    assertFalse("内容相同的再次保存应报告未变化", store.save(fixtureProfile))
    assertTrue("半径变化应报告发生变化", store.save(fixtureProfile.copy(radiusMeters = 200f)))
  }

  @Test
  fun bssidIsNormalizedToLowerCase() {
    HomeProfileStore(isolated).save(fixtureProfile.copy(bssid = "AA:BB:CC:DD:EE:02"))
    assertEquals("aa:bb:cc:dd:ee:02", HomeProfileStore(isolated).load()?.bssid)
  }

  @Test
  fun defaultRadiusSurvivesWhenNotStored() {
    isolated.rawPrefs().edit().putString(
      "home_profile_v1",
      """{"bssid":"aa:bb:cc:dd:ee:03","latitude":1.5,"longitude":2.5}""",
    ).commit()

    val loaded = HomeProfileStore(isolated).load()
    assertEquals(150.0, (loaded?.radiusMeters ?: 0f).toDouble(), 0.001)
  }

  @Test
  fun outOfRangeRadiusIsClamped() {
    isolated.rawPrefs().edit().putString(
      "home_profile_v1",
      """{"bssid":"aa:bb:cc:dd:ee:04","latitude":1.5,"longitude":2.5,"radiusMeters":5}""",
    ).commit()
    assertEquals(50.0, (HomeProfileStore(isolated).load()?.radiusMeters ?: 0f).toDouble(), 0.001)

    isolated.rawPrefs().edit().putString(
      "home_profile_v1",
      """{"bssid":"aa:bb:cc:dd:ee:05","latitude":1.5,"longitude":2.5,"radiusMeters":99999}""",
    ).commit()
    assertEquals(1000.0, (HomeProfileStore(isolated).load()?.radiusMeters ?: 0f).toDouble(), 0.001)
  }

  @Test
  fun clearRemovesProfile() {
    val store = HomeProfileStore(isolated)
    store.save(fixtureProfile)
    store.clear()
    assertNull(HomeProfileStore(isolated).load())
  }

  @Test
  fun corruptPayloadReturnsNullInsteadOfThrowing() {
    isolated.rawPrefs().edit().putString("home_profile_v1", "not-a-json-object").commit()
    assertNull(HomeProfileStore(isolated).load())
  }

  @Test
  fun profileNeverLandsInRealPrefsFile() {
    HomeProfileStore(isolated).save(fixtureProfile)
    val isolatedFile = isolated.prefsFile()
    assertTrue("隔离 prefs 文件应已生成", isolatedFile.exists())
    assertTrue(isolatedFile.name.startsWith(IsolatedPrefsContext.PREFIX))
    assertEquals(
      "测试不得改动真实 prefs 文件",
      realPrefsBefore,
      RealPrefsGuard.fingerprint(InstrumentationRegistry.getInstrumentation().targetContext),
    )
  }
}
