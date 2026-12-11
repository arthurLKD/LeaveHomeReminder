// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.openminis.leavehome.data.BssidState
import com.openminis.leavehome.data.RadioState
import com.openminis.leavehome.data.WifiCallbackHandler
import com.openminis.leavehome.data.WifiSnapshot
import com.openminis.leavehome.data.newWifiNetworkCallback

/**
 * 持有 Wi-Fi NetworkCallback 的判定器。
 *
 * 关键点（不要退化）：
 * - 不看 activeNetwork：家里 Wi-Fi 可能没有外网、或被 VPN 顶成默认网络；
 * - 只认“目标 BSSID 的网络身份”：遍历所有 TRANSPORT_WIFI 网络；
 * - API 31+ 必须带 FLAG_INCLUDE_LOCATION_INFO，否则 BSSID 被脱敏成 02:00:00:00:00:00；
 * - 脱敏 / 权限缺失 / 注册或读取异常 => UNKNOWN，绝不当成“不在家”；
 * - onLost 时优先读 radio 状态，DISABLING/OFF 直接上报 OFF（取消本轮，含 geo 备用）。
 *
 * 线程模型：NetworkCallback 跑在 ConnectivityThread，**所有**集合修改与 emit 都 post 到主线程，
 * 并用 generation + registered 双重校验丢弃 stop() 之后迟到的回调。`networks` 只在主线程读写。
 */
class WifiMonitor(context: Context, targetBssid: String?) {
  interface Listener {
    fun onWifiSnapshot(radio: RadioState, bssid: BssidState)
  }

  /**
   * 一个 Wi-Fi 网络的已知身份。
   * [fromCallback] = 身份来自带 FLAG_INCLUDE_LOCATION_INFO 的 NetworkCallback（可信）；
   * false 表示只来自同步 `getNetworkCapabilities()`（API 31+ 可能被脱敏）。
   */
  private data class Entry(val bssid: String?, val fromCallback: Boolean)

  private val appContext = context.applicationContext
  private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
  private val handler = Handler(Looper.getMainLooper())

  /** 只在主线程访问。 */
  private val networks = LinkedHashMap<Network, Entry>()

  /**
   * 已 onLost 的网络：allNetworks 偶尔仍短暂列出它们，必须排除，否则会复活成 ghost TARGET。
   * 用并发集合：snapshot() 可能被非主线程调用，读它不能崩。
   */
  private val lostNetworks: MutableSet<Network> =
    java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Network, Boolean>())

  @Volatile private var target: String? = WifiSnapshot.normalize(targetBssid)

  @Volatile private var registered = false

  /** 每次 start/stop 递增；回调捕获当时的值，不匹配即丢弃（late callback）。 */
  @Volatile private var generation = 0

  /** NetworkCallback 是否真的注册成功；失败时一切身份判定只能是 UNKNOWN。 */
  @Volatile private var callbackRegistered = false

  /** 是否已收到过任何回调：用于区分“系统列表尚未填充”与“确实没有 Wi-Fi 网络”。 */
  @Volatile private var callbackEvidence = false

  private var lastEmitted: Pair<RadioState, BssidState>? = null

  var listener: Listener? = null

  private val callback = newWifiNetworkCallback(object : WifiCallbackHandler {
    override fun onWifiAvailable(network: Network) = onMain { handleAvailable(network) }

    override fun onWifiCapabilities(network: Network, caps: NetworkCapabilities) =
      onMain { handleCapabilities(network, caps) }

    override fun onWifiLost(network: Network) = onMain { handleLost(network) }

    override fun onWifiUnavailable() = onMain { refresh() }
  })

  private val radioReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      if (intent?.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
      val raw = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)
      handleRadio(WifiSnapshot.radioStateOf(if (raw == -1) null else raw))
    }
  }

  /** 把回调搬到主线程；stop() 之后的迟到回调直接丢弃。 */
  private inline fun onMain(crossinline block: () -> Unit) {
    val gen = generation
    handler.post {
      if (gen != generation || !registered) return@post
      block()
    }
  }

  fun start() {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      handler.post { start() }
      return
    }
    if (registered) return
    generation++
    registered = true
    callbackRegistered = false
    callbackEvidence = false
    networks.clear()
    lostNetworks.clear()
    lastEmitted = null

    val cm = connectivity
    val ok = cm != null && runCatching {
      cm.registerNetworkCallback(WifiSnapshot.buildWifiRequest(), callback)
    }.isSuccess
    callbackRegistered = ok

    runCatching {
      ContextCompat.registerReceiver(
        appContext,
        radioReceiver,
        IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION),
        ContextCompat.RECEIVER_NOT_EXPORTED,
      )
    }

    if (!ok) {
      // 注册失败绝不能退化成“没有 Wi-Fi = 离家”：显式上报 UNKNOWN。
      emit(RadioState.UNKNOWN, BssidState.UNKNOWN)
      return
    }
    refresh()
  }

  fun stop() {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      handler.post { stop() }
      return
    }
    if (registered) {
      registered = false
      generation++
      callbackRegistered = false
      runCatching { connectivity?.unregisterNetworkCallback(callback) }
      runCatching { appContext.unregisterReceiver(radioReceiver) }
    }
    // 不调用 removeCallbacksAndMessages(null)：那会清空整个主线程队列。
    // 迟到的 post 由 generation / registered 校验自行丢弃。
    networks.clear()
    lastEmitted = null
  }

  fun updateTarget(bssid: String?) {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      handler.post { updateTarget(bssid) }
      return
    }
    val next = WifiSnapshot.normalize(bssid)
    if (next == target) return
    target = next
    lastEmitted = null
    publish()
  }

  /**
   * 同步快照（启动/恢复时使用，不依赖回调到达）。
   * 可在任意线程调用：主线程读回调缓存 + 同步网络列表；非主线程只用同步读取，
   * 不触碰 `networks` 缓存，也不会因为“拿不到缓存”而误报 NOT_TARGET。
   */
  fun snapshot(): Pair<RadioState, BssidState> =
    // 跨线程时不能读 networks（主线程私有），也不能动缓存：只按同步读取求值（不写任何状态）。
    if (Looper.myLooper() == Looper.getMainLooper()) evaluate() else evaluate(syncOnly = true)

  // ------------------------------------------------------------ 回调（已切到主线程）

  private fun handleAvailable(network: Network) {
    callbackEvidence = true
    lostNetworks.remove(network)
    val cm = connectivity ?: return
    val existing = networks[network]
    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
    if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
    // onAvailable 时 caps 常还没带位置信息（或被脱敏）：只登记“这个网络存在”，
    // 绝不用脱敏的 null 覆盖已知 BSSID。
    val bssid = WifiSnapshot.bssidFromCaps(caps)
    networks[network] = Entry(bssid ?: existing?.bssid, fromCallback = true)
    refresh()
  }

  private fun handleCapabilities(network: Network, caps: NetworkCapabilities) {
    callbackEvidence = true
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
    val existing = networks[network]
    val bssid = WifiSnapshot.bssidFromCaps(caps)
    networks[network] = Entry(bssid ?: existing?.bssid, fromCallback = true)
    refresh()
  }

  private fun handleLost(network: Network) {
    callbackEvidence = true
    networks.remove(network)
    lostNetworks.add(network)
    // 断网/关 Wi-Fi 的瞬间优先读 radio：DISABLING/DISABLED 必须立刻上报 OFF。
    refresh()
  }

  private fun handleRadio(radio: RadioState) {
    // 广播可能比 stop() 晚到：停止后不再改动/上报任何状态。
    if (!registered) return
    when (radio) {
      RadioState.OFF -> {
        // 关 Wi-Fi：缓存立刻失效，避免 onLost 迟到时把旧条目当成 ghost TARGET。
        networks.clear()
        lostNetworks.clear()
        emit(RadioState.OFF, BssidState.UNKNOWN)
      }
      RadioState.ON -> {
        // 之前注册失败（比如刚开 Wi-Fi）时补注册，否则身份永远拿不到。
        if (registered && !callbackRegistered) ensureCallbackRegistered()
        refresh()
      }
      RadioState.UNKNOWN -> refresh()
    }
  }

  private fun ensureCallbackRegistered() {
    if (!registered || callbackRegistered) return
    val cm = connectivity ?: return
    val ok = runCatching {
      cm.registerNetworkCallback(WifiSnapshot.buildWifiRequest(), callback)
    }.isSuccess
    if (ok) {
      callbackRegistered = true
    } else {
      emit(RadioState.UNKNOWN, BssidState.UNKNOWN)
    }
  }

  // ------------------------------------------------------------ 评估

  private fun publish() {
    val gen = generation
    handler.post {
      if (gen != generation || !registered) return@post
      refresh()
    }
  }

  private fun refresh() {
    val (radio, bssid) = evaluate()
    emit(radio, bssid)
  }

  private fun emit(radio: RadioState, bssid: BssidState) {
    val next = radio to bssid
    if (lastEmitted == next) return
    lastEmitted = next
    listener?.onWifiSnapshot(radio, bssid)
  }

  private fun evaluate(syncOnly: Boolean = false): Pair<RadioState, BssidState> {
    val radio = WifiSnapshot.radioState(appContext)
    // UNKNOWN 不是 OFF：两者都只能报 UNKNOWN，交给状态机保持/阻断，不能当成离家。
    if (radio != RadioState.ON) return radio to BssidState.UNKNOWN
    if (!WifiSnapshot.hasFinePermission(appContext)) return radio to BssidState.UNKNOWN
    val expected = target ?: return radio to BssidState.UNKNOWN
    val cm = connectivity ?: return radio to BssidState.UNKNOWN
    // 注册失败 / 尚未注册：没有任何可信身份来源，明确 UNKNOWN（不能当 NOT_TARGET）。
    if (!callbackRegistered) return radio to BssidState.UNKNOWN

    // 1) 同步读取“当前真实存在的 Wi-Fi 网络”，作为权威集合剔除 ghost 条目。
    val all = runCatching { cm.allNetworks?.toList() }.getOrNull()
      ?: return radio to BssidState.UNKNOWN
    val live = LinkedHashMap<Network, String?>()
    var readFailed = false
    for (network in all) {
      if (network in lostNetworks) continue
      val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
      if (caps == null) {
        // 取 caps 失败：不能当成“空网络”，也不能凭旧缓存判定。
        readFailed = true
        continue
      }
      if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
      live[network] = WifiSnapshot.bssidFromCaps(caps)
    }

    // 已 lost 但 map 缓存还在的条目：清掉（ghost TARGET 的根因）。仅主线程路径可动缓存。
    if (!syncOnly) {
      networks.keys.retainAll(live.keys)
      lostNetworks.retainAll(all)
    }

    // 2) 合并：callback（带 FLAG_INCLUDE_LOCATION_INFO）拿到的真实身份优先，同步读只补空洞。
    //    API 31+ 同步读会被脱敏成 null，绝不能覆盖 callback 的有效 BSSID。
    val merged = LinkedHashMap<Network, String?>()
    for ((network, syncBssid) in live) {
      val entry = if (syncOnly) null else networks[network]
      val callbackBssid = if (entry?.fromCallback == true) entry.bssid else null
      merged[network] = callbackBssid ?: syncBssid ?: entry?.bssid
    }

    if (merged.isEmpty()) {
      if (readFailed) return radio to BssidState.UNKNOWN
      // 已确认当前没有 Wi-Fi 网络：API<31 的 connectionInfo 可信，优先用它。
      if (Build.VERSION.SDK_INT < 31) {
        val legacy = WifiSnapshot.legacyBssid(appContext)
        if (legacy != null) return radio to if (legacy == expected) BssidState.TARGET else BssidState.NOT_TARGET
      }
      // 系统列表为空且从未收到任何回调（刚注册，尚未填充）：没有可信证据，不能当“不在家”。
      if (all.isEmpty() && !callbackEvidence) return radio to BssidState.UNKNOWN
      return radio to BssidState.NOT_TARGET
    }

    var sawRedacted = false
    for ((_, bssid) in merged) {
      if (bssid == null) sawRedacted = true else if (bssid == expected) return radio to BssidState.TARGET
    }
    if (sawRedacted) {
      // 身份被脱敏：API<31 仍可用 legacy connectionInfo 兜底；API 31+ 只能 UNKNOWN。
      if (Build.VERSION.SDK_INT < 31) {
        val legacy = WifiSnapshot.legacyBssid(appContext)
        if (legacy != null) return radio to if (legacy == expected) BssidState.TARGET else BssidState.NOT_TARGET
      }
      return radio to BssidState.UNKNOWN
    }
    return radio to BssidState.NOT_TARGET
  }
}
