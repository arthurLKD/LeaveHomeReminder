// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorStateMachineTest {
  private val home = MonitorState(phase = MonitorPhase.UNARMED, radio = RadioState.ON,
    bssid = BssidState.TARGET, presence = Presence.HOME, enabledTaskCount = 1)
  private val armed = home.copy(phase = MonitorPhase.ARMED)
  private val outside = armed.copy(bssid = BssidState.NOT_TARGET, presence = Presence.OUTSIDE)

  private fun step(state: MonitorState, event: MonitorEvent) = MonitorReducer.reduce(state, event)
  private fun network(radio: RadioState, bssid: BssidState) = MonitorEvent.NetworkSnapshot(radio, bssid)
  private fun openRound() = step(outside, MonitorEvent.GeofenceExit).state
  private fun assertQuiet(result: Reduction) {
    assertFalse(result.effects.contains(MonitorEffect.PostReminder))
    assertFalse(result.effects.contains(MonitorEffect.PostFollowUp))
  }
  private fun assertCancelled(result: Reduction) {
    assertTrue(result.effects.containsAll(listOf(MonitorEffect.CancelReminder,
      MonitorEffect.CancelGeofence, MonitorEffect.ResetHomeStability)))
    assertQuiet(result)
  }

  @Test fun freshServiceStartsStoppedAndCannotRestoreAnOldArm() {
    val initial = MonitorState()
    assertEquals(MonitorPhase.STOPPED, initial.phase)
    val enabled = step(initial, MonitorEvent.ConfigChanged(1))
    assertEquals(MonitorPhase.UNARMED, enabled.state.phase)
    assertTrue(MonitorEffect.StartMonitoring in enabled.effects)
    assertFalse(MonitorEffect.RegisterOrRefreshGeofence in enabled.effects)
    assertQuiet(step(enabled.state, MonitorEvent.GeofenceExit))
    assertEquals(MonitorPhase.UNARMED, step(enabled.state, MonitorEvent.StableHomeElapsed).state.phase)
  }

  @Test fun targetAndHomeAreBothRequiredToBeginStability() {
    for (radio in RadioState.entries) for (bssid in BssidState.entries) {
      for (presence in Presence.entries) {
        val state = home.copy(radio = radio, bssid = bssid)
        val result = step(state, MonitorEvent.PresenceChanged(presence))
        assertEquals(radio == RadioState.ON && bssid == BssidState.TARGET && presence == Presence.HOME,
          MonitorEffect.BeginHomeStability in result.effects)
        assertQuiet(result)
      }
    }
  }

  @Test fun stableHomeArmsAndOnlyThenRegistersBackup() {
    assertEquals(120_000L, MonitorReducer.HOME_STABILITY_MILLIS)
    val waiting = step(home, MonitorEvent.PresenceChanged(Presence.HOME))
    assertEquals(MonitorPhase.STABILIZING, waiting.state.phase)
    assertFalse(MonitorEffect.RegisterOrRefreshGeofence in waiting.effects)
    val ready = step(waiting.state, MonitorEvent.StableHomeElapsed)
    assertEquals(MonitorPhase.ARMED, ready.state.phase)
    assertTrue(MonitorEffect.RegisterOrRefreshGeofence in ready.effects)
    assertQuiet(ready)
  }

  @Test fun repeatedHomeSignalsDoNotRestartStabilityTimer() {
    val waiting = step(home, MonitorEvent.PresenceChanged(Presence.HOME)).state
    val duplicate = step(waiting, network(RadioState.ON, BssidState.TARGET))
    assertEquals(waiting, duplicate.state)
    assertTrue(duplicate.effects.isEmpty())
    assertTrue(step(waiting, MonitorEvent.PresenceChanged(Presence.HOME)).effects.isEmpty())
  }

  @Test fun anyPresenceInterruptionResetsStabilityAndRejectsElapsed() {
    val waiting = step(home, MonitorEvent.PresenceChanged(Presence.HOME)).state
    for (presence in listOf(Presence.UNKNOWN, Presence.OUTSIDE)) {
      val interrupted = step(waiting, MonitorEvent.PresenceChanged(presence))
      assertEquals(MonitorPhase.UNARMED, interrupted.state.phase)
      assertTrue(MonitorEffect.ResetHomeStability in interrupted.effects)
      assertTrue(interrupted.state.stabilityGeneration > waiting.stabilityGeneration)
      assertEquals(MonitorPhase.UNARMED,
        step(interrupted.state, MonitorEvent.StableHomeElapsed).state.phase)
    }
  }

  @Test fun connectionLossResetsStabilityAndLateTimerCannotArm() {
    val waiting = step(home, MonitorEvent.PresenceChanged(Presence.HOME)).state
    val interrupted = step(waiting, network(RadioState.ON, BssidState.NOT_TARGET))
    assertEquals(MonitorPhase.UNARMED, interrupted.state.phase)
    assertTrue(MonitorEffect.ResetHomeStability in interrupted.effects)
    assertEquals(MonitorPhase.UNARMED,
      step(interrupted.state, MonitorEvent.StableHomeElapsed).state.phase)
  }

  @Test fun olderTimerCannotArmAReplacementStabilityPeriod() {
    val first = step(home, MonitorEvent.PresenceChanged(Presence.HOME)).state
    val interrupted = step(first, MonitorEvent.PresenceChanged(Presence.UNKNOWN)).state
    val second = step(interrupted, MonitorEvent.PresenceChanged(Presence.HOME)).state
    val late = MonitorReducer.reduce(second, MonitorEvent.StableHomeElapsed, first.stabilityGeneration)
    assertEquals(second, late.state)
    assertTrue(late.effects.isEmpty())
    val current = MonitorReducer.reduce(second, MonitorEvent.StableHomeElapsed, second.stabilityGeneration)
    assertEquals(MonitorPhase.ARMED, current.state.phase)
  }

  @Test fun duplicateElapsedCannotResetOrRepeatAnEstablishedArm() {
    val first = step(home, MonitorEvent.PresenceChanged(Presence.HOME)).state
    val ready = step(first, MonitorEvent.StableHomeElapsed).state
    val duplicate = step(ready, MonitorEvent.StableHomeElapsed)
    assertEquals(ready, duplicate.state)
    assertTrue(duplicate.effects.isEmpty())
  }

  @Test fun wifiLossWhileHomeDoesNotNotifyAndOutsideLaterDoes() {
    val loss = step(armed, network(RadioState.ON, BssidState.NOT_TARGET))
    assertEquals(MonitorPhase.ARMED, loss.state.phase)
    assertQuiet(loss)
    val exit = step(loss.state, MonitorEvent.PresenceChanged(Presence.OUTSIDE))
    assertEquals(MonitorPhase.ROUND_OPEN, exit.state.phase)
    assertTrue(MonitorEffect.PostReminder in exit.effects)
  }

  @Test fun locationUnknownWaitsAndOnlyOutsideOpensRound() {
    val unknown = step(armed, MonitorEvent.PresenceChanged(Presence.UNKNOWN)).state
    val loss = step(unknown, network(RadioState.ON, BssidState.NOT_TARGET))
    assertEquals(MonitorPhase.WAITING_FOR_LOCATION, loss.state.phase)
    assertQuiet(loss)
    assertQuiet(step(loss.state, MonitorEvent.PresenceChanged(Presence.UNKNOWN)))
    val exit = step(loss.state, MonitorEvent.PresenceChanged(Presence.OUTSIDE))
    assertEquals(MonitorPhase.ROUND_OPEN, exit.state.phase)
    assertTrue(MonitorEffect.PostReminder in exit.effects)
  }

  @Test fun homeLocationResolvesWaitingWithoutNotification() {
    val waiting = outside.copy(phase = MonitorPhase.WAITING_FOR_LOCATION, presence = Presence.UNKNOWN)
    val result = step(waiting, MonitorEvent.PresenceChanged(Presence.HOME))
    assertEquals(MonitorPhase.ARMED, result.state.phase)
    assertQuiet(result)
  }

  @Test fun outsideCannotNotifyWhenTargetIsStillConnected() {
    val result = step(armed, MonitorEvent.PresenceChanged(Presence.OUTSIDE))
    assertEquals(MonitorPhase.ARMED, result.state.phase)
    assertQuiet(result)
    assertQuiet(step(result.state, MonitorEvent.GeofenceExit))
    val disconnected = step(result.state, network(RadioState.ON, BssidState.NOT_TARGET))
    assertTrue(MonitorEffect.PostReminder in disconnected.effects)
  }

  @Test fun repeatedDepartureSignalsPostExactlyOneReminderForRound() {
    var state = openRound()
    assertEquals(1L, state.roundId)
    val events = listOf(network(RadioState.ON, BssidState.NOT_TARGET),
      MonitorEvent.PresenceChanged(Presence.OUTSIDE), MonitorEvent.GeofenceExit,
      MonitorEvent.StableHomeElapsed, MonitorEvent.ConfigChanged(2))
    repeat(3) {
      for (event in events) {
        val result = step(state, event)
        assertQuiet(result)
        assertEquals(1L, result.state.roundId)
        assertEquals(MonitorPhase.ROUND_OPEN, result.state.phase)
        state = result.state
      }
    }
  }

  @Test fun geofenceNeedsAnArmAndDoesNotInventOutsideEvidence() {
    for (phase in MonitorPhase.entries.filter { it !in listOf(MonitorPhase.ARMED,
      MonitorPhase.WAITING_FOR_LOCATION) }) {
      assertQuiet(step(outside.copy(phase = phase), MonitorEvent.GeofenceExit))
    }
    for (presence in listOf(Presence.HOME, Presence.UNKNOWN)) {
      assertQuiet(step(outside.copy(presence = presence), MonitorEvent.GeofenceExit))
    }
    for (bssid in listOf(BssidState.TARGET, BssidState.UNKNOWN)) {
      assertQuiet(step(outside.copy(bssid = bssid), MonitorEvent.GeofenceExit))
    }
    assertTrue(MonitorEffect.PostReminder in step(outside, MonitorEvent.GeofenceExit).effects)
  }

  @Test fun unknownNetworkBlocksAndRevokesAllArmedBackup() {
    for ((radio, bssid) in listOf(RadioState.UNKNOWN to BssidState.NOT_TARGET,
      RadioState.ON to BssidState.UNKNOWN)) {
      val result = step(outside, network(radio, bssid))
      assertEquals(MonitorPhase.BLOCKED, result.state.phase)
      assertCancelled(result)
      assertQuiet(step(result.state, MonitorEvent.GeofenceExit))
      assertQuiet(step(result.state, MonitorEvent.PresenceChanged(Presence.OUTSIDE)))
      assertTrue(step(result.state, network(radio, bssid)).effects.isEmpty())
    }
  }

  @Test fun knownNetworkLeavesUnknownBlockOnlyAtUnarmed() {
    val blocked = step(armed, network(RadioState.UNKNOWN, BssidState.UNKNOWN)).state
    assertEquals(BlockReason.UNKNOWN_NETWORK, blocked.blockReason)
    val recovered = step(blocked, network(RadioState.ON, BssidState.TARGET))
    assertEquals(MonitorPhase.UNARMED, recovered.state.phase)
    assertEquals(Presence.UNKNOWN, recovered.state.presence)
    assertEquals(BlockReason.NONE, recovered.state.blockReason)
    assertTrue(MonitorEffect.ResetHomeStability in recovered.effects)
    assertFalse(MonitorEffect.BeginHomeStability in recovered.effects)
    assertQuiet(recovered)
    assertQuiet(step(recovered.state, MonitorEvent.StableHomeElapsed))
    val dwelling = step(recovered.state, MonitorEvent.PresenceChanged(Presence.HOME))
    assertEquals(MonitorPhase.STABILIZING, dwelling.state.phase)
    assertEquals(MonitorPhase.ARMED, step(dwelling.state, MonitorEvent.StableHomeElapsed).state.phase)
  }

  @Test fun blockedStateCannotBeBypassedByHomeOrNetworkSignals() {
    val blocked = step(armed, MonitorEvent.MonitoringUnavailable).state
    assertEquals(BlockReason.MONITORING_UNAVAILABLE, blocked.blockReason)
    val homeSignal = step(blocked, MonitorEvent.PresenceChanged(Presence.HOME))
    val connected = step(homeSignal.state, network(RadioState.ON, BssidState.TARGET))
    assertEquals(MonitorPhase.BLOCKED, connected.state.phase)
    assertTrue(connected.effects.isEmpty())
    assertEquals(MonitorPhase.BLOCKED,
      step(connected.state, MonitorEvent.StableHomeElapsed).state.phase)
  }

  @Test fun restoredMonitoringNeedsFreshSignalsAndFullStability() {
    val blocked = step(armed, MonitorEvent.MonitoringUnavailable)
    assertCancelled(blocked)
    val restored = step(blocked.state, MonitorEvent.MonitoringRestored)
    assertEquals(MonitorPhase.UNARMED, restored.state.phase)
    assertEquals(Presence.UNKNOWN, restored.state.presence)
    assertEquals(BssidState.UNKNOWN, restored.state.bssid)
    assertFalse(MonitorEffect.RegisterOrRefreshGeofence in restored.effects)
    val networkOnly = step(restored.state, network(RadioState.ON, BssidState.TARGET))
    assertEquals(MonitorPhase.UNARMED, networkOnly.state.phase)
    val dwelling = step(networkOnly.state, MonitorEvent.PresenceChanged(Presence.HOME))
    assertEquals(MonitorPhase.STABILIZING, dwelling.state.phase)
    assertEquals(MonitorPhase.ARMED, step(dwelling.state, MonitorEvent.StableHomeElapsed).state.phase)
  }

  @Test fun repeatedRestoredEventDoesNotEraseAnOpenRoundOrArm() {
    for (state in listOf(armed, openRound(), home)) {
      val result = step(state, MonitorEvent.MonitoringRestored)
      assertEquals(state, result.state)
      assertTrue(result.effects.isEmpty())
    }
  }

  @Test fun radioOffSilentlyCancelsStabilityArmWaitingAndRound() {
    for (phase in listOf(MonitorPhase.STABILIZING, MonitorPhase.ARMED,
      MonitorPhase.WAITING_FOR_LOCATION, MonitorPhase.ROUND_OPEN)) {
      val state = outside.copy(phase = phase, reminderPosted = phase == MonitorPhase.ROUND_OPEN)
      val off = step(state, network(RadioState.OFF, BssidState.TARGET))
      assertEquals(MonitorPhase.UNARMED, off.state.phase)
      assertEquals(Presence.UNKNOWN, off.state.presence)
      assertFalse(off.state.reminderPosted)
      assertCancelled(off)
      assertQuiet(step(off.state, MonitorEvent.GeofenceExit))
      assertQuiet(step(off.state, MonitorEvent.FollowUpElapsed))
      assertEquals(MonitorPhase.UNARMED, step(off.state, MonitorEvent.StableHomeElapsed).state.phase)
    }
  }

  @Test fun turningRadioBackOnOutsideCannotReviveCancelledRound() {
    for (phase in listOf(MonitorPhase.UNARMED, MonitorPhase.BLOCKED)) {
      val off = step(openRound(), network(RadioState.OFF, BssidState.UNKNOWN)).state
      val outsideSignal = step(off.copy(phase = phase), MonitorEvent.PresenceChanged(Presence.OUTSIDE)).state
      val on = step(outsideSignal, network(RadioState.ON, BssidState.NOT_TARGET))
      assertEquals(MonitorPhase.UNARMED, on.state.phase)
      assertQuiet(on)
      assertQuiet(step(on.state, MonitorEvent.GeofenceExit))
      assertQuiet(step(on.state, MonitorEvent.FollowUpElapsed))
    }
  }

  @Test fun returningHomeClosesRoundAndRequiresANewDwellBeforeDeparture() {
    val open = openRound()
    val reconnected = step(open, network(RadioState.ON, BssidState.TARGET))
    assertEquals(MonitorPhase.ROUND_OPEN, reconnected.state.phase)
    val homeAgain = step(reconnected.state, MonitorEvent.PresenceChanged(Presence.HOME))
    assertEquals(MonitorPhase.STABILIZING, homeAgain.state.phase)
    assertFalse(homeAgain.state.reminderPosted)
    assertTrue(MonitorEffect.CancelReminder in homeAgain.effects)
    assertQuiet(step(homeAgain.state, MonitorEvent.FollowUpElapsed))
    val interrupted = step(homeAgain.state, network(RadioState.ON, BssidState.NOT_TARGET))
    assertEquals(MonitorPhase.UNARMED, interrupted.state.phase)
    assertQuiet(step(interrupted.state, MonitorEvent.PresenceChanged(Presence.OUTSIDE)))
  }

  @Test fun ignoreDismissesOnlyThisRoundAndNextArmCanNotifyAgain() {
    val first = openRound()
    val ignored = step(first, MonitorEvent.IgnoreRound)
    assertTrue(ignored.state.ignored)
    assertFalse(ignored.state.reminderPosted)
    assertTrue(MonitorEffect.CancelReminder in ignored.effects)
    assertQuiet(step(ignored.state, MonitorEvent.GeofenceExit))
    assertQuiet(step(ignored.state, MonitorEvent.FollowUpElapsed))
    assertTrue(step(ignored.state, MonitorEvent.IgnoreRound).effects.isEmpty())
    val homeLocation = step(ignored.state, MonitorEvent.PresenceChanged(Presence.HOME)).state
    val dwelling = step(homeLocation, network(RadioState.ON, BssidState.TARGET)).state
    val nextArm = step(dwelling, MonitorEvent.StableHomeElapsed).state
    assertFalse(nextArm.ignored)
    val loss = step(nextArm, network(RadioState.ON, BssidState.NOT_TARGET)).state
    val second = step(loss, MonitorEvent.PresenceChanged(Presence.OUTSIDE))
    assertEquals(2L, second.state.roundId)
    assertTrue(MonitorEffect.PostReminder in second.effects)
  }

  @Test fun completedRoundCancelsNotificationAndCannotFollowUpOrRepost() {
    val result = step(openRound(), MonitorEvent.CompleteAllCurrent)
    assertFalse(result.state.reminderPosted)
    assertTrue(result.state.followUpClaimed)
    assertTrue(MonitorEffect.CancelReminder in result.effects)
    for (event in listOf(MonitorEvent.FollowUpElapsed, MonitorEvent.GeofenceExit,
      MonitorEvent.PresenceChanged(Presence.OUTSIDE))) assertQuiet(step(result.state, event))
    assertTrue(step(result.state, MonitorEvent.CompleteAllCurrent).effects.isEmpty())
  }

  @Test fun followUpIsClaimedAtMostOnce() {
    val open = openRound()
    val followUp = step(open, MonitorEvent.FollowUpElapsed)
    assertTrue(followUp.state.followUpClaimed)
    assertEquals(listOf(MonitorEffect.PostFollowUp), followUp.effects)
    assertTrue(step(followUp.state, MonitorEvent.FollowUpElapsed).effects.isEmpty())
    assertQuiet(step(followUp.state, network(RadioState.ON, BssidState.NOT_TARGET)))
  }

  @Test fun followUpRequiresAllLiveConditionsAndAnUnconsumedInitialPost() {
    val open = openRound()
    val invalid = listOf(open.copy(reminderPosted = false), open.copy(ignored = true),
      open.copy(followUpClaimed = true), open.copy(enabledTaskCount = 0)) +
      RadioState.entries.filter { it != RadioState.ON }.map { open.copy(radio = it) } +
      BssidState.entries.filter { it != BssidState.NOT_TARGET }.map { open.copy(bssid = it) } +
      Presence.entries.filter { it != Presence.OUTSIDE }.map { open.copy(presence = it) } +
      MonitorPhase.entries.filter { it != MonitorPhase.ROUND_OPEN }.map { open.copy(phase = it) }
    for (state in invalid) {
      val result = step(state, MonitorEvent.FollowUpElapsed)
      assertQuiet(result)
      assertEquals(state, result.state)
    }
  }

  @Test fun temporarilyUnknownLocationDoesNotConsumeTheOnlyFollowUp() {
    val unknown = step(openRound(), MonitorEvent.PresenceChanged(Presence.UNKNOWN)).state
    val waiting = step(unknown, MonitorEvent.FollowUpElapsed)
    assertFalse(waiting.state.followUpClaimed)
    assertQuiet(waiting)
    val confirmed = step(waiting.state, MonitorEvent.PresenceChanged(Presence.OUTSIDE)).state
    assertTrue(MonitorEffect.PostFollowUp in step(confirmed, MonitorEvent.FollowUpElapsed).effects)
  }

  @Test fun disablingEveryTaskStopsAndCancelsAllWork() {
    val stopped = step(openRound(), MonitorEvent.ConfigChanged(0))
    assertEquals(MonitorPhase.STOPPED, stopped.state.phase)
    assertEquals(0, stopped.state.enabledTaskCount)
    assertFalse(stopped.state.reminderPosted)
    assertCancelled(stopped)
    assertTrue(MonitorEffect.StopMonitoring in stopped.effects)
    var state = stopped.state
    for (event in listOf(MonitorEvent.MonitoringRestored, MonitorEvent.MonitoringUnavailable,
      MonitorEvent.PresenceChanged(Presence.HOME), network(RadioState.ON, BssidState.TARGET),
      MonitorEvent.StableHomeElapsed, MonitorEvent.GeofenceExit, MonitorEvent.FollowUpElapsed)) {
      val result = step(state, event)
      assertEquals(MonitorPhase.STOPPED, result.state.phase)
      assertFalse(MonitorEffect.StartMonitoring in result.effects)
      assertFalse(MonitorEffect.BeginHomeStability in result.effects)
      assertQuiet(result)
      state = result.state
    }
  }

  @Test fun atomicHomeObservationCannotCombineDisconnectWithStaleOutside() {
    val staleOutside = armed.copy(presence = Presence.OUTSIDE)
    val result = step(staleOutside, MonitorEvent.Observation(RadioState.ON, BssidState.NOT_TARGET, Presence.HOME))
    assertQuiet(result)
    assertEquals(MonitorPhase.ARMED, result.state.phase)
    assertEquals(Presence.HOME, result.state.presence)
  }

  @Test fun atomicOutsideObservationStillHonorsRadioOffAndTargetPriority() {
    for ((radio, bssid) in listOf(RadioState.OFF to BssidState.NOT_TARGET, RadioState.ON to BssidState.TARGET)) {
      assertQuiet(step(armed, MonitorEvent.Observation(radio, bssid, Presence.OUTSIDE)))
    }
    val result = step(armed, MonitorEvent.Observation(RadioState.ON, BssidState.NOT_TARGET, Presence.OUTSIDE))
    assertTrue(MonitorEffect.PostReminder in result.effects)
  }

  @Test fun atomicUnknownObservationResetsHomeDwellWithoutArming() {
    val waiting = step(home, MonitorEvent.PresenceChanged(Presence.HOME)).state
    val result = step(waiting, MonitorEvent.Observation(RadioState.ON, BssidState.TARGET, Presence.UNKNOWN))
    assertEquals(MonitorPhase.UNARMED, result.state.phase)
    assertTrue(MonitorEffect.ResetHomeStability in result.effects)
    assertQuiet(step(result.state, MonitorEvent.StableHomeElapsed))
  }

  @Test fun negativeCountIsClampedAndReenablingCannotReuseCachedHome() {
    val stopped = step(armed, MonitorEvent.ConfigChanged(-1)).state
    assertEquals(0, stopped.enabledTaskCount)
    val enabled = step(stopped, MonitorEvent.ConfigChanged(1))
    assertEquals(MonitorPhase.UNARMED, enabled.state.phase)
    assertEquals(Presence.UNKNOWN, enabled.state.presence)
    assertEquals(BssidState.UNKNOWN, enabled.state.bssid)
    assertFalse(MonitorEffect.BeginHomeStability in enabled.effects)
    assertQuiet(step(enabled.state, MonitorEvent.StableHomeElapsed))
  }
}
