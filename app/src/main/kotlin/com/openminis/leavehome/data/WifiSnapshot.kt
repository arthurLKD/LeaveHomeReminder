// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Wi-Fi NetworkCallback 的回调载体（便于用同一个实现覆盖 API 31 前后的两种构造器）。
 *
 * 注意：回调默认在 ConnectivityThread（Binder 线程）上执行，实现方**不得**在这里直接改集合或
 * 回调 UI，必须 post 到主线程（见 [WifiMonitor] / [WifiSnapshot.captureCurrent]）。
 */
internal interface WifiCallbackHandler {
  fun onWifiAvailable(network: Network)
  fun onWifiCapabilities(network: Network, caps: NetworkCapabilities)
  fun onWifiLost(network: Network)
  fun onWifiUnavailable()
}

/**
 * 构造带“位置信息”能力的 Wi-Fi NetworkCallback。
 *
 * API 31+ 只有通过 `NetworkCallback(FLAG_INCLUDE_LOCATION_INFO)` 这个**带 flags 的构造器**
 * 注册，`transportInfo` 里的 BSSID 才不会被脱敏成 02:00:00:00:00:00。
 * （`NetworkRequest.Builder.setIncludeLocationInfo()` 并不存在，别再用它。）
 * API < 31 必须走无参构造器：带 flags 的构造器是 API 31 新增的，minSdk 24 上直接调用会 NoSuchMethodError。
 */
internal fun newWifiNetworkCallback(handler: WifiCallbackHandler): ConnectivityManager.NetworkCallback =
  if (Build.VERSION.SDK_INT >= 31) {
    object : ConnectivityManager.NetworkCallback(
      ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO,
    ) {
      override fun onAvailable(network: Network) = handler.onWifiAvailable(network)
      override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
        handler.onWifiCapabilities(network, caps)
      override fun onLost(network: Network) = handler.onWifiLost(network)
      override fun onUnavailable() = handler.onWifiUnavailable()
    }
  } else {
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) = handler.onWifiAvailable(network)
      override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
        handler.onWifiCapabilities(network, caps)
      override fun onLost(network: Network) = handler.onWifiLost(network)
      override fun onUnavailable() = handler.onWifiUnavailable()
    }
  }

/**
 * Wi-Fi 快照工具。
 *
 * 限制与约定：
 * - Android 12 (API 31) 起 `getNetworkCapabilities()` 的 transportInfo 会被脱敏，
 *   只有带 FLAG_INCLUDE_LOCATION_INFO 的 NetworkCallback 能拿到真实 BSSID；
 *   脱敏结果一律返回 null / UNKNOWN，绝不拿假 BSSID 判断“不在家”；
 * - 任何注册 / 读取异常都返回 UNKNOWN，不能退化成“空网络 = 离家”；
 * - 首次录制请用 [captureCurrent]（异步、一次性、8 秒超时，回调在主线程）。
 */
object WifiSnapshot {
  const val UNKNOWN_BSSID = "02:00:00:00:00:00"
  const val CAPTURE_TIMEOUT_MS = 8_000L

  private val BSSID_PATTERN = Regex("^([0-9a-f]{2}:){5}[0-9a-f]{2}$")

  fun hasFinePermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

  /** 用户开关的布尔视图；DISABLING/ENABLING 期间语义模糊，判定请用 [radioState]。 */
  fun isRadioOn(context: Context): Boolean? {
    val wifi = context.getSystemService(WifiManager::class.java) ?: return null
    return runCatching { wifi.isWifiEnabled }.getOrNull()
  }

  /**
   * 当前 Wi-Fi 射频状态。
   *
   * `WifiManager.wifiState` 直接给出 DISABLING / DISABLED / ENABLING / ENABLED / UNKNOWN，
   * 比 `isWifiEnabled`（布尔、中间态含糊）更准确；读不到才退回 isWifiEnabled。
   * 注意：**UNKNOWN 不是 OFF**，调用方不得把 UNKNOWN 当成“已关 Wi-Fi”。
   */
  fun radioState(context: Context): RadioState {
    val wifi = context.getSystemService(WifiManager::class.java)
    val raw = wifi?.let { runCatching { it.wifiState }.getOrNull() }
    if (raw != null) return radioStateOf(raw)
    return when (isRadioOn(context)) {
      true -> RadioState.ON
      false -> RadioState.OFF
      null -> RadioState.UNKNOWN
    }
  }

  /**
   * 纯映射，便于测试：只做状态归类，不碰系统服务。
   * DISABLING/DISABLED -> OFF；ENABLED -> ON；ENABLING/UNKNOWN/未知 -> UNKNOWN。
   */
  fun radioStateOf(wifiState: Int?): RadioState = when (wifiState) {
    WifiManager.WIFI_STATE_DISABLING, WifiManager.WIFI_STATE_DISABLED -> RadioState.OFF
    WifiManager.WIFI_STATE_ENABLED -> RadioState.ON
    else -> RadioState.UNKNOWN
  }

  /** 只保留合法的真实 BSSID：空、脱敏（02:00../00:00../ff:ff..）、格式错误一律 null。 */
  fun normalize(bssid: String?): String? {
    val value = bssid?.trim()?.lowercase() ?: return null
    if (value.isEmpty()) return null
    if (value == UNKNOWN_BSSID || value == "00:00:00:00:00:00" || value == "ff:ff:ff:ff:ff:ff") return null
    if (!BSSID_PATTERN.matches(value)) return null
    return value
  }

  /**
   * 从一次 capabilities 里取真实 BSSID；取不到（缺失 / 脱敏 / 非 Wi-Fi）返回 null。
   *
   * `NetworkCapabilities.transportInfo` 属性是 API 29 才有的：必须 Build guard，
   * API < 29 直接走 legacy `WifiManager.connectionInfo` 兜底。
   */
  @SuppressLint("MissingPermission")
  fun bssidOf(caps: NetworkCapabilities?, context: Context): String? =
    bssidFromCaps(caps) ?: legacyBssid(context)

  /**
   * 只从 capabilities 取 BSSID（不做 legacy 兜底），用于“逐网络”判定，
   * 避免把 connectionInfo 里当前连接的 BSSID 错记到另一个 Network 上。
   */
  fun bssidFromCaps(caps: NetworkCapabilities?): String? {
    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
    if (Build.VERSION.SDK_INT < 29) return null
    val info = runCatching { caps.transportInfo as? WifiInfo }.getOrNull()
    return normalize(info?.bssid)
  }

  /** 当前 Wi-Fi BSSID（会被脱敏时返回 null）。UI 前台展示用，后台判定请用 WifiMonitor。 */
  @SuppressLint("MissingPermission")
  fun activeBssid(context: Context): String? {
    if (!hasFinePermission(context)) return null
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return legacyBssid(context)
    val network = runCatching { connectivity.activeNetwork }.getOrNull()
    val info = network?.let { wifiInfoOf(connectivity, it) }
    return normalize(info?.bssid) ?: legacyBssid(context)
  }

  /**
   * 遍历所有网络找 Wi-Fi 身份，不依赖 activeNetwork（家里 Wi-Fi 没外网、或被 VPN 顶成默认网络时仍有效）。
   * 同步读取在 API 31+ 可能全部脱敏，此时返回 legacy 兜底（API<31 才有值）。
   */
  @SuppressLint("MissingPermission")
  fun currentWifiBssid(context: Context): String? {
    if (!hasFinePermission(context)) return legacyBssid(context)
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return legacyBssid(context)
    val all = runCatching { connectivity.allNetworks?.toList() }.getOrNull()
    if (all != null) {
      for (network in all) {
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: continue
        bssidFromCaps(caps)?.let { return it }
      }
    }
    return activeBssid(context) ?: legacyBssid(context)
  }

  internal fun wifiInfoOf(connectivity: ConnectivityManager, network: Network): WifiInfo? {
    val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return null
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
    if (Build.VERSION.SDK_INT < 29) return null
    return runCatching { caps.transportInfo as? WifiInfo }.getOrNull()
  }

  /**
   * legacy 兜底：`WifiManager.connectionInfo` 的 BSSID。
   * API 31+ 该字段同样会被脱敏，所以只在 API < 31 使用；抛异常返回 null（不当作“空网络”）。
   */
  @Suppress("DEPRECATION")
  fun legacyBssid(context: Context): String? {
    if (Build.VERSION.SDK_INT >= 31) return null
    val wifi = context.getSystemService(WifiManager::class.java) ?: return null
    return runCatching { normalize(wifi.connectionInfo?.bssid) }.getOrNull()
  }

  /**
   * 一次性抓取当前 Wi-Fi BSSID（首次录制家庭网络用）。
   *
   * 不限于 activeNetwork：家庭 Wi-Fi 可能没有外网，也可能被 VPN 顶掉默认网络。
   * NetworkCallback 跑在 ConnectivityThread，所以所有状态改动、`finish`、以及最终 callback 都
   * post 到主线程；注册/注销/超时由同一个 main Handler 串行化，保证 8 秒内完成且不漏 unregister。
   */
  @SuppressLint("MissingPermission")
  fun captureCurrent(context: Context, callback: (String?) -> Unit) {
    val appContext = context.applicationContext
    val main = Handler(Looper.getMainLooper())
    if (!hasFinePermission(appContext)) {
      main.post { callback(null) }
      return
    }
    val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    if (connectivity == null) {
      main.post { callback(null) }
      return
    }
    CaptureSession(appContext, connectivity, main, callback).start()
  }

  /**
   * 单次抓取会话。全部可变状态只在主线程读写，因此不需要锁。
   */
  private class CaptureSession(
    private val context: Context,
    private val connectivity: ConnectivityManager,
    private val main: Handler,
    private val result: (String?) -> Unit,
  ) {
    private var done = false
    private var registered = false

    /** 只撤销自己的定时任务；绝不能用 removeCallbacksAndMessages(null) 清空整个主线程队列。 */
    private val probe = Runnable { finishFromSyncRead() }
    private val timeout = Runnable { finish(syncBssid()) }

    private val networkCallback: ConnectivityManager.NetworkCallback =
      newWifiNetworkCallback(object : WifiCallbackHandler {
        override fun onWifiAvailable(network: Network) = onMain {
          val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
          // onAvailable 时 caps 往往还没带位置信息：拿不到就等 onCapabilitiesChanged，不要用 null 覆盖。
          // 只认这个 Network 自己的 caps 身份；API<29 没有 transportInfo 时交给同步读取兜底。
          val bssid = WifiSnapshot.bssidFromCaps(caps)
          if (bssid != null) finish(bssid)
        }

        override fun onWifiCapabilities(network: Network, caps: NetworkCapabilities) = onMain {
          val bssid = WifiSnapshot.bssidFromCaps(caps) ?: return@onMain
          finish(bssid)
        }

        override fun onWifiLost(network: Network) = Unit

        override fun onWifiUnavailable() = onMain { finish(null) }
      })

    private fun onMain(block: () -> Unit) {
      if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    /** 注册/注销/完成全部在主线程串行执行，避免“网络线程 finish 后主线程才 register”漏 unregister。 */
    fun start() = onMain { startOnMain() }

    private fun startOnMain() {
      if (done) return
      val ok = runCatching {
        connectivity.registerNetworkCallback(WifiSnapshot.buildWifiRequest(), networkCallback)
      }.isSuccess
      if (!ok) {
        // 注册失败不能当成“没有 Wi-Fi”：直接以 null（未知）完成。
        finish(null)
        return
      }
      registered = true
      // 已经连着 Wi-Fi 时回调可能不会立刻到，主动补一次当前连接。
      main.postDelayed(probe, 300L)
      main.postDelayed(probe, 800L)
      // 兜底：8 秒一定结束，无论回调是否到达。
      main.postDelayed(timeout, CAPTURE_TIMEOUT_MS)
    }

    private fun finishFromSyncRead() {
      if (done) return
      syncBssid()?.let { finish(it) }
    }

    private fun syncBssid(): String? =
      WifiSnapshot.activeBssid(context) ?: WifiSnapshot.currentWifiBssid(context)

    private fun finish(bssid: String?) {
      if (done) return
      done = true
      unregister()
      main.removeCallbacks(probe)
      main.removeCallbacks(timeout)
      result(bssid)
    }

    private fun unregister() {
      if (!registered) return
      registered = false
      runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
    }
  }

  /** 只按传输类型过滤；BSSID 的可见性由 callback 构造器的 flags 决定。 */
  fun buildWifiRequest(): NetworkRequest =
    NetworkRequest.Builder()
      .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
      .build()

  /** 一次性判定（服务内部请用持有 NetworkCallback 的 WifiMonitor）。 */
  @SuppressLint("MissingPermission")
  fun state(context: Context, targetBssid: String): Pair<RadioState, BssidState> {
    val radio = radioState(context)
    if (radio != RadioState.ON) return radio to BssidState.UNKNOWN
    if (!hasFinePermission(context)) return radio to BssidState.UNKNOWN
    val target = normalize(targetBssid) ?: return radio to BssidState.UNKNOWN
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return radio to BssidState.UNKNOWN
    val networks = runCatching { connectivity.allNetworks?.toList() }.getOrNull()
      ?: return radio to BssidState.UNKNOWN
    if (networks.isEmpty()) {
      // 列表为空：API<31 用 connectionInfo 兜底；API 31+ 无法确认，只能 UNKNOWN（不能当离家）。
      val legacy = legacyBssid(context)
        ?: return radio to if (Build.VERSION.SDK_INT < 31) BssidState.NOT_TARGET else BssidState.UNKNOWN
      return radio to if (legacy == target) BssidState.TARGET else BssidState.NOT_TARGET
    }
    var sawWifi = false
    var sawRedacted = false
    var sawFailure = false
    for (network in networks) {
      val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
      if (caps == null) {
        sawFailure = true
        continue
      }
      if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
      sawWifi = true
      val bssid = bssidFromCaps(caps)
      if (bssid == null) {
        sawRedacted = true
      } else if (bssid == target) {
        return radio to BssidState.TARGET
      }
    }
    if (!sawWifi) {
      // 读不到任何 Wi-Fi 网络：读取异常时不能当作“空网络”。
      if (sawFailure) return radio to BssidState.UNKNOWN
      val legacy = legacyBssid(context)
        ?: return radio to if (Build.VERSION.SDK_INT < 31) BssidState.NOT_TARGET else BssidState.UNKNOWN
      return radio to if (legacy == target) BssidState.TARGET else BssidState.NOT_TARGET
    }
    // 全部被脱敏 => 无法判断，必须 UNKNOWN（不允许当成“不在家”）。
    return radio to if (sawRedacted) BssidState.UNKNOWN else BssidState.NOT_TARGET
  }
}
