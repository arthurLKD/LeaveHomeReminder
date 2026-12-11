// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.openminis.leavehome.data.BssidState
import com.openminis.leavehome.data.HomeProfile
import com.openminis.leavehome.data.HomeProfileStore
import com.openminis.leavehome.data.LocationSupport
import com.openminis.leavehome.data.MonitorEffect
import com.openminis.leavehome.data.MonitorEvent
import com.openminis.leavehome.data.MonitorPhase
import com.openminis.leavehome.data.MonitorReducer
import com.openminis.leavehome.data.MonitorState
import com.openminis.leavehome.data.MonitoringAccess
import com.openminis.leavehome.data.OccurrenceStore
import com.openminis.leavehome.data.Presence
import com.openminis.leavehome.data.RadioState
import com.openminis.leavehome.data.TaskOccurrenceKey
import com.openminis.leavehome.data.TaskStore
import com.openminis.leavehome.data.WifiSnapshot
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 唯一的监测前台服务（foregroundServiceType=location）。
 *
 * 架构约束：
 * - 所有状态变更串行在 main Handler 上（事件队列 + 单一 drain），回调先 post 再入队；
 * - 决策全部交给 [MonitorReducer]（纯核心，本类不修改其语义），本类只采集事实 + 执行副作用；
 * - 每个服务生命周期一个 epoch：onCreate 递增，旧通知 / 旧围栏 / 旧轮次全部失效；
 * - 只有“启用任务 + 家庭档案 + 权限/GMS/通知”全部满足才真正运行，否则明确 BLOCKED 并退出，
 *   绝不静默降级成“只有 Wi-Fi 也算在跑”；
 * - 系统杀进程后 START_STICKY 会重启服务，但不恢复 arm（必须重新在家稳定 2 分钟）。
 */
class MonitorForegroundService : Service(), WifiMonitor.Listener {

  private val handler = Handler(Looper.getMainLooper())
  private val events = ArrayDeque<MonitorEvent>()

  private lateinit var profiles: HomeProfileStore
  private lateinit var store: OccurrenceStore
  private lateinit var tasks: TaskStore

  private var profile: HomeProfile? = null
  private var wifi: WifiMonitor? = null
  private var state = MonitorState()
  private var epoch = 0L
  private var stableSinceElapsed = 0L
  private var stabilityGeneration = 0L
  private var lastFix: Location? = null
  private var fixInFlight = false
  private var fixQueued = false
  private var fixGeneration = 0L
  private var lastFixRequestElapsed = 0L
  private var roundToken: String? = null
  private var lastNotifiedSignature: List<String> = emptyList()
  private var foregroundStarted = false
  private var draining = false
  private var profileSignature: String? = null

  /** 围栏注册失败后不再自动重试（避免无限 re-register 循环）；用户主动 reconcile 才清除。 */
  private var geofenceBlocked = false

  /** 只有用户主动 reconcile/refresh 才重新允许注册围栏（避免自动无限重试）。 */
  private var geofenceRetryAllowed = false

  private val stopped = AtomicBoolean(false)

  // ---------------------------------------------------------------- lifecycle

  override fun onCreate() {
    super.onCreate()
    profiles = HomeProfileStore(this)
    store = OccurrenceStore(this)
    tasks = TaskStore(this)

    // 新 epoch：旧轮次立即作废（完成记录保留），旧 armed 状态不恢复。
    epoch = MonitoringAccess.newEpoch(this)
    runCatching { store.closeRound() }
    // 上一个进程可能留下了提醒通知：本轮已作废，立即撤掉（不补发、不恢复 arm）。
    runCatching {
      getSystemService(NotificationManager::class.java)
        ?.cancel(MonitorIntents.NOTIFICATION_REMINDER_ID)
    }
    roundToken = null
    state = MonitorState()
    profile = profiles.load()
    profileSignature = profile?.signature

    MonitoringAccess.ensureChannels(this)
    startForegroundSafely()
    if (stopped.get() || !foregroundStarted) return

    publishStatus()
    val problems = MonitoringAccess.hardProblems(this)
    if (profile == null || problems.isNotEmpty()) {
      MonitoringAccess.saveNote(this, problems.joinToString("；").ifBlank { "家庭档案缺失" })
      enqueue(MonitorEvent.MonitoringUnavailable)
      // 条件不满足：明确记录原因后退出，不保留“正在运行”的假象。
      handler.post { stopSelf() }
      return
    }
    if (tasksReadable() && enabledCount() == 0) {
      // 没有启用的任务：不需要前台监测，直接结束（状态由 reducer 收敛为“未监测”）。
      MonitoringAccess.clearNote(this)
      enqueue(MonitorEvent.ConfigChanged(0))
      handler.post { stopSelf() }
      return
    }

    MonitoringAccess.clearNote(this)
    val monitor = WifiMonitor(this, profile?.bssid)
    monitor.listener = this
    wifi = monitor
    monitor.start()
    enqueue(MonitorEvent.ConfigChanged(enabledCount()))
    val snapshot = monitor.snapshot()
    enqueue(MonitorEvent.NetworkSnapshot(snapshot.first, snapshot.second))
    requestFix(force = true)
    scheduleReview()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (stopped.get()) return START_NOT_STICKY
    startForegroundSafely()
    if (stopped.get() || !foregroundStarted) return START_NOT_STICKY

    val action = intent?.action
    if (action == MonitorIntents.ACTION_STOP) {
      handleStopRequested()
      return START_NOT_STICKY
    }
    scheduleReview()

    when {
      action == MonitorIntents.ACTION_GEOFENCE && intent != null -> handleGeofence(intent)
      action == MonitorIntents.ACTION_IGNORE && intent != null -> handleIgnore(intent)
      action == MonitorIntents.ACTION_COMPLETE && intent != null -> handleComplete(intent)
      action == MonitorIntents.ACTION_REFRESH -> {
        // 用户主动操作：允许重新尝试围栏注册。
        geofenceBlocked = false
        geofenceRetryAllowed = true
        checkProfileChange()
        if (!ensureReady()) {
          handler.post { stopSelf() }
          return START_NOT_STICKY
        }
        reviewNow()
        enqueue(MonitorEvent.ConfigChanged(enabledCount()))
        enqueue(MonitorEvent.NetworkSnapshot(currentRadio(), currentBssid()))
        requestFix(force = true)
        // 用户主动重试：若仍处于已武装状态，立刻重试围栏注册。
        if (state.phase == MonitorPhase.ARMED) refreshGeofence()
      }
      // 系统重启（intent == null）与正常 reconcile 走同一条“重新确认”路径：不恢复 arm。
      else -> {
        if (intent?.getStringExtra(MonitorIntents.EXTRA_REASON) != null) geofenceBlocked = false
        checkProfileChange()
        if (!ensureReady()) {
          // 条件不满足：不留一个“正在运行”的前台服务。
          handler.post { stopSelf() }
          return START_NOT_STICKY
        }
        reviewNow()
        enqueue(MonitorEvent.ConfigChanged(enabledCount()))
        enqueue(MonitorEvent.NetworkSnapshot(currentRadio(), currentBssid()))
        requestFix(force = true)
      }
    }
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    stopped.set(true)
    handler.removeCallbacksAndMessages(null)
    events.clear()
    wifi?.stop()
    wifi = null
    runCatching { GeofenceSupport.unregister(this) }
    runCatching { store.closeRound() }
    roundToken = null
    cancelReminderNotification()
    foregroundStarted = false
    _serviceRunning.value = false
    val note = MonitoringAccess.note(this)
    val finalStatus = when {
      state.phase == MonitorPhase.BLOCKED || note != null -> note?.let { "已暂停：$it" } ?: STATUS_BLOCKED
      else -> STATUS_STOPPED
    }
    _status.value = finalStatus
    MonitoringAccess.saveStatus(this, finalStatus)
    super.onDestroy()
  }

  private fun startForegroundSafely() {
    if (foregroundStarted) return
    val text = if (state.phase == MonitorPhase.STOPPED && state.enabledTaskCount == 0) "正在启动监测" else statusText()
    val notification = NotificationHelper.buildServiceNotification(this, text)
    val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
    runCatching {
      ServiceCompat.startForeground(this, MonitorIntents.NOTIFICATION_SERVICE_ID, notification, type)
      foregroundStarted = true
      _serviceRunning.value = true
    }.onFailure {
      MonitoringAccess.saveNote(this, "无法进入前台监测：${it.javaClass.simpleName}")
      _status.value = "已暂停：无法进入前台监测"
      MonitoringAccess.saveStatus(this, "已暂停：无法进入前台监测")
      stopped.set(true)
      stopSelf()
    }
  }

  /** 启动/刷新前的硬性条件检查（权限 / GMS / 定位 / 通知 / 档案 / 数据可读）。 */
  private fun ensureReady(): Boolean {
    val problems = MonitoringAccess.hardProblems(this)
    if (problems.isEmpty() && profile != null) {
      MonitoringAccess.clearNote(this)
      return true
    }
    MonitoringAccess.saveNote(this, problems.ifEmpty { listOf("家庭档案缺失") }.joinToString("；"))
    enqueue(MonitorEvent.MonitoringUnavailable)
    return false
  }

  // ---------------------------------------------------------------- 事件队列

  private fun enqueue(event: MonitorEvent) {
    events.addLast(event)
    if (draining) return
    draining = true
    handler.post { drain() }
  }

  private fun drain() {
    var guard = 0
    while (events.isNotEmpty() && guard++ < 64) {
      val event = events.removeFirst()
      val before = state
      val reduction = runCatching {
        if (event == MonitorEvent.StableHomeElapsed) {
          // 代际校验：旧的 2 分钟计时回调不能把新的一轮直接武装。
          MonitorReducer.reduce(before, event, stabilityGeneration)
        } else {
          MonitorReducer.reduce(before, event)
        }
      }.getOrNull() ?: continue
      state = reduction.state
      if (before.phase != MonitorPhase.ARMED && state.phase == MonitorPhase.ARMED &&
        before.phase == MonitorPhase.STABILIZING) {
        // Each completed home dwell owns a fresh geofence generation as well as a round.
        epoch = MonitoringAccess.newEpoch(this)
      }
      // 离开“本轮开启”状态 => 本轮结束（回家/关 Wi-Fi/失效/停止）。忽略本轮不会离开 ROUND_OPEN，
      // 所以忽略后仍保留快照与完成入口。
      if (before.phase == MonitorPhase.ROUND_OPEN && state.phase != MonitorPhase.ROUND_OPEN) {
        closeRoundNow()
      }
      // 进入 BLOCKED：清轮（不可用期间不存在“待办轮次”）。
      if (before.phase != MonitorPhase.BLOCKED && state.phase == MonitorPhase.BLOCKED) {
        closeRoundNow()
      }
      reduction.effects.forEach { effect ->
        runCatching { applyEffect(effect) }
      }
    }
    draining = false
    publishStatus()
    if (events.isNotEmpty()) {
      draining = true
      handler.post { drain() }
    }
  }

  // ---------------------------------------------------------------- effects

  private fun applyEffect(effect: MonitorEffect) {
    when (effect) {
      MonitorEffect.StartMonitoring -> startMonitoringIfPossible()
      MonitorEffect.StopMonitoring -> stopSelf()
      MonitorEffect.BeginHomeStability -> beginStability()
      MonitorEffect.ResetHomeStability -> resetStability()
      MonitorEffect.RegisterOrRefreshGeofence -> refreshGeofence()
      MonitorEffect.CancelGeofence -> cancelGeofence()
      MonitorEffect.PostReminder -> postReminder()
      MonitorEffect.PostFollowUp -> postFollowUp()
      // 只撤通知，不动轮次快照（完成入口仍可用）。
      MonitorEffect.CancelReminder -> cancelReminderNotification()
      MonitorEffect.ReconcileAvailability -> reconcileAvailability()
    }
  }

  private fun startMonitoringIfPossible() {
    val problems = MonitoringAccess.hardProblems(this)
    if (problems.isNotEmpty()) {
      MonitoringAccess.saveNote(this, problems.joinToString("；"))
      enqueue(MonitorEvent.MonitoringUnavailable)
      return
    }
    MonitoringAccess.clearNote(this)
    if (wifi == null) {
      val monitor = WifiMonitor(this, profile?.bssid)
      monitor.listener = this
      wifi = monitor
      monitor.start()
    }
    startForegroundSafely()
    publishStatus()
  }

  private fun beginStability() {
    // reducer 在应用 effect 前已更新 state，因此这里读到的是本次 dwelling 的代际号。
    stabilityGeneration = state.stabilityGeneration
    if (stableSinceElapsed == 0L) stableSinceElapsed = SystemClock.elapsedRealtime()
    scheduleStabilityTick()
  }

  private fun resetStability() {
    stableSinceElapsed = 0L
    stabilityGeneration = -1L
    handler.removeCallbacks(stabilityTick)
  }

  private fun scheduleStabilityTick() {
    handler.removeCallbacks(stabilityTick)
    handler.postDelayed(stabilityTick, STABILITY_TICK_MS)
  }

  private val stabilityTick = object : Runnable {
    override fun run() {
      if (state.phase != MonitorPhase.STABILIZING) {
        stableSinceElapsed = 0L
        return
      }
      val target = profile
      if (target == null) {
        enqueue(MonitorEvent.MonitoringUnavailable)
        return
      }
      val radio = currentRadio()
      val bssid = currentBssid()
      if (radio != RadioState.ON || bssid != BssidState.TARGET) {
        stableSinceElapsed = 0L
        enqueue(MonitorEvent.NetworkSnapshot(radio, bssid))
        return
      }
      val fix = lastFix
      val presence = LocationSupport.presence(target, fix, STABILITY_MAX_AGE_MS)
      if (presence != Presence.HOME) {
        // Any gap in reliable home evidence invalidates this entire stability period.
        // Feed the actual presence into the reducer rather than resetting only the clock.
        enqueue(MonitorEvent.PresenceChanged(presence))
        requestFix(force = true)
        return
      }
      val elapsed = SystemClock.elapsedRealtime() - stableSinceElapsed
      if (elapsed >= STABILITY_REQUIRED_MS) {
        stableSinceElapsed = 0L
        enqueue(MonitorEvent.StableHomeElapsed)
        return
      }
      if (fix == null || LocationSupport.ageMs(fix) > STABILITY_FIX_INTERVAL_MS) requestFix()
      handler.postDelayed(this, STABILITY_TICK_MS)
    }
  }

  /**
   * 注册围栏。失败 => 不降级为“仅 Wi-Fi”，直接 BLOCKED 并清轮；
   * 同时置 geofenceBlocked，避免自动无限重试（用户 reconcile 才重试一次）。
   */
  private fun refreshGeofence() {
    val target = profile ?: return
    if (geofenceBlocked && !geofenceRetryAllowed) return
    if (state.phase != MonitorPhase.ARMED) {
      cancelGeofence()
      return
    }
    geofenceRetryAllowed = false
    val registrationEpoch = epoch
    GeofenceSupport.register(this, target, registrationEpoch) { ok ->
      handler.post {
        if (stopped.get() || registrationEpoch != epoch || target != profile) return@post
        if (state.phase != MonitorPhase.ARMED && state.phase != MonitorPhase.WAITING_FOR_LOCATION) {
          cancelGeofence()
          return@post
        }
        if (ok) {
          geofenceBlocked = false
          MonitoringAccess.clearNote(this)
          return@post
        }
        geofenceBlocked = true
        MonitoringAccess.saveNote(this, "地理围栏备用通道不可用（未注册成功），监测已暂停")
        cancelReminderNotification()
        closeRoundNow()
        enqueue(MonitorEvent.MonitoringUnavailable)
      }
    }
  }

  private fun cancelGeofence() {
    GeofenceSupport.unregister(this)
  }

  private fun reconcileAvailability() {
    if (geofenceBlocked) {
      MonitoringAccess.saveNote(this, "地理围栏备用通道不可用（未注册成功），监测已暂停")
      return
    }
    val problems = MonitoringAccess.hardProblems(this)
    if (problems.isEmpty()) {
      MonitoringAccess.clearNote(this)
      return
    }
    MonitoringAccess.saveNote(this, problems.joinToString("；"))
    // 已在 BLOCKED 时不再重复投递，否则 ReconcileAvailability ⇄ MonitoringUnavailable 会自激。
    if (state.phase != MonitorPhase.BLOCKED) enqueue(MonitorEvent.MonitoringUnavailable)
  }

  // ---------------------------------------------------------------- 周期复核

  private fun scheduleReview() {
    handler.removeCallbacks(reviewTick)
    handler.postDelayed(reviewTick, REVIEW_INTERVAL_MS)
  }

  private val reviewTick = object : Runnable {
    override fun run() {
      runCatching { reviewNow() }
      handler.postDelayed(this, REVIEW_INTERVAL_MS)
    }
  }

  /**
   * 周期复核：权限 / 通知 / 定位开关 / GMS / 任务变化 / 窗口过期。
   * 不依赖事件到达，静默取消已过期提醒。
   */
  private fun reviewNow() {
    // 任务数据读不出来 ≠ 没有任务：前者必须 BLOCKED，后者才允许 STOPPED。
    if (runCatching { tasks.load() }.isFailure) {
      MonitoringAccess.saveNote(this, MonitoringAccess.PROBLEM_TASKS_UNREADABLE)
      if (state.phase != MonitorPhase.BLOCKED) enqueue(MonitorEvent.MonitoringUnavailable)
      return
    }
    val currentTasks = runCatching { tasks.load() }.getOrNull() ?: return
    if (!store.reconcileCurrent(currentTasks)) {
      MonitoringAccess.saveNote(this, "本轮状态无法保存，监测已暂停")
      enqueue(MonitorEvent.MonitoringUnavailable)
      return
    }
    val count = currentTasks.count { it.enabled }
    if (count == 0) {
      // 没有启用的任务：交给 reducer 走 STOPPED（会 StopMonitoring）。
      if (state.enabledTaskCount != 0) enqueue(MonitorEvent.ConfigChanged(0))
      return
    }
    if (geofenceBlocked) {
      MonitoringAccess.saveNote(this, "地理围栏备用通道不可用（未注册成功），监测已暂停")
      if (state.phase != MonitorPhase.BLOCKED) enqueue(MonitorEvent.MonitoringUnavailable)
      return
    }
    val problems = MonitoringAccess.hardProblems(this)
    if (problems.isNotEmpty()) {
      MonitoringAccess.saveNote(this, problems.joinToString("；"))
      if (state.phase != MonitorPhase.BLOCKED) enqueue(MonitorEvent.MonitoringUnavailable)
      return
    }
    // 条件已恢复：必须显式 restored（回到 UNARMED 并重新走 2 分钟稳定），
    // 不允许从 TARGET/HOME 直接“偷渡”回 ARMED。
    if (state.phase == MonitorPhase.BLOCKED) {
      // 只有“身份可判定”时才算恢复；脱敏/无网仍留在 BLOCKED，避免 restored↔blocked 抖动。
      if (currentBssid() == BssidState.UNKNOWN) {
        if (state.blockReason == com.openminis.leavehome.data.BlockReason.UNKNOWN_NETWORK) {
          MonitoringAccess.saveNote(this, "无法读取当前 Wi-Fi 网络身份（系统脱敏或权限不足），监测已暂停")
        }
        return
      }
      MonitoringAccess.clearNote(this)
      enqueue(MonitorEvent.MonitoringRestored)
      // 恢复后必须重新取一次位置，且必须重新走“在家稳定 2 分钟”才会武装。
      requestFix(force = true)
      return
    }
    if (state.phase == MonitorPhase.WAITING_FOR_LOCATION ||
      (state.phase == MonitorPhase.ARMED && currentBssid() == BssidState.NOT_TARGET)) {
      // A disconnect with the last fix still HOME also needs a new fix, not just a geofence.
      requestFix(force = true)
    } else if (currentBssid() == BssidState.TARGET) {
      // 在家 Wi-Fi 上但位置可能已陈旧（比如刚从 BLOCKED 恢复）：低频补一次，供稳定判定使用。
      val fix = lastFix
      if (fix == null || LocationSupport.ageMs(fix) > STABILITY_FIX_INTERVAL_MS) requestFix()
    }
    if (count != state.enabledTaskCount) enqueue(MonitorEvent.ConfigChanged(count))
    val now = LocalDateTime.now()
    if (state.phase != MonitorPhase.ROUND_OPEN) return
    if (runCatching { store.isRoundIgnored() }.getOrDefault(false)) {
      // 已忽略本轮：不再刷新、不再重发，但保留完成入口。
      cancelReminderNotification()
      return
    }
    if (runCatching { store.currentRoundToken() }.getOrNull() == null) {
      // 快照已在别处关闭（例如 UI 全部完成）：把内存状态收敛回“无提醒”，只收敛一次。
      if (state.reminderPosted) enqueue(MonitorEvent.CompleteAllCurrent)
      cancelReminderNotification()
      return
    }
    val remaining = runCatching { store.remaining(now) }.getOrDefault(emptyList())
    if (remaining.isEmpty()) {
      // 全部完成 / 过期 / 任务被停用删除 => 静默撤通知。
      cancelReminderNotification()
      closeRoundNow()
    } else {
      refreshReminderContent(remaining.map {
        com.openminis.leavehome.data.ReminderOccurrence(it.key, it.title, it.start, it.end, false)
      })
    }
  }

  // ---------------------------------------------------------------- 提醒

  private fun postReminder() {
    if (profile == null) return
    val now = LocalDateTime.now()
    val loaded = runCatching { tasks.load() }.getOrNull()
    if (loaded == null) {
      // 任务数据读不出来：明确不可用，不猜测、不发声。
      MonitoringAccess.saveNote(this, "事项数据无法读取，本轮不提醒")
      roundToken = null
      cancelReminderNotification()
      enqueue(MonitorEvent.MonitoringUnavailable)
      return
    }
    val candidates = runCatching { store.eligibleItems(loaded, now) }.getOrDefault(emptyList())
    if (candidates.isEmpty()) {
      // 没有可提醒的待办：不发声，也不开轮。
      roundToken = null
      cancelReminderNotification()
      return
    }
    val token = "r$epoch-${state.roundId}"
    val target = profile ?: return
    if (MonitoringAccess.hardProblems(this).isNotEmpty() || currentRadio() != RadioState.ON ||
      currentBssid() != BssidState.NOT_TARGET || LocationSupport.presence(target, lastFix) != Presence.OUTSIDE) {
      cancelReminderNotification()
      return
    }
    val opened = runCatching { store.openRound(candidates.map { it.key }, token, now) }.getOrDefault(false)
    if (!opened) {
      MonitoringAccess.saveNote(this, "待办状态写入失败，本轮不提醒")
      return
    }
    roundToken = token
    postReminderNotification(candidates.map { it.title }, silent = false, items = candidates)
    scheduleFollowUp()
    // 提醒后立刻确认一次位置，避免“迟到的 EXIT”把当前状态当结论。
    requestFix(force = true)
    publishStatus()
  }

  /** 5 分钟跟进：只在本轮仍有效、位置仍在外时再响一次；不承诺精确 5 分钟（无 exact alarm）。 */
  private fun postFollowUp() {
    val target = profile ?: return
    if (runCatching { store.isRoundIgnored() }.getOrDefault(false)) {
      cancelReminderNotification()
      return
    }
    val now = LocalDateTime.now()
    val remaining = runCatching { store.remaining(now) }.getOrDefault(emptyList())
    if (MonitoringAccess.hardProblems(this).isNotEmpty() || currentRadio() != RadioState.ON || currentBssid() != BssidState.NOT_TARGET) {
      cancelReminderNotification()
      return
    }
    if (remaining.isEmpty() || remaining.none { it.isWindowValid(now) }) {
      cancelReminderNotification()
      closeRoundNow()
      return
    }
    val presence = LocationSupport.presence(target, lastFix, FOLLOW_UP_MAX_AGE_MS)
    if (presence != Presence.OUTSIDE) {
      // 位置无法确认（或已回家）：不重复打扰，但也不误删仍有效的提醒。
      if (presence == Presence.HOME) {
        cancelReminderNotification()
        closeRoundNow()
      }
      return
    }
    // 再响一次（非静默），内容用本轮快照里的剩余项。
    postReminderNotification(
      remaining.map { it.title },
      silent = false,
      items = remaining.map {
        com.openminis.leavehome.data.ReminderOccurrence(it.key, it.title, it.start, it.end, false)
      },
    )
    publishStatus()
  }

  private fun postReminderNotification(
    titles: List<String>,
    silent: Boolean,
    items: List<com.openminis.leavehome.data.ReminderOccurrence> = emptyList(),
  ) {
    if (!MonitoringAccess.notificationsUsable(this)) {
      MonitoringAccess.saveNote(this, "通知被关闭，无法提醒")
      return
    }
    val token = roundToken ?: return
    val notification = NotificationHelper.buildReminderNotification(
      this,
      titles,
      token,
      epoch,
      silent = silent,
      completions = items.map { NotificationHelper.CompletionAction.of(it.key, it.title) },
    ) ?: return
    val signature = titles + items.map { it.key.taskId + "/" + it.key.windowId }
    runCatching {
      getSystemService(NotificationManager::class.java)
        ?.notify(MonitorIntents.NOTIFICATION_REMINDER_ID, notification)
      lastNotifiedSignature = signature
    }
  }

  /** 静默刷新通知内容（完成若干项后，标题会变）。 */
  private fun refreshReminderContent(items: List<com.openminis.leavehome.data.ReminderOccurrence>) {
    if (items.isEmpty()) {
      cancelReminderNotification()
      return
    }
    val titles = items.map { it.title }
    // 内容与操作集合都没变就不打扰（避免每次 review 都重新 notify）。
    val signature = titles + items.map { it.key.taskId + "/" + it.key.windowId }
    if (signature == lastNotifiedSignature) return
    postReminderNotification(titles, silent = true, items = items)
  }

  private fun cancelReminderNotification() {
    lastNotifiedSignature = emptyList()
    handler.removeCallbacks(followUpRunnable)
    runCatching {
      getSystemService(NotificationManager::class.java)
        ?.cancel(MonitorIntents.NOTIFICATION_REMINDER_ID)
    }
  }

  /** 结束本轮：撤通知 + 关轮次快照（完成记录保留）。 */
  private fun closeRoundNow() {
    cancelReminderNotification()
    runCatching { store.closeRound() }
    roundToken = null
  }

  private fun scheduleFollowUp() {
    handler.removeCallbacks(followUpRunnable)
    // 没有 exact alarm，也不申请精确闹钟权限：只在进程存活时尽力 5 分钟后跟进。
    handler.postDelayed(followUpRunnable, MonitorIntents.FOLLOW_UP_DELAY_MS)
  }

  private val followUpRunnable = Runnable {
    // 先取一次 fresh fix，再让 reducer 基于新事实决定是否跟进（不能吃陈旧 state）。
    if (profile == null) {
      enqueue(MonitorEvent.FollowUpElapsed)
      return@Runnable
    }
    val expectedToken = roundToken ?: return@Runnable
    val expectedEpoch = epoch
    val expectedProfile = profile
    val executor = ContextCompat.getMainExecutor(this@MonitorForegroundService)
    LocationSupport.currentWithTimeout(this@MonitorForegroundService, executor, LocationSupport.FIX_TIMEOUT_MS) { location ->
      handler.post {
        if (stopped.get() || expectedToken != roundToken || expectedEpoch != epoch || expectedProfile != profile ||
          state.phase != MonitorPhase.ROUND_OPEN || store.isRoundIgnored()) return@post
        if (location != null) lastFix = location
        val target = profile
        val presence = if (target != null) LocationSupport.presence(target, lastFix, FOLLOW_UP_MAX_AGE_MS) else Presence.UNKNOWN
        if (state.phase != MonitorPhase.BLOCKED) {
          enqueue(MonitorEvent.Observation(currentRadio(), currentBssid(), presence))
        }
        enqueue(MonitorEvent.FollowUpElapsed)
      }
    }
  }

  // ---------------------------------------------------------------- 输入事件

  override fun onWifiSnapshot(radio: RadioState, bssid: BssidState) {
    handler.post {
      if (radio == RadioState.OFF) {
        // 关 Wi-Fi：本轮（含 geo 备用）立即取消，之后必须重新在家稳定 2 分钟才会再武装。
        cancelGeofence()
        closeRoundNow()
        resetStability()
        enqueue(MonitorEvent.NetworkSnapshot(RadioState.OFF, BssidState.UNKNOWN))
        return@post
      }
      val freshPresence = profile?.let { LocationSupport.presence(it, lastFix) } ?: Presence.UNKNOWN
      enqueue(MonitorEvent.Observation(radio, bssid, freshPresence))
      if (bssid == BssidState.NOT_TARGET) {
        // 断线立刻请求 fresh fix（没有额外 30 秒防抖）；是否真离家仍由定位判定。
        handler.post {
          if (state.phase == MonitorPhase.ARMED || state.phase == MonitorPhase.WAITING_FOR_LOCATION) {
            requestFix(force = true)
          }
        }
      }
    }
  }

  private fun handleGeofence(intent: Intent) {
    val target = profile ?: return
    val eventEpoch = intent.getLongExtra(MonitorIntents.EXTRA_EPOCH, -1L)
    if (eventEpoch != -1L && eventEpoch != epoch) return // 旧代际迟到回调
    val type = intent.getIntExtra(MonitorIntents.EXTRA_GEOFENCE_TYPE, -1)
    if (type == com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_ENTER) {
      // ENTER 只触发一次重新采样；绝不凭围栏事件本身改变判定。
      requestFix(force = true)
      return
    }
    if (type != com.google.android.gms.location.Geofence.GEOFENCE_TRANSITION_EXIT) return
    // 围栏回调只能作为“线索”：必须校验 triggeringLocation 的新鲜度与方向。
    val location = geofenceLocation(intent) ?: return
    if (LocationSupport.ageMs(location) > GEOFENCE_MAX_AGE_MS) return
    if (LocationSupport.presence(target, location, GEOFENCE_MAX_AGE_MS) != Presence.OUTSIDE) return
    // 仍在目标 BSSID 上 => 忽略 EXIT（VPN / 多网卡 / 扫描抖动）。
    if (currentBssid() == BssidState.TARGET) return
    // 只有已武装的轮次才允许围栏影响判定。
    if (state.phase != MonitorPhase.ARMED && state.phase != MonitorPhase.WAITING_FOR_LOCATION) return
    // 把已校验过的 triggeringLocation 当作一次“新鲜事实”喂给纯核心，
    // 由 reducer 决定是否进入本轮（不在本层直接发通知）。
    lastFix = location
    enqueue(MonitorEvent.Observation(currentRadio(), currentBssid(), Presence.OUTSIDE))
    requestFix(force = true)
  }

  /**
   * 只信任 GMS 附带的 triggeringLocation；没有就当作无效回调（宁可漏一次，不可误报）。
   * 绝不把“收到 EXIT 广播”本身当成当前位置。
   */
  private fun geofenceLocation(intent: Intent): Location? {
    @Suppress("DEPRECATION")
    val direct: Location? = if (Build.VERSION.SDK_INT >= 33) {
      intent.getParcelableExtra(MonitorIntents.EXTRA_TRIGGER_LOCATION, Location::class.java)
    } else {
      intent.getParcelableExtra<Location>(MonitorIntents.EXTRA_TRIGGER_LOCATION)
    }
    if (direct != null) return direct
    return runCatching {
      com.google.android.gms.location.GeofencingEvent.fromIntent(intent)?.triggeringLocation
    }.getOrNull()
  }

  private fun handleIgnore(intent: Intent) {
    val token = intent.getStringExtra(MonitorIntents.EXTRA_ROUND)
    val eventEpoch = intent.getLongExtra(MonitorIntents.EXTRA_EPOCH, -1L)
    if (eventEpoch != -1L && eventEpoch != epoch) return
    if (token != null && token != roundToken) return
    if (state.phase != MonitorPhase.ROUND_OPEN) return
    runCatching { store.ignoreRound() }
    enqueue(MonitorEvent.IgnoreRound)
  }

  private fun handleComplete(intent: Intent) {
    val taskId = intent.getStringExtra(MonitorIntents.EXTRA_TASK_ID) ?: return
    val windowId = intent.getStringExtra(MonitorIntents.EXTRA_WINDOW_ID) ?: return
    val date = intent.getStringExtra(MonitorIntents.EXTRA_DATE) ?: return
    val key = runCatching { TaskOccurrenceKey(taskId, windowId, LocalDate.parse(date)) }.getOrNull() ?: return
    val now = LocalDateTime.now()
    // 广播可能已经先写过一次（幂等）；这里只负责刷新通知与内存状态。
    if (!runCatching { store.complete(key, now) }.getOrDefault(false)) return
    val remaining = runCatching { store.remaining(now) }.getOrDefault(emptyList())
    if (remaining.isEmpty()) {
      enqueue(MonitorEvent.CompleteAllCurrent)
      closeRoundNow()
    } else {
      refreshReminderContent(remaining.map {
        com.openminis.leavehome.data.ReminderOccurrence(it.key, it.title, it.start, it.end, false)
      })
    }
    publishStatus()
  }

  private fun handleStopRequested() {
    MonitoringAccess.clearNote(this)
    closeRoundNow()
    wifi?.stop()
    wifi = null
    runCatching { GeofenceSupport.unregister(this) }
    resetStability()
    MonitoringAccess.saveStatus(this, STATUS_STOPPED)
    _status.value = STATUS_STOPPED
    stopSelf()
  }

  // ---------------------------------------------------------------- 采样

  private fun currentRadio(): RadioState = runCatching { WifiSnapshot.radioState(this) }.getOrDefault(RadioState.UNKNOWN)

  private fun currentBssid(): BssidState = wifi?.snapshot()?.second ?: BssidState.UNKNOWN

  private fun requestFix(force: Boolean = false) {
    val target = profile ?: return
    if (fixInFlight) {
      // 断线等强需求不能被一次“正在进行”的旧请求吞掉：排一次补取。
      if (force) fixQueued = true
      return
    }
    val now = SystemClock.elapsedRealtime()
    if (!force && now - lastFixRequestElapsed < FIX_MIN_INTERVAL_MS) return
    fixInFlight = true
    lastFixRequestElapsed = now
    val executor = ContextCompat.getMainExecutor(this)
    val requestGeneration = fixGeneration
    LocationSupport.currentWithTimeout(this, executor, LocationSupport.FIX_TIMEOUT_MS) { location ->
      handler.post {
        if (stopped.get() || requestGeneration != fixGeneration || target != profile) return@post
        fixInFlight = false
        if (location != null) lastFix = location
        if (state.phase != MonitorPhase.BLOCKED) {
          val presence = LocationSupport.presence(target, lastFix)
          enqueue(MonitorEvent.Observation(currentRadio(), currentBssid(), presence))
        }
        if (fixQueued) {
          fixQueued = false
          requestFix(force = true)
        }
      }
    }
  }

  private fun checkProfileChange() {
    val current = profiles.load()
    val signature = current?.signature
    if (signature == profileSignature && current?.bssid == profile?.bssid) return
    // 家变了：旧轮次/旧围栏/旧定位全部作废，重新走“在家稳定 2 分钟”。
    epoch = MonitoringAccess.newEpoch(this)
    closeRoundNow()
    profile = current
    profileSignature = signature
    lastFix = null
    fixGeneration++
    fixInFlight = false
    fixQueued = false
    resetStability()
    cancelGeofence()
    geofenceBlocked = false
    state = MonitorState()
    wifi?.updateTarget(current?.bssid)
    if (current == null) {
      MonitoringAccess.saveNote(this, "家庭档案已清除，监测停止")
      enqueue(MonitorEvent.MonitoringUnavailable)
    } else {
      enqueue(MonitorEvent.ConfigChanged(enabledCount()))
      enqueue(MonitorEvent.NetworkSnapshot(currentRadio(), currentBssid()))
      requestFix(force = true)
    }
  }

  private fun enabledCount(): Int = runCatching {
    tasks.load().count { it.enabled && it.title.isNotBlank() }
  }.getOrDefault(0)

  /** 任务数据是否可读（读不出来时不得当成“没有任务”）。 */
  private fun tasksReadable(): Boolean = runCatching { tasks.load() }.isSuccess

  // ---------------------------------------------------------------- 状态输出

  private fun publishStatus() {
    val text = statusText()
    _status.value = text
    MonitoringAccess.saveStatus(this, text)
    if (foregroundStarted) {
      runCatching {
        getSystemService(NotificationManager::class.java)?.notify(
          MonitorIntents.NOTIFICATION_SERVICE_ID,
          NotificationHelper.buildServiceNotification(this, text),
        )
      }
    }
  }

  private fun statusText(): String = when (state.phase) {
    // 条件不满足时 reducer 可能停在 STOPPED：此时必须显示真实原因，不能伪装成“没任务”。
    MonitorPhase.STOPPED -> MonitoringAccess.note(this)?.let { "已暂停：$it" }
      ?: if (state.enabledTaskCount == 0) "未监测：没有启用的任务" else STATUS_STOPPED
    MonitorPhase.UNARMED -> "监测中：等待回到家中 Wi-Fi"
    MonitorPhase.STABILIZING -> {
      val left = if (stableSinceElapsed == 0L) 0L else {
        ((STABILITY_REQUIRED_MS - (SystemClock.elapsedRealtime() - stableSinceElapsed)) / 1000L).coerceAtLeast(0L)
      }
      "监测中：正在确认在家（约 $left 秒）"
    }
    MonitorPhase.ARMED -> "已武装：离开家会提醒当前待办"
    MonitorPhase.WAITING_FOR_LOCATION -> "已离开家中 Wi-Fi，正在确认位置"
    MonitorPhase.ROUND_OPEN -> when {
      runCatching { store.currentRoundToken() }.getOrNull() == null -> "本轮已结束（回家后会重新武装）"
      runCatching { store.isRoundIgnored() }.getOrDefault(false) -> "本轮已忽略（回家后会重新武装）"
      else -> "已提醒：有离家待办"
    }
    MonitorPhase.BLOCKED -> MonitoringAccess.note(this)?.let { "已暂停：$it" } ?: when (state.blockReason) {
      com.openminis.leavehome.data.BlockReason.UNKNOWN_NETWORK -> "已暂停：无法判断当前 Wi-Fi 网络"
      com.openminis.leavehome.data.BlockReason.MONITORING_UNAVAILABLE -> "已暂停：监测条件不满足"
      com.openminis.leavehome.data.BlockReason.NONE -> "已暂停"
    }
  }

  companion object {
    const val STABILITY_REQUIRED_MS = 120_000L
    private const val STABILITY_TICK_MS = 15_000L
    private const val STABILITY_FIX_INTERVAL_MS = 45_000L
    private const val STABILITY_MAX_AGE_MS = 120_000L
    private const val FOLLOW_UP_MAX_AGE_MS = 180_000L
    private const val GEOFENCE_MAX_AGE_MS = 120_000L
    private const val FIX_MIN_INTERVAL_MS = 20_000L
    private const val REVIEW_INTERVAL_MS = 60_000L

    const val STATUS_IDLE = "未启动"
    const val STATUS_STOPPED = "未运行"
    const val STATUS_BLOCKED = "已暂停"

    private val _status = MutableStateFlow(STATUS_IDLE)
    val status: StateFlow<String> = _status.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    /** 冷启动时读取上一次持久化的状态文本（StateFlow 尚未被服务写入时用）。 */
    fun lastKnownStatus(context: Context): String = MonitoringAccess.lastStatus(context)

    /** UI/boot 安全入口：条件不满足时只记录原因，绝不抛出、不静默声称在运行。 */
    fun start(context: Context, reason: String): Boolean {
      val app = context.applicationContext
      val problems = runCatching { MonitoringAccess.hardProblems(app) }.getOrDefault(listOf("状态读取失败"))
      if (problems.isNotEmpty()) {
        MonitoringAccess.saveNote(app, problems.joinToString("；"))
        _status.value = "已暂停：${problems.first()}"
        MonitoringAccess.saveStatus(app, _status.value)
        return false
      }
      return try {
        val intent = Intent(app, MonitorForegroundService::class.java).apply {
          action = MonitorIntents.ACTION_RECONCILE
          putExtra(MonitorIntents.EXTRA_REASON, reason)
        }
        ContextCompat.startForegroundService(app, intent)
        true
      } catch (e: Throwable) {
        // 后台启动被拒 / 权限不足 / 前台类型不允许：记录明确原因，不崩溃。
        val note = when {
          e is SecurityException -> "系统拒绝后台启动监测（权限不足）"
          e.javaClass.simpleName.contains("ForegroundServiceStartNotAllowed") ->
            "系统限制后台启动监测，请打开应用重试"
          else -> "启动监测失败：${e.javaClass.simpleName}"
        }
        MonitoringAccess.saveNote(app, note)
        _status.value = "已暂停：$note"
        MonitoringAccess.saveStatus(app, _status.value)
        false
      }
    }

    /** UI 主入口：条件不满足时记录原因；已在运行时让服务自行收敛。 */
    fun reconcile(context: Context) {
      val app = context.applicationContext
      val problems = runCatching { MonitoringAccess.hardProblems(app) }.getOrDefault(emptyList())
      if (problems.isNotEmpty()) {
        MonitoringAccess.saveNote(app, problems.joinToString("；").ifBlank { "监测条件不满足" })
        _status.value = "已暂停：${problems.firstOrNull() ?: "监测条件不满足"}"
        MonitoringAccess.saveStatus(app, _status.value)
        if (_serviceRunning.value) {
          runCatching {
            app.startService(Intent(app, MonitorForegroundService::class.java).apply {
              action = MonitorIntents.ACTION_RECONCILE
            })
          }
        }
        return
      }
      // 没有启用的任务：不需要前台服务（也不该显示“运行中”）。
      val hasTasks = runCatching {
        TaskStore(app).load().any { it.enabled && it.title.isNotBlank() }
      }.getOrDefault(false)
      if (!hasTasks) {
        MonitoringAccess.clearNote(app)
        MonitoringAccess.saveStatus(app, "未监测：没有启用的任务")
        _status.value = "未监测：没有启用的任务"
        if (_serviceRunning.value) {
          runCatching {
            app.startService(Intent(app, MonitorForegroundService::class.java).apply {
              action = MonitorIntents.ACTION_STOP
            })
          }
        }
        return
      }
      start(app, "reconcile")
    }

    /** 立即重新采样（UI 保存档案后调用，会检测 profile 变化并重设 epoch）。 */
    fun refresh(context: Context) {
      val app = context.applicationContext
      if (!_serviceRunning.value) {
        reconcile(app)
        return
      }
      runCatching {
        app.startService(Intent(app, MonitorForegroundService::class.java).apply {
          action = MonitorIntents.ACTION_REFRESH
        })
      }
    }

    /** 忽略本轮（UI 入口）：只影响当前轮，保留完成入口。 */
    fun ignore(context: Context) {
      val app = context.applicationContext
      if (_serviceRunning.value) {
        runCatching {
          app.startService(Intent(app, MonitorForegroundService::class.java).apply {
            action = MonitorIntents.ACTION_IGNORE
            putExtra(MonitorIntents.EXTRA_EPOCH, -1L)
          })
        }
        return
      }
      runCatching { OccurrenceStore(app).ignoreRound() }
      runCatching {
        app.getSystemService(NotificationManager::class.java)
          ?.cancel(MonitorIntents.NOTIFICATION_REMINDER_ID)
      }
    }

    /** UI 勾选完成：只写本地状态，不发通知；条件不满足（不在本轮/已过期/任务被停用）返回 false。 */
    fun complete(context: Context, key: TaskOccurrenceKey): Boolean {
      val app = context.applicationContext
      val store = OccurrenceStore(app)
      val now = LocalDateTime.now()
      val ok = runCatching { store.complete(key, now) }.getOrDefault(false)
      if (!ok) return false
      val remaining = runCatching { store.remaining(now) }.getOrDefault(emptyList())
      if (remaining.isEmpty()) {
        runCatching {
          app.getSystemService(NotificationManager::class.java)
            ?.cancel(MonitorIntents.NOTIFICATION_REMINDER_ID)
        }
      }
      if (_serviceRunning.value) {
        runCatching {
          app.startService(Intent(app, MonitorForegroundService::class.java).apply {
            action = MonitorIntents.ACTION_REFRESH
          })
        }
      }
      return true
    }

    fun stop(context: Context) {
      val app = context.applicationContext
      if (!_serviceRunning.value) {
        MonitoringAccess.clearNote(app)
        MonitoringAccess.saveStatus(app, STATUS_STOPPED)
        _status.value = STATUS_STOPPED
        runCatching { OccurrenceStore(app).closeRound() }
        runCatching {
          app.getSystemService(NotificationManager::class.java)
            ?.cancel(MonitorIntents.NOTIFICATION_REMINDER_ID)
        }
        return
      }
      runCatching {
        app.startService(Intent(app, MonitorForegroundService::class.java).apply {
          action = MonitorIntents.ACTION_STOP
        })
      }
    }
  }
}
