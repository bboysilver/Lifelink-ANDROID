package com.example.monitoring

import android.app.Activity
import android.content.Context
import android.telephony.SmsManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SmsDispatchStoreTest {
    private lateinit var store: SmsDispatchStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences(SmsDispatchStore.FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        store = SmsDispatchStore(context)
    }

    @Test
    fun manualReceiptRequiresLatestSentTestForThisContactAndLine() {
        fun start(at: Long, id: Int): String {
            val event = EmergencySmsSender.testEventId(at, id)
            store.beginAttempt(event, 1, SmsRetryPolicy.ONE_SHOT, at, subscriptionId = 7)
            return event
        }
        fun sent(event: String) {
            store.recordCallback(SmsCallbackStage.SENT, event, 1, 0, 1, Activity.RESULT_OK, 3000L)
        }
        val first = start(1000, 1)
        val other = start(1100, 2)
        assertEquals(false, store.setReceipt(1, 7, first, true, 2000))
        sent(first)
        sent(other)
        assertNull(store.testReceipt(1, 8, 3100))
        assertEquals(false, store.setReceipt(2, 7, first, true, 3200))
        assertEquals(true, store.setReceipt(1, 7, first, true, 3300))
        assertEquals(3300L, store.testReceipt(1, 7, 3400)?.confirmedAtMs)
        assertNull(store.testReceipt(2, 7, 3400)!!.confirmedAtMs)
        assertEquals(true, store.setReceipt(2, 7, other, true, 3500))
        val next = start(4000, 1)
        assertNull(store.testReceipt(1, 7, 4100))
        sent(next)
        assertEquals(false, store.setReceipt(1, 7, first, true, 4200))
        assertNull(store.testReceipt(1, 7, 4300)!!.confirmedAtMs)
        store.forgetTest(1)
        assertNull(store.testReceipt(1, 7, 4500))
        assertEquals(3500L, store.testReceipt(2, 7, 4600)?.confirmedAtMs)
        assertNull(store.testReceipt(2, 7, SmsDispatchStore.RETENTION_MS + 5000))
        assertEquals(true, store.setReceipt(2, 7, other, false, 4700))
        assertNull(store.testReceipt(2, 7, 4800)!!.confirmedAtMs)
        store.clearResolved()
        assertNull(store.testReceipt(2, 7, 4900))
    }

    @Test
    fun multipartSmsIsSentOnlyAfterEveryPartSucceeds() {
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 2, nowMs = 1_000L)!!

        val first = store.recordCallback(
            SmsCallbackStage.SENT,
            EVENT_ID,
            attempt,
            partIndex = 0,
            totalParts = 2,
            resultCode = Activity.RESULT_OK,
            nowMs = 2_000L
        )
        val second = store.recordCallback(
            SmsCallbackStage.SENT,
            EVENT_ID,
            attempt,
            partIndex = 1,
            totalParts = 2,
            resultCode = Activity.RESULT_OK,
            nowMs = 2_001L
        )

        assertEquals(SmsCallbackOutcome.PENDING, first)
        assertEquals(SmsCallbackOutcome.SENT, second)
        assertEquals(SmsDispatchState.SENT, store.status(EVENT_ID).state)
    }

    @Test
    fun sendFailureRetriesAfterFiveMinutes() {
        val firstAttempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L, elapsedRealtimeMs = 1_000L)!!

        val failure = store.recordCallback(
            SmsCallbackStage.SENT,
            EVENT_ID,
            firstAttempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = SmsManager.RESULT_ERROR_NO_SERVICE,
            nowMs = 2_000L,
            elapsedRealtimeMs = 2_000L
        )

        assertEquals(SmsCallbackOutcome.FAILED_RETRYABLE, failure)
        assertNull(store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 2_001L, elapsedRealtimeMs = 2_001L))
        assertEquals(
            2,
            store.beginAttempt(
                EVENT_ID,
                totalParts = 1,
                nowMs = 2_000L + SmsDispatchStore.RETRY_DELAY_MS,
                elapsedRealtimeMs = 2_000L + SmsDispatchStore.RETRY_DELAY_MS
            )
        )
    }

    @Test
    fun thirdSendFailureBecomesFinal() {
        var nowMs = 1_000L
        repeat(SmsDispatchStore.MAX_ATTEMPTS) { index ->
            val attempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = nowMs, elapsedRealtimeMs = nowMs)!!
            val outcome = store.recordCallback(
                SmsCallbackStage.SENT,
                EVENT_ID,
                attempt,
                partIndex = 0,
                totalParts = 1,
                resultCode = SmsManager.RESULT_ERROR_RADIO_OFF,
                nowMs = nowMs + 1L,
                elapsedRealtimeMs = nowMs + 1L
            )
            val expected = if (index == SmsDispatchStore.MAX_ATTEMPTS - 1) {
                SmsCallbackOutcome.FAILED_FINAL
            } else {
                SmsCallbackOutcome.FAILED_RETRYABLE
            }
            assertEquals(expected, outcome)
            nowMs += SmsDispatchStore.RETRY_DELAY_MS + 1L
        }

        assertEquals(SmsDispatchState.FAILED_FINAL, store.status(EVENT_ID).state)
    }

    @Test
    fun failedReportSurvivesOutOfOrderMultipartCallbacksWithoutResending() {
        val attempt = store.beginAttempt(EVENT_ID, 2, nowMs = 1_000L)!!
        store.recordCallback(SmsCallbackStage.DELIVERED, EVENT_ID, attempt, 0, 2,
            SmsStatusReceiver.RESULT_DELIVERY_FAILED, 1100)
        store.recordCallback(SmsCallbackStage.DELIVERED, EVENT_ID, attempt, 1, 2,
            SmsStatusReceiver.RESULT_UNCONFIRMED, 1200)
        for (part in 0..1) store.recordCallback(SmsCallbackStage.SENT, EVENT_ID, attempt,
            part, 2, Activity.RESULT_OK, 1300L + part)
        assertEquals(SmsStatusReceiver.RESULT_DELIVERY_FAILED, store.status(EVENT_ID).lastResultCode)
        assertEquals(SmsDispatchState.SENT, store.status(EVENT_ID).state)
        assertNull(store.beginAttempt(EVENT_ID, 2, nowMs = 500_000L))
    }

    @Test
    fun deliveryFailureDoesNotResendAnAlreadySentMessage() {
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L)!!
        store.recordCallback(
            SmsCallbackStage.SENT,
            EVENT_ID,
            attempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = Activity.RESULT_OK,
            nowMs = 2_000L
        )

        val delivery = store.recordCallback(
            SmsCallbackStage.DELIVERED,
            EVENT_ID,
            attempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = Activity.RESULT_CANCELED,
            nowMs = 3_000L
        )

        assertEquals(SmsCallbackOutcome.DELIVERY_UNCONFIRMED, delivery)
        assertEquals(SmsDispatchState.SENT, store.status(EVENT_ID).state)
        assertNull(store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = Long.MAX_VALUE))
    }

    @Test
    fun lateCallbackFromPreviousAttemptIsIgnored() {
        val firstAttempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L, elapsedRealtimeMs = 1_000L)!!
        store.markQueueFailure(EVENT_ID, firstAttempt, -1, nowMs = 2_000L, elapsedRealtimeMs = 2_000L)
        val secondAttempt = store.beginAttempt(
            EVENT_ID,
            totalParts = 1,
            nowMs = 2_000L + SmsDispatchStore.RETRY_DELAY_MS,
            elapsedRealtimeMs = 2_000L + SmsDispatchStore.RETRY_DELAY_MS
        )!!

        val outcome = store.recordCallback(
            SmsCallbackStage.SENT,
            EVENT_ID,
            firstAttempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = Activity.RESULT_OK,
            nowMs = 400_000L
        )

        assertEquals(SmsCallbackOutcome.IGNORED, outcome)
        assertEquals(secondAttempt, store.status(EVENT_ID).attempt)
        assertEquals(SmsDispatchState.QUEUED, store.status(EVENT_ID).state)
    }

    @Test
    fun clearingVisibleHistoryKeepsSuccessfulAndPendingSafetyRecipients() {
        val activeEventId = "emergency:200:2"
        store.beginAttempt(activeEventId, totalParts = 1, nowMs = 1_000L)
        val completedAttempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L)!!
        store.recordCallback(
            SmsCallbackStage.SENT,
            EVENT_ID,
            completedAttempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = Activity.RESULT_OK,
            nowMs = 2_000L
        )

        store.clearResolved()

        assertEquals(SmsDispatchState.SENT, store.status(EVENT_ID).state)
        assertEquals(SmsDispatchState.QUEUED, store.status(activeEventId).state)
        assertNull(store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 400_000L))
    }

    @Test
    fun lateSuccessAfterTimeoutCancelsRetryBeforeAnotherAttempt() {
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L, elapsedRealtimeMs = 1_000L)!!
        store.markQueuedTimeoutIfNeeded(EVENT_ID, 1_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS,
            1_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS)

        val outcome = store.recordCallback(
            SmsCallbackStage.SENT, EVENT_ID, attempt, 0, 1, Activity.RESULT_OK,
            nowMs = 2_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS
        )

        assertEquals(SmsCallbackOutcome.SENT, outcome)
        assertEquals(0L, store.status(EVENT_ID).retryAtMs)
        assertNull(store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 500_000L))
    }

    @Test
    fun lateMultipartSuccessPreservesEarlierConfirmedParts() {
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 2, nowMs = 1_000L, elapsedRealtimeMs = 1_000L)!!
        store.recordCallback(SmsCallbackStage.SENT, EVENT_ID, attempt, 0, 2, Activity.RESULT_OK, 2_000L)
        store.markQueuedTimeoutIfNeeded(EVENT_ID, 1_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS,
            1_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS)

        val outcome = store.recordCallback(
            SmsCallbackStage.SENT, EVENT_ID, attempt, 1, 2, Activity.RESULT_OK,
            nowMs = 2_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS
        )

        assertEquals(SmsCallbackOutcome.SENT, outcome)
        assertNull(store.beginAttempt(EVENT_ID, totalParts = 2, nowMs = 500_000L))
    }

    @Test
    fun lateDeliveryAfterFinalTimeoutStillConfirmsTheSentMessage() {
        val attempt = store.beginAttempt(EVENT_ID, 1, SmsRetryPolicy.ONE_SHOT, 1_000L, 1_000L)!!
        store.markQueuedTimeoutIfNeeded(EVENT_ID, 1_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS,
            1_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS)

        val outcome = store.recordCallback(
            SmsCallbackStage.DELIVERED, EVENT_ID, attempt, 0, 1, Activity.RESULT_OK,
            nowMs = 2_000L + SmsDispatchStore.CALLBACK_TIMEOUT_MS
        )

        assertEquals(SmsCallbackOutcome.DELIVERED, outcome)
        assertEquals(SmsDispatchState.DELIVERED, store.status(EVENT_ID).state)
    }

    @Test
    fun queueExceptionCannotOverwriteAlreadyConfirmedSuccess() {
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L)!!
        store.recordCallback(SmsCallbackStage.SENT, EVENT_ID, attempt, 0, 1, Activity.RESULT_OK, 2_000L)

        assertEquals(
            SmsCallbackOutcome.IGNORED,
            store.markQueueFailure(EVENT_ID, attempt, EmergencySmsSender.RESULT_QUEUE_EXCEPTION, 2_001L)
        )
        assertEquals(SmsDispatchState.SENT, store.status(EVENT_ID).state)
    }

    @Test
    fun clearingHistoryStillRemovesFinishedTestState() {
        val eventId = "test:200:1"
        val attempt = store.beginAttempt(eventId, 1, SmsRetryPolicy.ONE_SHOT, 1_000L)!!
        store.recordCallback(SmsCallbackStage.SENT, eventId, attempt, 0, 1, Activity.RESULT_OK, 2_000L)

        store.clearResolved()

        assertEquals(SmsDispatchState.NOT_QUEUED, store.status(eventId).state)
    }

    @Test fun backwardsAndForwardsClockChangesPreserveTheRemainingRetryInterval() {
        val now = 1_700_000_000_000L
        val attempt = store.beginAttempt(EVENT_ID, 1, nowMs = now, elapsedRealtimeMs = 1_000L)!!
        store.markQueueFailure(EVENT_ID, attempt, -1, nowMs = now, elapsedRealtimeMs = 1_000L)
        val back = now - 3_600_000L
        store.rebasePendingAfterClockChange(back, elapsedRealtimeMs = 61_000L)
        assertEquals(back + 240_000L, store.status(EVENT_ID).retryAtMs)
        assertNull(store.beginAttempt(EVENT_ID, 1, nowMs = back + 239_999L, elapsedRealtimeMs = 300_999L))
        val forward = now + 7_200_000L
        store.rebasePendingAfterClockChange(forward, elapsedRealtimeMs = 121_000L)
        assertEquals(forward + 180_000L, store.status(EVENT_ID).retryAtMs)
        assertEquals(2, store.beginAttempt(EVENT_ID, 1, nowMs = forward + 180_000L, elapsedRealtimeMs = 301_000L))
    }

    @Test fun clockChangeDoesNotExtendOrPrematurelyExpireTheQueuedCallbackWait() {
        val now = 1_700_000_000_000L
        val attempt = store.beginAttempt(EVENT_ID, 2, nowMs = now, elapsedRealtimeMs = 1_000L)!!
        store.recordCallback(SmsCallbackStage.SENT, EVENT_ID, attempt, 0, 2, Activity.RESULT_OK, now + 10_000L)
        val back = now - 3_600_000L
        store.rebasePendingAfterClockChange(back, 61_000L)
        assertEquals(back - 60_000L, store.status(EVENT_ID).updatedAtMs)
        assertEquals(false, store.markQueuedTimeoutIfNeeded(EVENT_ID, back + 59_999L, 120_999L))
        assertEquals(SmsCallbackOutcome.SENT,
            store.recordCallback(SmsCallbackStage.SENT, EVENT_ID, attempt, 1, 2, Activity.RESULT_OK, back + 60_000L))
        assertEquals(SmsDispatchState.SENT, store.status(EVENT_ID).state)
        assertEquals(emptyList<String>(), store.rebasePendingAfterClockChange(now, 181_000L))
        assertNull(store.beginAttempt(EVENT_ID, 2, nowMs = now + 20_000_000L))
    }

    @Test fun rebootAndLegacyPendingRecordsHaveABoundedWaitWithoutLosingDeduplication() {
        val now = 1_700_000_000_000L
        store.beginAttempt(EVENT_ID, 1, nowMs = now, elapsedRealtimeMs = 500_000L)
        store.rebasePendingAfterClockChange(now - 7_200_000L, 1_000L, afterReboot = true)
        val rebased = now - 7_200_000L
        assertEquals(false, store.markQueuedTimeoutIfNeeded(EVENT_ID, rebased + 119_999L, 120_999L))
        assertEquals(true, store.markQueuedTimeoutIfNeeded(EVENT_ID, rebased + 120_000L, 121_000L))
        assertEquals(1, store.status(EVENT_ID).attempt)
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences(SmsDispatchStore.FILE_NAME, Context.MODE_PRIVATE).edit()
            .remove("elapsed:$EVENT_ID").remove("boot:$EVENT_ID").commit()
        store.rebasePendingAfterClockChange(rebased, 2_000L)
        assertEquals(rebased + SmsDispatchStore.RETRY_DELAY_MS, store.status(EVENT_ID).retryAtMs)
        assertEquals(1, store.status(EVENT_ID).attempt)
    }

    @Test fun aBackwardsClockCannotBlockTestSmsForHours() {
        assertEquals(0L, store.reserveTestSend(1, 7_200_000L))
        assertEquals(60_000L, store.reserveTestSend(1, 1_000L))
        assertEquals(1L, store.reserveTestSend(1, 60_999L))
        assertEquals(0L, store.reserveTestSend(1, 61_000L))
    }
    companion object {
        private const val EVENT_ID = "emergency:100:1"
    }
}
