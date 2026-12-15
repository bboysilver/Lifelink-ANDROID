package com.example.monitoring

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.data.AppDatabase
import com.example.data.Contact
import com.example.data.MonitoringStore
import com.example.data.TestSmsVerificationState
import com.example.data.SafetyIncidentRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class SmsStatusReceiverTest {
    private lateinit var context: Context
    private lateinit var store: SmsDispatchStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SmsDispatchStore.FILE_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences("lifelink_monitoring", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        store = SmsDispatchStore(context)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @Test
    fun orderedBroadcastResultCodeIsPreservedForAsyncFailure() = runBlocking {
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L)!!

        sendSentCallback(
            attempt = attempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = SmsManager.RESULT_ERROR_NO_SERVICE
        )

        awaitState(SmsDispatchState.FAILED_RETRYABLE)
        assertEquals(SmsManager.RESULT_ERROR_NO_SERVICE, store.status(EVENT_ID).lastResultCode)
    }

    @Test
    fun multipartOrderedCallbacksBecomeSentAfterLastPart() = runBlocking {
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 2, nowMs = 1_000L)!!

        sendSentCallback(attempt, partIndex = 0, totalParts = 2, resultCode = Activity.RESULT_OK)
        sendSentCallback(attempt, partIndex = 1, totalParts = 2, resultCode = Activity.RESULT_OK)

        awaitState(SmsDispatchState.SENT)
    }


    @Test
    fun successfulTestSmsCallbackCompletesOnboardingVerification() = runBlocking {
        val eventId = "test:100:7"
        val monitoringStore = MonitoringStore(context)
        monitoringStore.markTestSmsPending(contactId = 7, eventId = eventId)
        val attempt = store.beginAttempt(eventId, totalParts = 1, nowMs = 1_000L)!!

        sendSentCallback(
            attempt = attempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = Activity.RESULT_OK,
            eventId = eventId
        )

        awaitState(SmsDispatchState.SENT, eventId)
        withTimeout(3_000L) {
            while (monitoringStore.testSmsVerification.state != TestSmsVerificationState.SUCCESS) {
                delay(10L)
            }
        }
        assertEquals(7, monitoringStore.testSmsVerification.contactId)
    }

    @Test
    fun dailyFailureSchedulesDurableRetryWork() = runBlocking {
        val eventId = "daily:200:1"
        val attempt = store.beginAttempt(eventId, totalParts = 1, nowMs = 1_000L)!!

        sendSentCallback(
            attempt = attempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = SmsManager.RESULT_ERROR_NO_SERVICE,
            eventId = eventId
        )

        awaitState(SmsDispatchState.FAILED_RETRYABLE, eventId)
        val work = withTimeout(3_000L) {
            var scheduled = emptyList<androidx.work.WorkInfo>()
            while (scheduled.isEmpty()) {
                scheduled = WorkManager.getInstance(context)
                    .getWorkInfosByTag(DailyCheckInWorker.WORK_TAG)
                    .get(3, TimeUnit.SECONDS)
                if (scheduled.isEmpty()) delay(10L)
            }
            scheduled
        }
        assertFalse(work.isEmpty())
    }
    @Test
    fun emergencyFailureSchedulesDurableSafetyRetryWork() = runBlocking {
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L)!!

        sendSentCallback(
            attempt = attempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = SmsManager.RESULT_ERROR_NO_SERVICE
        )

        awaitState(SmsDispatchState.FAILED_RETRYABLE)
        val work = withTimeout(3_000L) {
            var scheduled = emptyList<androidx.work.WorkInfo>()
            while (scheduled.isEmpty()) {
                scheduled = WorkManager.getInstance(context)
                    .getWorkInfosByTag(SafetySmsRetryWorker.WORK_TAG)
                    .get(3, TimeUnit.SECONDS)
                if (scheduled.isEmpty()) delay(10L)
            }
            scheduled
        }
        assertFalse(work.isEmpty())
    }

    @Suppress("DEPRECATION")
    @Test
    @org.robolectric.annotation.Config(sdk = [28])
    fun carrierFailureAndMissingReportsAreNotDeliveryEvidence() = runBlocking {
        val id = "test:100:1"
        val attempt = store.beginAttempt(id, 1, SmsRetryPolicy.ONE_SHOT)!!
        store.recordCallback(SmsCallbackStage.SENT, id, attempt, 0, 1, Activity.RESULT_OK)
        val pdu = "000201088100000000622151214365006221512153650040"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(64, android.telephony.SmsMessage.createFromPdu(pdu, "3gpp").status)
        val intent = Intent(context, SmsStatusReceiver::class.java).apply {
            action = SmsStatusReceiver.ACTION_SMS_DELIVERED
            putExtra(SmsStatusReceiver.EXTRA_EVENT_ID, id)
            putExtra(SmsStatusReceiver.EXTRA_ATTEMPT, attempt)
            putExtra(SmsStatusReceiver.EXTRA_PART_INDEX, 0)
            putExtra(SmsStatusReceiver.EXTRA_TOTAL_PARTS, 1)
            putExtra("format", "3gpp")
            putExtra("pdu", pdu)
        }
        assertEquals(SmsStatusReceiver.RESULT_UNCONFIRMED, SmsStatusReceiver.deliveryResult(Intent(), Activity.RESULT_OK))
        fun report(status: Byte) = Intent(intent).putExtra("pdu", pdu.copyOf().apply { this[lastIndex] = status })
        assertEquals(Activity.RESULT_OK, SmsStatusReceiver.deliveryResult(report(0), Activity.RESULT_OK))
        assertEquals(SmsStatusReceiver.RESULT_UNCONFIRMED, SmsStatusReceiver.deliveryResult(report(32), Activity.RESULT_OK))
        assertEquals(SmsStatusReceiver.RESULT_DELIVERY_FAILED, SmsStatusReceiver.deliveryResult(intent, Activity.RESULT_OK))
        context.sendOrderedBroadcast(intent, null, NO_OP_RECEIVER, null, Activity.RESULT_OK, null, null)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        withTimeout(3_000L) {
            while (store.status(id).state == SmsDispatchState.SENT &&
                store.status(id).lastResultCode == Activity.RESULT_OK) delay(10)
        }
        assertEquals(SmsDispatchState.SENT, store.status(id).state)
    }

    private fun sendSentCallback(
        attempt: Int,
        partIndex: Int,
        totalParts: Int,
        resultCode: Int,
        eventId: String = EVENT_ID
    ) {
        val intent = Intent(context, SmsStatusReceiver::class.java).apply {
            action = SmsStatusReceiver.ACTION_SMS_SENT
            putExtra(SmsStatusReceiver.EXTRA_EVENT_ID, eventId)
            putExtra(SmsStatusReceiver.EXTRA_CONTACT_NAME, "보호자")
            putExtra(SmsStatusReceiver.EXTRA_PHONE_SUFFIX, "1234")
            putExtra(SmsStatusReceiver.EXTRA_ATTEMPT, attempt)
            putExtra(SmsStatusReceiver.EXTRA_PART_INDEX, partIndex)
            putExtra(SmsStatusReceiver.EXTRA_TOTAL_PARTS, totalParts)
        }
        context.sendOrderedBroadcast(
            intent,
            null,
            NO_OP_RECEIVER,
            null,
            resultCode,
            null,
            null
        )
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private suspend fun awaitState(expected: SmsDispatchState, eventId: String = EVENT_ID) {
        withTimeout(3_000L) {
            while (store.status(eventId).state != expected) delay(10L)
        }
    }

    @Test
    fun callbackPersistsRecipientStateAndQueuesTheRetryWorker() = runBlocking {
        val database = AppDatabase.getDatabase(context)
        kotlinx.coroutines.withContext(Dispatchers.IO) { database.clearAllTables() }
        val incidents = SafetyIncidentRepository(database)
        incidents.getOrCreate(
            incidentId = "emergency:200",
            type = "emergency",
            occurredAtMs = 200L,
            deviceAlias = "사용자 폰",
            message = "고정된 긴급 메시지",
            batteryPercent = 10,
            subscriptionId = 1,
            contacts = listOf(Contact(id = 1, name = "보호자", phoneNumber = "01012345678")),
            nowMs = 500L
        )
        val attempt = store.beginAttempt(EVENT_ID, totalParts = 1, nowMs = 1_000L)!!

        sendSentCallback(
            attempt = attempt,
            partIndex = 0,
            totalParts = 1,
            resultCode = SmsManager.RESULT_ERROR_NO_SERVICE
        )

        awaitState(SmsDispatchState.FAILED_RETRYABLE)
        val recipient = withTimeout(3_000L) {
            var saved = incidents.recipient(EVENT_ID)
            while (saved?.dispatchState != SmsDispatchState.FAILED_RETRYABLE.name) {
                delay(10L)
                saved = incidents.recipient(EVENT_ID)
            }
            saved
        }
        assertEquals(1, recipient?.attemptCount)
        val work = WorkManager.getInstance(context)
            .getWorkInfosByTag(SafetySmsRetryWorker.WORK_TAG)
            .get(3, TimeUnit.SECONDS)
        assertFalse(work.isEmpty())
    }
    companion object {
        private const val EVENT_ID = "emergency:200:1"
        private val NO_OP_RECEIVER = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = Unit
        }
    }
}
