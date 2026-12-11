// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import android.net.wifi.WifiManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Wi-Fi 快照的纯函数契约测试（无网络、无定位、无真实 BSSID）。
 *
 * 只覆盖可以在设备上离线断言的逻辑：
 *  * [WifiSnapshot.normalize] 的空值/脱敏/合法格式；
 *  * [WifiSnapshot.radioStateOf] 的 DISABLING/DISABLED -> OFF，ENABLING/UNKNOWN -> UNKNOWN，
 *    ENABLED -> ON（UNKNOWN 不得被折叠成 OFF）。
 *
 * 不使用 Mockito / 伪造 ConnectivityManager：回调线程与网络状态的集成行为依赖真实系统服务，
 * 在 instrumented 环境里强行 mock 只会变成脆弱的假测试。
 */
@RunWith(AndroidJUnit4::class)
class WifiSnapshotContractInstrumentedTest {

  // ---------------------------------------------------------------- normalize

  @Test
  fun normalizeRejectsEmptyAndNull() {
    assertNull(WifiSnapshot.normalize(null))
    assertNull(WifiSnapshot.normalize(""))
    assertNull(WifiSnapshot.normalize("   "))
  }

  @Test
  fun normalizeRejectsRedactedAndSentinelValues() {
    assertNull(WifiSnapshot.normalize(WifiSnapshot.UNKNOWN_BSSID))
    assertNull(WifiSnapshot.normalize("02:00:00:00:00:00"))
    assertNull(WifiSnapshot.normalize("00:00:00:00:00:00"))
    assertNull(WifiSnapshot.normalize("FF:FF:FF:FF:FF:FF"))
  }

  @Test
  fun normalizeRejectsMalformedValues() {
    assertNull(WifiSnapshot.normalize("not-a-bssid"))
    assertNull(WifiSnapshot.normalize("aa:bb:cc:dd:ee"))
    assertNull(WifiSnapshot.normalize("aa:bb:cc:dd:ee:ff:00"))
    assertNull(WifiSnapshot.normalize("zz:bb:cc:dd:ee:ff"))
  }

  @Test
  fun normalizeAcceptsAndLowercasesSyntheticBssid() {
    // 明显虚构的测试序列，不涉及任何真实接入点。
    assertEquals("aa:bb:cc:dd:ee:01", WifiSnapshot.normalize("AA:BB:CC:DD:EE:01"))
    assertEquals("aa:bb:cc:dd:ee:01", WifiSnapshot.normalize("  aa:bb:cc:dd:ee:01  "))
  }

  // ---------------------------------------------------------------- radioStateOf

  @Test
  fun radioStateDisablingAndDisabledAreOff() {
    assertEquals(RadioState.OFF, WifiSnapshot.radioStateOf(WifiManager.WIFI_STATE_DISABLING))
    assertEquals(RadioState.OFF, WifiSnapshot.radioStateOf(WifiManager.WIFI_STATE_DISABLED))
  }

  @Test
  fun radioStateEnabledIsOn() {
    assertEquals(RadioState.ON, WifiSnapshot.radioStateOf(WifiManager.WIFI_STATE_ENABLED))
  }

  @Test
  fun radioStateEnablingAndUnknownStayUnknownNotOff() {
    assertEquals(RadioState.UNKNOWN, WifiSnapshot.radioStateOf(WifiManager.WIFI_STATE_ENABLING))
    assertEquals(RadioState.UNKNOWN, WifiSnapshot.radioStateOf(WifiManager.WIFI_STATE_UNKNOWN))
    assertEquals(RadioState.UNKNOWN, WifiSnapshot.radioStateOf(null))
    assertEquals(RadioState.UNKNOWN, WifiSnapshot.radioStateOf(-1))
  }
}
