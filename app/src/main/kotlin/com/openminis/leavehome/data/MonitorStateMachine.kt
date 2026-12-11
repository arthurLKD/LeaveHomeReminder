// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

enum class RadioState { ON, OFF, UNKNOWN }
enum class BssidState { TARGET, NOT_TARGET, UNKNOWN }
enum class Presence { HOME, OUTSIDE, UNKNOWN }
enum class MonitorPhase { STOPPED, UNARMED, STABILIZING, ARMED, WAITING_FOR_LOCATION, ROUND_OPEN, BLOCKED }
enum class BlockReason { NONE, UNKNOWN_NETWORK, MONITORING_UNAVAILABLE }

data class MonitorState(
  val phase: MonitorPhase = MonitorPhase.STOPPED,
  val radio: RadioState = RadioState.UNKNOWN,
  val bssid: BssidState = BssidState.UNKNOWN,
  val presence: Presence = Presence.UNKNOWN,
  val roundId: Long = 0,
  val reminderPosted: Boolean = false,
  val ignored: Boolean = false,
  val followUpClaimed: Boolean = false,
  val enabledTaskCount: Int = 0,
  /** Capture this when BeginHomeStability is emitted; never persist an armed state. */
  val stabilityGeneration: Long = 0,
  /** [BlockReason.NONE] whenever phase is not BLOCKED. */
  val blockReason: BlockReason = BlockReason.NONE,
  /** True only after ConfigChanged(0), so later signals cannot revive a stopped service. */
  val stoppedByConfig: Boolean = false,
)

sealed interface MonitorEvent {
  data class ConfigChanged(val enabledTaskCount: Int) : MonitorEvent
  data class NetworkSnapshot(val radio: RadioState, val bssid: BssidState) : MonitorEvent
  data class PresenceChanged(val presence: Presence) : MonitorEvent
  /** A single sampling decision: never combine fresh Wi-Fi with stale position. */
  data class Observation(val radio: RadioState, val bssid: BssidState, val presence: Presence) : MonitorEvent
  data object StableHomeElapsed : MonitorEvent
  data object GeofenceExit : MonitorEvent
  data object FollowUpElapsed : MonitorEvent
  data object IgnoreRound : MonitorEvent
  data object CompleteAllCurrent : MonitorEvent
  data object MonitoringUnavailable : MonitorEvent
  data object MonitoringRestored : MonitorEvent
}

sealed interface MonitorEffect {
  data object StartMonitoring : MonitorEffect
  data object StopMonitoring : MonitorEffect
  data object BeginHomeStability : MonitorEffect
  data object ResetHomeStability : MonitorEffect
  data object RegisterOrRefreshGeofence : MonitorEffect
  data object CancelGeofence : MonitorEffect
  data object PostReminder : MonitorEffect
  data object PostFollowUp : MonitorEffect
  data object CancelReminder : MonitorEffect
  data object ReconcileAvailability : MonitorEffect
}

data class Reduction(val state: MonitorState, val effects: List<MonitorEffect> = emptyList())

object MonitorReducer {
  const val HOME_STABILITY_MILLIS: Long = 120_000L

  /** The service owns monotonic elapsed time. Capture the generation at timer creation. */
  fun reduce(old: MonitorState, event: MonitorEvent, expectedStabilityGeneration: Long): Reduction =
    if (event == MonitorEvent.StableHomeElapsed && expectedStabilityGeneration != old.stabilityGeneration) {
      Reduction(old)
    } else reduce(old, event)

  // The original timer event remains compatible. Its caller must cancel old callbacks and
  // check elapsed time; use the generation overload to reject callbacks from an older dwell.
  fun reduce(old: MonitorState, event: MonitorEvent): Reduction = when (event) {
    is MonitorEvent.Observation -> {
      if (old.phase == MonitorPhase.STOPPED) Reduction(old)
      else reduce(old.copy(presence = event.presence), MonitorEvent.NetworkSnapshot(event.radio, event.bssid))
    }
    is MonitorEvent.ConfigChanged -> when {
      event.enabledTaskCount <= 0 -> stop(old.copy(enabledTaskCount = 0), byConfig = true)
      old.enabledTaskCount <= 0 || old.phase == MonitorPhase.STOPPED -> startFresh(
        old.copy(enabledTaskCount = event.enabledTaskCount))
      else -> Reduction(old.copy(enabledTaskCount = event.enabledTaskCount),
        listOf(MonitorEffect.ReconcileAvailability))
    }
    is MonitorEvent.NetworkSnapshot -> {
      val updated = old.copy(radio = event.radio, bssid = event.bssid)
      when {
        old.phase == MonitorPhase.STOPPED -> Reduction(old)
        updated.enabledTaskCount <= 0 -> stop(updated)
        // Repeated OFF snapshots must not keep re-cancelling an already cancelled round.
        event.radio == RadioState.OFF && old.radio == RadioState.OFF &&
          old.phase in setOf(MonitorPhase.UNARMED, MonitorPhase.BLOCKED) ->
          Reduction(updated.copy(presence = Presence.UNKNOWN))
        event.radio == RadioState.OFF -> Reduction(
          clearRound(updated, if (old.phase == MonitorPhase.BLOCKED) MonitorPhase.BLOCKED else MonitorPhase.UNARMED)
            .copy(presence = Presence.UNKNOWN,
              blockReason = if (old.phase == MonitorPhase.BLOCKED) old.blockReason else BlockReason.NONE),
          cancelAll,
        )
        // A permission block stays until restored. A network block clears only on a fresh,
        // known snapshot, and always resumes at UNARMED with no cached home evidence.
        old.phase == MonitorPhase.BLOCKED -> when {
          old.blockReason == BlockReason.MONITORING_UNAVAILABLE -> Reduction(updated)
          event.radio == RadioState.UNKNOWN || event.bssid == BssidState.UNKNOWN -> Reduction(updated)
          else -> Reduction(clearRound(updated, MonitorPhase.UNARMED)
            .copy(presence = Presence.UNKNOWN),
            listOf(MonitorEffect.ResetHomeStability, MonitorEffect.ReconcileAvailability))
        }
        event.radio == RadioState.UNKNOWN || event.bssid == BssidState.UNKNOWN ->
          block(updated, BlockReason.UNKNOWN_NETWORK)
        else -> observe(updated)
      }
    }
    is MonitorEvent.PresenceChanged -> {
      val updated = old.copy(presence = event.presence)
      when {
        old.phase == MonitorPhase.STOPPED -> Reduction(old)
        old.enabledTaskCount <= 0 -> stop(updated)
        // Radio off wins over any queued evidence until a fresh home arm.
        old.radio == RadioState.OFF && old.phase in setOf(MonitorPhase.UNARMED,
          MonitorPhase.BLOCKED) -> Reduction(updated.copy(presence = Presence.UNKNOWN))
        old.radio == RadioState.OFF -> Reduction(
          clearRound(updated, if (old.phase == MonitorPhase.BLOCKED) MonitorPhase.BLOCKED else MonitorPhase.UNARMED)
            .copy(presence = Presence.UNKNOWN,
              blockReason = if (old.phase == MonitorPhase.BLOCKED) old.blockReason else BlockReason.NONE),
          cancelAll,
        )
        old.phase == MonitorPhase.BLOCKED -> Reduction(updated)
        else -> observe(updated)
      }
    }
    MonitorEvent.StableHomeElapsed -> when {
      old.enabledTaskCount <= 0 || old.phase != MonitorPhase.STABILIZING -> Reduction(old)
      atHome(old) -> Reduction(old.copy(phase = MonitorPhase.ARMED, reminderPosted = false,
        ignored = false, followUpClaimed = false),
        listOf(MonitorEffect.RegisterOrRefreshGeofence))
      // Defensive: a timer that arrives after an unobserved interruption must not arm.
      else -> Reduction(clearRound(old, MonitorPhase.UNARMED),
        listOf(MonitorEffect.ResetHomeStability, MonitorEffect.CancelGeofence))
    }
    MonitorEvent.GeofenceExit -> if (
      old.enabledTaskCount > 0 && old.phase == MonitorPhase.ARMED &&
      old.radio == RadioState.ON && old.bssid == BssidState.NOT_TARGET
    ) observe(old) else Reduction(old)
    MonitorEvent.FollowUpElapsed -> if (
      old.enabledTaskCount > 0 && old.phase == MonitorPhase.ROUND_OPEN &&
      old.reminderPosted && !old.ignored && !old.followUpClaimed && departed(old)
    ) Reduction(old.copy(followUpClaimed = true), listOf(MonitorEffect.PostFollowUp))
      else Reduction(old)
    MonitorEvent.IgnoreRound -> if (old.phase == MonitorPhase.ROUND_OPEN && !old.ignored) {
      Reduction(old.copy(ignored = true, reminderPosted = false, followUpClaimed = true),
        listOf(MonitorEffect.CancelReminder))
    } else Reduction(old)
    MonitorEvent.CompleteAllCurrent -> if (old.phase == MonitorPhase.ROUND_OPEN && old.reminderPosted) {
      Reduction(old.copy(reminderPosted = false, followUpClaimed = true),
        listOf(MonitorEffect.CancelReminder))
    } else Reduction(old)
    MonitorEvent.MonitoringUnavailable -> when {
      // Idempotent: never bounce Reconcile -> Unavailable -> Reconcile forever.
      old.phase == MonitorPhase.BLOCKED &&
        old.blockReason == BlockReason.MONITORING_UNAVAILABLE -> Reduction(old)
      old.phase == MonitorPhase.STOPPED && old.stoppedByConfig -> Reduction(old)
      old.phase == MonitorPhase.STOPPED ->
        block(old, BlockReason.MONITORING_UNAVAILABLE, reconcile = false)
      else -> block(old, BlockReason.MONITORING_UNAVAILABLE, reconcile = true)
    }
    MonitorEvent.MonitoringRestored -> if (old.enabledTaskCount > 0 && old.phase == MonitorPhase.BLOCKED) {
      Reduction(clearRound(old, MonitorPhase.UNARMED).copy(radio = RadioState.UNKNOWN,
          bssid = BssidState.UNKNOWN, presence = Presence.UNKNOWN),
        cancelAll + MonitorEffect.StartMonitoring)
    } else Reduction(old)
  }

  private val armedPhases = setOf(MonitorPhase.ARMED, MonitorPhase.WAITING_FOR_LOCATION)
  private val cancelAll = listOf(MonitorEffect.CancelReminder, MonitorEffect.CancelGeofence,
    MonitorEffect.ResetHomeStability)

  private fun atHome(state: MonitorState): Boolean = state.radio == RadioState.ON &&
    state.bssid == BssidState.TARGET && state.presence == Presence.HOME

  private fun departed(state: MonitorState): Boolean = state.radio == RadioState.ON &&
    state.bssid == BssidState.NOT_TARGET && state.presence == Presence.OUTSIDE

  private fun clearRound(state: MonitorState, phase: MonitorPhase): MonitorState = state.copy(
    phase = phase, reminderPosted = false, ignored = false, followUpClaimed = false,
    stabilityGeneration = state.stabilityGeneration + 1, blockReason = BlockReason.NONE,
  )

  private fun startFresh(state: MonitorState): Reduction = Reduction(
    clearRound(state, MonitorPhase.UNARMED).copy(radio = RadioState.UNKNOWN,
      bssid = BssidState.UNKNOWN, presence = Presence.UNKNOWN, stoppedByConfig = false),
    listOf(MonitorEffect.ResetHomeStability, MonitorEffect.CancelGeofence,
      MonitorEffect.StartMonitoring, MonitorEffect.ReconcileAvailability),
  )

  private fun stop(state: MonitorState, byConfig: Boolean = false): Reduction = Reduction(
    clearRound(state, MonitorPhase.STOPPED).copy(enabledTaskCount = 0,
      stoppedByConfig = byConfig || state.stoppedByConfig),
    cancelAll + MonitorEffect.StopMonitoring,
  )

  private fun block(state: MonitorState, reason: BlockReason,
    reconcile: Boolean = false): Reduction = Reduction(
    clearRound(state, MonitorPhase.BLOCKED).copy(blockReason = reason),
    if (reconcile) cancelAll + MonitorEffect.ReconcileAvailability else cancelAll,
  )

  private fun observe(state: MonitorState): Reduction = when {
    state.phase == MonitorPhase.STABILIZING && !atHome(state) -> Reduction(
      clearRound(state, MonitorPhase.UNARMED),
      listOf(MonitorEffect.ResetHomeStability, MonitorEffect.CancelGeofence),
    )
    atHome(state) && state.phase in setOf(MonitorPhase.UNARMED,
      MonitorPhase.WAITING_FOR_LOCATION, MonitorPhase.ROUND_OPEN) -> Reduction(
        clearRound(state, MonitorPhase.STABILIZING),
        listOf(MonitorEffect.CancelReminder, MonitorEffect.CancelGeofence,
          MonitorEffect.ResetHomeStability, MonitorEffect.BeginHomeStability),
      )
    state.phase in armedPhases && departed(state) -> Reduction(
      state.copy(phase = MonitorPhase.ROUND_OPEN, roundId = state.roundId + 1,
        reminderPosted = true, ignored = false, followUpClaimed = false),
      listOf(MonitorEffect.CancelGeofence, MonitorEffect.PostReminder),
    )
    state.phase in armedPhases && state.radio == RadioState.ON &&
      state.bssid == BssidState.NOT_TARGET && state.presence == Presence.UNKNOWN ->
        Reduction(state.copy(phase = MonitorPhase.WAITING_FOR_LOCATION))
    state.phase == MonitorPhase.WAITING_FOR_LOCATION &&
      (state.bssid == BssidState.TARGET || state.presence == Presence.HOME) ->
        Reduction(state.copy(phase = MonitorPhase.ARMED))
    else -> Reduction(state)
  }
}
