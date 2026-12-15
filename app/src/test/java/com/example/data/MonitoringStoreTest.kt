package com.example.data

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MonitoringStoreTest {
    private lateinit var context: Context

    @Before
    fun clearPreferences() {
        context = ApplicationProvider.getApplicationContext()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 10)
        context.getSharedPreferences("lifelink_monitoring", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun simpleHomePersistsWithoutChangingSafetySettings() {
        val store = MonitoringStore(context)
        store.beginStart()
        val before = store.snapshot()
        assertFalse(store.simpleHomeEnabled)
        store.simpleHomeEnabled = true
        assertTrue(MonitoringStore(context).simpleHomeEnabled)
        assertEquals(before, store.snapshot())
        store.simpleHomeEnabled = false
        assertFalse(MonitoringStore(context).simpleHomeEnabled)
    }

    @Test
    fun aSecondContactTestDoesNotDisableAnAlreadyVerifiedLine() {
        val store = MonitoringStore(context)
        store.markTestSmsPending(1, "test:1:1")
        store.recordTestSmsResult("test:1:1", TestSmsVerificationState.SUCCESS, "sent")
        store.markTestSmsPending(2, "test:2:2")
        store.recordTestSmsResult("test:2:2", TestSmsVerificationState.FAILED, "failed")
        assertEquals(TestSmsVerificationState.FAILED, store.testSmsVerification.state)
        assertEquals(setOf(1), MonitoringStore(context).testSmsVerification.verifiedContactIds)
        assertEquals(TestSmsVerificationState.SUCCESS, store.testSmsVerification.readinessState)
        store.forgetTestContact(2)
        assertEquals(setOf(1), store.testSmsVerification.verifiedContactIds)
        store.forgetTestContact(1)
        assertEquals(TestSmsVerificationState.NOT_SENT, store.testSmsVerification.readinessState)
        store.markTestSmsPending(3, "test:3:3")
        store.recordTestSmsResult("test:3:3", TestSmsVerificationState.SUCCESS, "sent")
        store.invalidateTestSmsVerification()
        assertTrue(store.testSmsVerification.verifiedContactIds.isEmpty())
    }

    @Test
    fun directOnlyDailyCheckInCannotBeDismissedByUnlockOrAppInteraction() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(18, 1_700_000_000_000L)
        store.beginStart(due - 60_000L, elapsedRealtimeMs = 1_000L)
        assertFalse(store.dailyDirectOnly)
        store.dailyDirectOnly = true
        val restored = MonitoringStore(context)
        assertTrue(restored.dailyDirectOnly)
        restored.markDailyCheckInPrompted(due, due, 61_000L)
        val deadline = restored.deadlineMs
        assertTrue(restored.recordActivity(due + 1000, "unlock", due + 1000, 62_000L))
        assertTrue(restored.recordActivity(due + 2000, "app input", due + 2000, 63_000L))
        assertTrue(restored.deadlineMs > deadline)
        assertEquals(due, restored.dailyNextDueAtMs)
        assertEquals(due, restored.confirmDailyCheckIn(due + 3000, elapsedRealtimeMs = 64_000L))
        assertTrue(restored.dailyNextDueAtMs > due)
    }

    @Test
    fun activityAfterDailyDueConfirmsCheckInWithoutTouchingSos() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(18, 1_700_000_000_000L)
        store.beginStart(due - 60_000L, elapsedRealtimeMs = 1_000L)
        store.markDailyCheckInPrompted(due, due, 61_000L)
        val sos = store.beginSos(due + 1_000L)

        assertTrue(store.recordActivity(due + 2_000L, "unlock", due + 2_000L, 63_000L))

        assertTrue(store.dailyNextDueAtMs > due)
        assertEquals(DailyCheckInPhase.UPCOMING, store.dailyCheckInStatus(due + 2_000L).phase)
        assertEquals(sos, store.pendingSosEventMs)
        assertEquals(due + 2_000L + 12 * 60 * 60 * 1_000L, store.deadlineMs)
    }

    @Test
    fun delayedActivityBeforeDailyDueDoesNotConfirmTheCheckIn() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(18, 1_700_000_000_000L)
        store.beginStart(due - 60_000L, elapsedRealtimeMs = 1_000L)
        store.markDailyCheckInPrompted(due, due, 61_000L)
        store.recordActivity(due - 1_000L, "old steps", due + 60_000L, 121_000L)
        assertEquals(due, store.dailyNextDueAtMs)
        assertEquals(DailyCheckInPhase.DUE, store.dailyCheckInStatus(due + 60_000L, 121_000L).phase)
    }

    @Test
    fun directActivityCanConfirmDailyWhileInactivityMonitoringIsStopped() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(18, 1_700_000_000_000L)
        store.markDailyCheckInPrompted(due, due)
        assertTrue(store.recordActivity(due + 60_000L, "app input", due + 60_000L))
        assertFalse(store.desiredEnabled)
        assertTrue(store.dailyNextDueAtMs > due)
    }

    @Test
    fun responseAfterMultipleDaysSchedulesAFutureDayRatherThanAnotherOverdueDay() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(18, 1_700_000_000_000L)
        store.markDailyCheckInPrompted(due, due)
        val now = due + 3 * 24 * 60 * 60 * 1_000L
        store.confirmDailyCheckIn(now)
        assertTrue(store.dailyNextDueAtMs > now)
    }

    @Test
    fun delayedSensorActivityCannotOverwriteNewerPhoneUse() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 1_000L, elapsedRealtimeMs = 1_000L)
        assertTrue(store.recordActivity(50_000L, "unlock", nowMs = 60_000L, elapsedRealtimeMs = 60_000L))
        val currentDeadline = store.deadlineMs
        assertFalse(store.recordActivity(40_000L, "batched steps", nowMs = 70_000L, elapsedRealtimeMs = 70_000L))
        assertEquals(currentDeadline, store.deadlineMs)
        assertEquals("unlock", store.snapshot().lastActivityReason)
    }

    @Test
    fun delayedActivityUsesOccurrenceTimeAndCannotResumeStoppedMonitoring() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 1_000L, elapsedRealtimeMs = 1_000L)
        assertTrue(store.recordActivity(10_000L, "steps", nowMs = 80_000L, elapsedRealtimeMs = 80_000L))
        assertEquals(10_000L + 12 * 60 * 60 * 1_000L, store.deadlineMs)
        assertFalse(store.recordActivity(90_000L, "future", nowMs = 80_000L, elapsedRealtimeMs = 80_000L))
        store.stop(90_000L)
        assertFalse(store.recordActivity(100_000L, "unlock", nowMs = 100_000L))
        assertFalse(store.desiredEnabled)
    }

    @Test
    fun deadlineAndDesiredStateSurviveStoreRecreation() {
        val firstStore = MonitoringStore(context)
        firstStore.monitorHours = 6
        firstStore.beginStart(nowMs = 10_000L, reason = "test")

        val restored = MonitoringStore(context).snapshot(nowMs = 20_000L)

        assertTrue(restored.desiredEnabled)
        assertEquals(MonitoringRuntimeState.STARTING, restored.runtimeState)
        assertFalse(restored.isRunning)
        assertEquals(10_000L + 6 * 60 * 60 * 1_000L, restored.deadlineMs)
        assertEquals("test", restored.lastActivityReason)
    }

    @Test
    fun freshHeartbeatIsRunningAndStaleHeartbeatIsError() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 1_000L)
        store.markServiceRunning(nowMs = 2_000L)

        assertTrue(store.snapshot(nowMs = 2_001L).isRunning)

        val stale = store.snapshot(nowMs = 2_000L + MonitoringStore.HEARTBEAT_TIMEOUT_MS + 1L)
        assertEquals(MonitoringRuntimeState.ERROR, stale.runtimeState)
        assertFalse(stale.isRunning)
    }

    @Test
    fun rebootWithHigherElapsedTimeDoesNotMoveTheInactivityDeadlineOrEvidence() {
        val store = MonitoringStore(context)
        val now = 1_700_000_000_000L
        store.beginStart(nowMs = now, elapsedRealtimeMs = 60_000L)
        store.recordAutomaticActivity(now + 1_000L, "steps", now + 1_000L, 61_000L)
        val before = store.snapshot(now + 1_000L)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 11)
        val recoveryAt = now + 13 * 3_600_000L

        assertFalse(store.rebaseAfterWallClockChange(recoveryAt, 120_000L))
        store.markServiceRunning(recoveryAt + 1_000L, 121_000L)

        val after = store.snapshot(recoveryAt + 1_000L)
        assertEquals(before.deadlineMs, after.deadlineMs)
        assertEquals(before.inactivityEventMs, after.inactivityEventMs)
        assertEquals(before.lastActivityMs, after.lastActivityMs)
        assertEquals(before.lastAutomaticActivityMs, after.lastAutomaticActivityMs)
        assertEquals(0L, after.remainingSeconds)
        assertFalse(store.rebaseAfterWallClockChange(recoveryAt + 2_000L, 122_000L))
        assertTrue(store.rebaseAfterWallClockChange(recoveryAt + 3_603_000L, 123_000L))
        assertEquals(before.deadlineMs + 3_600_000L, store.deadlineMs)
    }

    @Test
    fun rebootWithLowerElapsedTimeReanchorsBeforeLaterClockCorrection() {
        val store = MonitoringStore(context)
        val now = 1_700_000_000_000L
        store.beginStart(nowMs = now, elapsedRealtimeMs = 3_600_000L)
        val deadline = store.deadlineMs
        val event = store.inactivityEventMs
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 11)
        val recoveryAt = now + 13 * 3_600_000L

        assertFalse(store.rebaseAfterWallClockChange(recoveryAt, 1_000L))
        assertFalse(store.rebaseAfterWallClockChange(recoveryAt + 1_000L, 2_000L))
        assertEquals(deadline, store.deadlineMs)
        assertEquals(event, store.inactivityEventMs)
    }

    @Test
    fun upgradingWithoutABootAnchorPreservesTheDeadlineAndOnlyReanchorsOnce() {
        val store = MonitoringStore(context)
        val now = 1_700_000_000_000L
        store.beginStart(nowMs = now, elapsedRealtimeMs = 60_000L)
        val before = store.snapshot(now)
        context.getSharedPreferences("lifelink_monitoring", Context.MODE_PRIVATE).edit()
            .remove("clock_boot_count").commit()
        val recoveryAt = now + 13 * 3_600_000L

        assertFalse(store.rebaseAfterWallClockChange(recoveryAt, 120_000L))

        val after = store.snapshot(recoveryAt)
        assertEquals(before.deadlineMs, after.deadlineMs)
        assertEquals(before.inactivityEventMs, after.inactivityEventMs)
        assertEquals(before.lastActivityMs, after.lastActivityMs)
        assertEquals(0L, after.remainingSeconds)
        assertFalse(store.rebaseAfterWallClockChange(recoveryAt + 1_000L, 121_000L))
        assertTrue(store.rebaseAfterWallClockChange(recoveryAt + 3_602_000L, 122_000L))
        assertEquals(before.deadlineMs + 3_600_000L, store.deadlineMs)
    }

    @Test
    fun temporarilyUnreadableBootCountReanchorsWithoutExtendingTheDeadline() {
        val store = MonitoringStore(context)
        val now = 1_700_000_000_000L
        store.beginStart(nowMs = now, elapsedRealtimeMs = 60_000L)
        val deadline = store.deadlineMs
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val recoveryAt = now + 13 * 3_600_000L

        assertFalse(store.rebaseAfterWallClockChange(recoveryAt, 120_000L))
        assertEquals(deadline, store.deadlineMs)
        assertFalse(store.rebaseAfterWallClockChange(recoveryAt + 1_000L, 121_000L))
        assertEquals(deadline, store.deadlineMs)
    }

    @Test
    fun manualClockChangePreservesRemainingInactivityTime() {
        val store = MonitoringStore(context)
        store.monitorHours = 6
        store.beginStart(nowMs = 10_000L, elapsedRealtimeMs = 1_000L)
        store.markServiceRunning(nowMs = 11_000L, elapsedRealtimeMs = 2_000L)
        val oldDeadlineMs = store.deadlineMs
        store.markPreAlert(oldDeadlineMs)

        val changed = store.rebaseAfterWallClockChange(
            nowMs = 3_612_000L,
            elapsedRealtimeMs = 3_000L
        )

        assertTrue(changed)
        assertEquals(oldDeadlineMs + 3_600_000L, store.deadlineMs)
        assertTrue(store.wasPreAlerted(store.deadlineMs))
        assertEquals(
            oldDeadlineMs - 12_000L,
            store.snapshot(nowMs = 3_612_000L).remainingSeconds * 1_000L
        )
    }

    @Test
    fun heartbeatBeforeTimeBroadcastCorrectsForwardJumpOnlyOnce() {
        val store = MonitoringStore(context)
        store.monitorHours = 6
        store.beginStart(nowMs = 10_000L, elapsedRealtimeMs = 1_000L)
        store.markServiceRunning(nowMs = 11_000L, elapsedRealtimeMs = 2_000L)
        val deadline = store.deadlineMs
        val event = store.inactivityEventMs
        val clockDelta = 12 * 60 * 60 * 1_000L
        val now = 12_000L + clockDelta

        assertTrue(store.markHeartbeat(nowMs = now, elapsedRealtimeMs = 3_000L))
        assertFalse(store.rebaseAfterWallClockChange(now + 1_000L, 4_000L))

        assertEquals(deadline + clockDelta, store.deadlineMs)
        assertEquals(event, store.inactivityEventMs)
        assertEquals(deadline - 12_000L, store.snapshot(now).remainingSeconds * 1_000L)
        assertTrue(store.snapshot(now).isRunning)
    }

    @Test
    fun heartbeatCorrectsClockRollbackAndContinuesToRecordLiveness() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 7_200_000L, elapsedRealtimeMs = 1_000L)
        store.markServiceRunning(nowMs = 7_201_000L, elapsedRealtimeMs = 2_000L)
        val deadline = store.deadlineMs

        assertTrue(store.markHeartbeat(nowMs = 3_602_000L, elapsedRealtimeMs = 3_000L))
        assertFalse(store.markHeartbeat(nowMs = 3_662_000L, elapsedRealtimeMs = 63_000L))

        assertEquals(deadline - 3_600_000L, store.deadlineMs)
        assertEquals(3_662_000L, store.snapshot(3_662_000L).lastHeartbeatMs)
        assertTrue(store.snapshot(3_662_000L).isRunning)
    }

    @Test
    fun timeBroadcastCannotMakeAStaleServiceLookAlive() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 7_200_000L, elapsedRealtimeMs = 1_000L)
        store.markServiceRunning(nowMs = 7_201_000L, elapsedRealtimeMs = 2_000L)
        val now = 7_201_000L + 198_000L + 3_600_000L

        assertTrue(store.rebaseAfterWallClockChange(nowMs = now, elapsedRealtimeMs = 200_000L))

        val snapshot = store.snapshot(now)
        assertEquals(7_201_000L + 3_600_000L, snapshot.lastHeartbeatMs)
        assertEquals(MonitoringRuntimeState.ERROR, snapshot.runtimeState)
    }

    @Test
    fun activityAfterRollbackIsAcceptedAndIsNotRebasedTwice() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 7_200_000L, elapsedRealtimeMs = 1_000L)
        store.markServiceRunning(nowMs = 7_201_000L, elapsedRealtimeMs = 2_000L)
        val previousEvent = store.inactivityEventMs

        assertTrue(store.recordActivity(3_602_000L, "unlock", 3_602_000L, 3_000L))
        val deadline = store.deadlineMs
        assertFalse(store.markHeartbeat(3_603_000L, 4_000L))

        assertEquals(3_602_000L + 12 * 60 * 60 * 1_000L, deadline)
        assertEquals(deadline, store.deadlineMs)
        assertTrue(store.inactivityEventMs > previousEvent)
        assertEquals(3_602_000L, store.snapshot(3_603_000L).lastActivityMs)
    }

    @Test
    fun batchedActivityKeepsDeliveryClockAnchorWithoutRefreshingEventTime() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 10_000L, elapsedRealtimeMs = 1_000L)
        assertTrue(store.recordActivity(11_000L, "steps", 20_000L, 11_000L))

        assertFalse(store.markHeartbeat(80_000L, 71_000L))
        assertEquals(11_000L + 12 * 60 * 60 * 1_000L, store.deadlineMs)
    }

    @Test
    fun legacyInactivityIdentityAndCompletionSurviveClockRebase() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 10_000L, elapsedRealtimeMs = 1_000L)
        store.markServiceRunning(nowMs = 11_000L, elapsedRealtimeMs = 2_000L)
        val event = store.deadlineMs
        store.markEmergency(event)
        context.getSharedPreferences("lifelink_monitoring", Context.MODE_PRIVATE).edit()
            .remove("inactivity_event_ms")
            .remove("clock_wall_ms")
            .remove("clock_elapsed_ms")
            .commit()

        assertEquals(event, MonitoringStore(context).inactivityEventMs)
        assertTrue(store.rebaseAfterWallClockChange(3_612_000L, 3_000L))

        val restored = MonitoringStore(context)
        assertEquals(event, restored.inactivityEventMs)
        assertEquals(event + 3_600_000L, restored.deadlineMs)
        assertTrue(restored.wasEmergencyDispatched(event))
        assertEquals(2, restored.snapshot(3_612_000L).alertState)
    }

    @Test
    fun lateCompletionFromAnOldCycleCannotClearCurrentCompletion() {
        val store = MonitoringStore(context)
        store.beginStart(1_000L)
        val oldEvent = store.inactivityEventMs
        store.resetDeadline(2_000L, "unlock")
        val currentEvent = store.inactivityEventMs
        store.markEmergency(currentEvent)

        store.markEmergency(oldEvent)

        assertTrue(store.wasEmergencyDispatched(currentEvent))
        assertFalse(store.wasEmergencyDispatched(oldEvent))
    }

    @Test
    fun startingAnotherCycleAtTheSameWallTimeDoesNotReuseItsIncidentId() {
        val store = MonitoringStore(context)
        store.beginStart(1_000L)
        val first = store.inactivityEventMs
        store.stop(1_000L)
        store.beginStart(1_000L)

        assertTrue(store.inactivityEventMs > first)
        assertEquals(first, store.deadlineMs)
    }

    @Test
    fun userCanStopMonitoringEvenWhenServiceIsNotRunning() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 1_000L)

        store.stop(nowMs = 2_000L)

        val snapshot = store.snapshot(nowMs = 3_000L)
        assertFalse(snapshot.desiredEnabled)
        assertEquals(MonitoringRuntimeState.STOPPED, snapshot.runtimeState)
    }

    @Test
    fun resettingDeadlineCreatesANewAlertEvent() {
        val store = MonitoringStore(context)
        store.beginStart(nowMs = 1_000L, reason = "first")
        val firstDeadline = store.deadlineMs
        store.markPreAlert(firstDeadline)
        store.markEmergency(firstDeadline)

        store.resetDeadline(nowMs = 2_000L, reason = "movement")

        assertFalse(store.wasPreAlerted(store.deadlineMs))
        assertFalse(store.wasEmergencyDispatched(store.deadlineMs))
    }

    @Test
    fun handledAlertWaitsForRealActivityInsteadOfRearmingEverySixHours() {
        val store = MonitoringStore(context)
        store.monitorHours = 6
        store.beginStart(nowMs = 10_000L, elapsedRealtimeMs = 0L)
        val deadline = store.deadlineMs
        val event = store.inactivityEventMs
        assertTrue(store.markEmergency(event))
        assertFalse(store.markEmergency(event))

        val muchLater = deadline + 12 * 3_600_000L
        val restored = MonitoringStore(context)
        val waiting = restored.snapshot(muchLater)
        assertTrue(waiting.desiredEnabled)
        assertTrue(waiting.inactivityAlertHandled)
        assertEquals(0L, waiting.remainingSeconds)
        assertEquals(deadline, waiting.deadlineMs)
        assertEquals(event, waiting.inactivityEventMs)
        assertEquals(10_000L, waiting.lastActivityMs)

        assertTrue(restored.recordActivity(muchLater, "unlock", muchLater, muchLater - 10_000L))
        val active = restored.snapshot(muchLater)
        assertFalse(active.inactivityAlertHandled)
        assertEquals(6 * 3_600L, active.remainingSeconds)
        assertEquals(muchLater + 6 * 3_600_000L, active.deadlineMs)
        assertTrue(active.inactivityEventMs != event)
    }

    @Test
    fun dailyCheckInStartsAtTheNextFutureOccurrenceAndSurvivesRecreation() {
        val nowMs = 1_721_659_200_000L

        val dueAtMs = MonitoringStore(context).configureDailyCheckIn(hour = 9, nowMs = nowMs)
        val restored = MonitoringStore(context)

        assertTrue(restored.dailyCheckInEnabled)
        assertEquals(9, restored.dailyCheckInHour)
        assertEquals(dueAtMs, restored.dailyNextDueAtMs)
        assertEquals(DailyCheckInPhase.UPCOMING, restored.dailyCheckInStatus(nowMs).phase)
        assertTrue(dueAtMs > nowMs)
    }

    @Test
    fun ordinaryEarlyActivityCannotCompleteDailyCheckIn() {
        val store = MonitoringStore(context)
        val dueAtMs = store.configureDailyCheckIn(hour = 18, nowMs = 1_000L)

        assertEquals(null, store.confirmDailyCheckIn(nowMs = dueAtMs - 1L))
        assertEquals(dueAtMs, store.dailyNextDueAtMs)
    }

    @Test
    fun confirmingDueCheckInAdvancesToANewDueEvent() {
        val store = MonitoringStore(context)
        val dueAtMs = store.configureDailyCheckIn(hour = 18, nowMs = 1_000L)
        store.markDailyCheckInPrompted(dueAtMs, dueAtMs)

        assertEquals(dueAtMs, store.confirmDailyCheckIn(nowMs = dueAtMs))
        assertTrue(store.dailyNextDueAtMs > dueAtMs)
        assertFalse(store.wasDailyCheckInPrompted(store.dailyNextDueAtMs))
    }

    @Test
    fun staleDailyConfirmationCannotCompleteANewerPrompt() {
        val store = MonitoringStore(context)
        val oldDue = store.configureDailyCheckIn(18, 1_000L)
        val currentDue = store.deferDailyCheckInToNow(oldDue + 60_000L)
        store.markDailyCheckInPrompted(currentDue, currentDue)

        assertEquals(null, store.confirmDailyCheckIn(currentDue, expectedDueAtMs = oldDue))
        assertEquals(currentDue, store.dailyNextDueAtMs)
        assertEquals(currentDue, store.confirmDailyCheckIn(currentDue, expectedDueAtMs = currentDue))
    }

    @Test
    fun pendingSosCanBeCancelledBeforeButNotAfterDispatchClaim() {
        val store = MonitoringStore(context)
        store.beginSos(1_000L)

        assertTrue(store.cancelPendingSos())
        assertEquals(0L, store.sosEventMs)

        store.beginSos(2_000L)
        assertEquals(2_000L, store.claimPendingSos(nowMs = 2_000L))
        assertFalse(store.cancelPendingSos())
        assertEquals(2_000L, store.activeSosEventMs)

        store.completeActiveSos(2_000L)
        assertEquals(0L, store.sosEventMs)
    }

    @Test
    fun staleSosWorkCannotClaimANewerPendingOrActiveSos() {
        val store = MonitoringStore(context)
        store.beginSos(1_000L)
        store.cancelPendingSos()
        store.beginSos(2_000L)

        assertEquals(null, store.claimPendingSos(nowMs = 3_000L, expectedEventMs = 1_000L))
        assertEquals(2_000L, store.pendingSosEventMs)
        assertEquals(2_000L, store.claimPendingSos(nowMs = 3_000L, expectedEventMs = 2_000L))
        assertEquals(null, store.claimPendingSos(nowMs = 3_000L, expectedEventMs = 1_000L))
        assertEquals(2_000L, store.activeSosEventMs)
    }
    @Test
    fun setupProgressAndTestVerificationSurviveRecreation() {
        val store = MonitoringStore(context)
        store.setSetupStep(SetupStepValue.TEST_SMS)
        store.markTestSmsPending(contactId = 7, eventId = "test:100:7")
        store.recordTestSmsResult(
            eventId = "test:100:7",
            state = TestSmsVerificationState.SUCCESS,
            message = "확인됨"
        )

        val restored = MonitoringStore(context)
        assertEquals(SetupStepValue.TEST_SMS, restored.setupStep)
        assertEquals(TestSmsVerificationState.SUCCESS, restored.testSmsVerification.state)
        assertEquals(7, restored.testSmsVerification.contactId)
    }

    @Test
    fun setupIsCurrentOnlyAfterTheVerifiedFlowCompletes() {
        val store = MonitoringStore(context)
        store.beginSetupReview()
        assertFalse(store.isSetupCurrent)

        store.completeSetup()

        assertTrue(store.isSetupCurrent)
        assertEquals(MonitoringStore.CURRENT_ONBOARDING_VERSION, store.onboardingVersion)
    }

    @Test
    fun debugMinuteDeadlineIsUsedOnlyForExplicitDebugSelection() {
        val store = MonitoringStore(context)
        store.monitorHours = 6
        store.debugMonitorMinutes = 1

        store.beginStart(nowMs = 10_000L)

        assertEquals(70_000L, store.deadlineMs)
    }

    @Test
    fun forwardClockJumpDoesNotEndDailyResponseGraceEarly() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(9, 1_700_000_000_000L)
        store.markDailyCheckInPrompted(due, due, 10_000L)
        val clockJump = 3 * 60 * 60 * 1_000L
        val status = store.dailyCheckInStatus(due + clockJump + 60_000L, 70_000L)
        assertEquals(DailyCheckInPhase.DUE, status.phase)
        assertEquals(due, status.dueAtMs)
        assertEquals(due + clockJump + DailyCheckInCalculator.RESPONSE_WINDOW_MS, status.overdueAtMs)
    }

    @Test
    fun rollbackKeepsDailyIdentityAndAllowsNewActivityToConfirmIt() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(9, 1_700_000_000_000L)
        store.markDailyCheckInPrompted(due, due, 10_000L)
        val now = due - 3 * 60 * 60 * 1_000L + 60_000L
        assertEquals(DailyCheckInPhase.DUE, store.dailyCheckInStatus(now, 70_000L).phase)
        assertTrue(store.recordActivity(now, "unlock", now, 70_000L))
        assertTrue(store.dailyNextDueAtMs > now)
        assertFalse(store.wasDailyCheckInPrompted(store.dailyNextDueAtMs))
    }

    @Test
    fun rebootRestoresDailyResponseGraceInsteadOfImmediateSms() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(9, 1_700_000_000_000L)
        store.markDailyCheckInPrompted(due, due, 100_000L)
        val now = due + 3 * 60 * 60 * 1_000L
        val status = store.dailyCheckInStatus(now, 1_000L)
        assertEquals(DailyCheckInPhase.DUE, status.phase)
        assertEquals(now + DailyCheckInCalculator.RESPONSE_WINDOW_MS, status.overdueAtMs)
        assertEquals(due, status.dueAtMs)
    }

    @Test
    fun dailyRebootWithHigherElapsedTimeGetsOneBoundedResponseWindow() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(9, 1_700_000_000_000L)
        store.markDailyCheckInPrompted(due, due, 60_000L)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 11)
        val recoveryAt = due + 13 * 3_600_000L

        val recovered = store.dailyCheckInStatus(recoveryAt, 120_000L)

        assertEquals(DailyCheckInPhase.DUE, recovered.phase)
        assertEquals(due, recovered.dueAtMs)
        assertEquals(recoveryAt + DailyCheckInCalculator.RESPONSE_WINDOW_MS, recovered.overdueAtMs)
        val later = store.dailyCheckInStatus(recoveryAt + 60_000L, 180_000L)
        assertEquals(recovered.overdueAtMs, later.overdueAtMs)
        assertEquals(DailyCheckInPhase.OVERDUE, store.dailyCheckInStatus(
            recovered.overdueAtMs, 120_000L + DailyCheckInCalculator.RESPONSE_WINDOW_MS
        ).phase)
    }

    @Test
    fun upgradingWithoutADailyBootAnchorGrantsOnlyOneBoundedResponseWindow() {
        val store = MonitoringStore(context)
        val due = store.configureDailyCheckIn(9, 1_700_000_000_000L)
        store.markDailyCheckInPrompted(due, due, 60_000L)
        context.getSharedPreferences("lifelink_monitoring", Context.MODE_PRIVATE).edit()
            .remove("daily_clock_boot_count").commit()
        val recoveryAt = due + 13 * 3_600_000L

        val recovered = store.dailyCheckInStatus(recoveryAt, 120_000L)

        assertEquals(due, recovered.dueAtMs)
        assertEquals(recoveryAt + DailyCheckInCalculator.RESPONSE_WINDOW_MS, recovered.overdueAtMs)
        assertEquals(recovered.overdueAtMs,
            store.dailyCheckInStatus(recoveryAt + 60_000L, 180_000L).overdueAtMs)
    }

    private object SetupStepValue {
        const val TEST_SMS = 4
    }
    @Test
    fun staleServiceDoesNotShowPreAlertOrEmergencyState() {
        assertEquals(
            0,
            MonitoringAlertStatePolicy.resolve(
                desiredEnabled = true,
                runtimeState = MonitoringRuntimeState.ERROR,
                deadlineMs = 10_000L,
                remainingSeconds = 0L,
                preAlerted = true,
                emergencyDispatched = false
            )
        )
    }

    @Test
    fun runningServiceShowsPreAlertAndConfirmedEmergency() {
        assertEquals(
            1,
            MonitoringAlertStatePolicy.resolve(
                desiredEnabled = true,
                runtimeState = MonitoringRuntimeState.RUNNING,
                deadlineMs = 10_000L,
                remainingSeconds = DeadlineCalculator.PRE_ALERT_SECONDS,
                preAlerted = false,
                emergencyDispatched = false
            )
        )
        assertEquals(
            2,
            MonitoringAlertStatePolicy.resolve(
                desiredEnabled = true,
                runtimeState = MonitoringRuntimeState.ERROR,
                deadlineMs = 10_000L,
                remainingSeconds = 0L,
                preAlerted = true,
                emergencyDispatched = true
            )
        )
    }
}
