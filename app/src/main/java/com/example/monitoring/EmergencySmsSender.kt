package com.example.monitoring

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.example.data.Contact
import com.example.data.AppDatabase
import com.example.data.LifeLinkRepository

enum class SmsQueueResult { QUEUED, WAITING, ALREADY_RESOLVED, FAILED_FINAL }

class EmergencySmsSender(
    private val context: Context,
    private val dispatchStore: SmsDispatchStore = SmsDispatchStore(context),
    private val deviceManager: SmsDeviceManager = SmsDeviceManager(context),
    private val repository: LifeLinkRepository = LifeLinkRepository(AppDatabase.getDatabase(context))
) {
    suspend fun queue(
        eventId: String,
        contact: Contact,
        message: String,
        subscriptionId: Int,
        retryPolicy: SmsRetryPolicy = SmsRetryPolicy.EMERGENCY,
        nowMs: Long = System.currentTimeMillis()
    ): SmsQueueResult {
        dispatchStore.markQueuedTimeoutIfNeeded(eventId, nowMs)
        val current = dispatchStore.status(eventId)
        if (current.state == SmsDispatchState.SENT || current.state == SmsDispatchState.DELIVERED) {
            return SmsQueueResult.ALREADY_RESOLVED
        }
        if (current.state == SmsDispatchState.FAILED_FINAL) return SmsQueueResult.FAILED_FINAL
        if (current.state == SmsDispatchState.CANCELLED) return SmsQueueResult.ALREADY_RESOLVED
        return repository.withRegisteredContact(contact) {
            submit(eventId, contact, message, subscriptionId, retryPolicy, nowMs)
        } ?: run {
            dispatchStore.cancelRecipient(eventId, nowMs)
            SmsQueueResult.ALREADY_RESOLVED
        }
    }

    private fun submit(
        eventId: String,
        contact: Contact,
        message: String,
        subscriptionId: Int,
        retryPolicy: SmsRetryPolicy,
        nowMs: Long
    ): SmsQueueResult {
        val phone = contact.phoneNumber.filter { it.isDigit() || it == '+' }
        require(phone.length >= 8) { "Invalid emergency contact number" }
        val manager: android.telephony.SmsManager
        val parts: ArrayList<String>
        try {
            manager = deviceManager.managerFor(subscriptionId)
            parts = manager.divideMessage(message)
        } catch (error: Exception) {
            val failedAttempt = dispatchStore.beginAttempt(eventId, 1, retryPolicy, nowMs, subscriptionId = subscriptionId)
            if (failedAttempt != null) {
                dispatchStore.markQueueFailure(
                    eventId,
                    failedAttempt,
                    RESULT_QUEUE_EXCEPTION,
                    nowMs
                )
                val status = dispatchStore.status(eventId)
                if (status.state == SmsDispatchState.FAILED_RETRYABLE) {
                    SafetySmsRetryWorker.enqueueAt(context, eventId, status.retryAtMs)
                }
            }
            throw error
        }
        val attempt = dispatchStore.beginAttempt(eventId, parts.size, retryPolicy, nowMs, subscriptionId = subscriptionId)
            ?: return SmsQueueResult.WAITING

        try {
            val sentIntents = ArrayList<PendingIntent>(parts.size)
            val deliveredIntents = ArrayList<PendingIntent>(parts.size)
            parts.indices.forEach { partIndex ->
                sentIntents += statusIntent(
                    action = SmsStatusReceiver.ACTION_SMS_SENT,
                    eventId = eventId,
                    attempt = attempt,
                    partIndex = partIndex,
                    totalParts = parts.size
                )
                deliveredIntents += statusIntent(
                    action = SmsStatusReceiver.ACTION_SMS_DELIVERED,
                    eventId = eventId,
                    attempt = attempt,
                    partIndex = partIndex,
                    totalParts = parts.size
                )
            }
            manager.sendMultipartTextMessage(phone, null, parts, sentIntents, deliveredIntents)
        } catch (error: Exception) {
            dispatchStore.markQueueFailure(eventId, attempt, RESULT_QUEUE_EXCEPTION, nowMs)
            val status = dispatchStore.status(eventId)
            if (status.state == SmsDispatchState.FAILED_RETRYABLE) {
                SafetySmsRetryWorker.enqueueAt(context, eventId, status.retryAtMs)
            }
            throw error
        }
        SafetySmsRetryWorker.enqueueAt(
            context,
            eventId,
            nowMs + SmsDispatchStore.CALLBACK_TIMEOUT_MS
        )
        return SmsQueueResult.QUEUED
    }

    fun status(eventId: String, nowMs: Long = System.currentTimeMillis()): SmsDispatchStatus {
        dispatchStore.markQueuedTimeoutIfNeeded(eventId, nowMs)
        return dispatchStore.status(eventId)
    }

    private fun statusIntent(
        action: String,
        eventId: String,
        attempt: Int,
        partIndex: Int,
        totalParts: Int
    ): PendingIntent {
        val intent = Intent(context, SmsStatusReceiver::class.java).apply {
            this.action = action
            data = Uri.Builder()
                .scheme("lifelink")
                .authority("sms-status")
                .appendPath(action)
                .appendPath(eventId)
                .appendPath(attempt.toString())
                .appendPath(partIndex.toString())
                .build()
            putExtra(SmsStatusReceiver.EXTRA_EVENT_ID, eventId)
            putExtra(SmsStatusReceiver.EXTRA_ATTEMPT, attempt)
            putExtra(SmsStatusReceiver.EXTRA_PART_INDEX, partIndex)
            putExtra(SmsStatusReceiver.EXTRA_TOTAL_PARTS, totalParts)
        }
        val requestCode = 31 * eventId.hashCode() + 17 * attempt + 7 * partIndex + action.hashCode()
        // Only the explicit, non-exported delivery receiver needs the modem's PDU extras.
        val flags = when {
            action != SmsStatusReceiver.ACTION_SMS_DELIVERED -> PendingIntent.FLAG_IMMUTABLE
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> PendingIntent.FLAG_MUTABLE
            else -> 0
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or flags
        )
    }

    companion object {
        const val RESULT_QUEUE_EXCEPTION = -10_002

        fun emergencyEventId(deadlineMs: Long, contactId: Int): String =
            "emergency:$deadlineMs:$contactId"

        fun sosEventId(requestedAtMs: Long, contactId: Int): String =
            "sos:$requestedAtMs:$contactId"

        fun dailyEventId(dueAtMs: Long, contactId: Int): String =
            "daily:$dueAtMs:$contactId"

        fun testEventId(nowMs: Long, contactId: Int): String = "test:$nowMs:$contactId"
    }
}
