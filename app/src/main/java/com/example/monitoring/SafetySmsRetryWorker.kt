package com.example.monitoring

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.AppDatabase
import com.example.data.Contact
import com.example.data.LifeLinkRepository
import com.example.data.MonitoringStore
import com.example.data.TestSmsVerificationState
import com.example.data.SafetyIncidentRepository
import com.example.data.SafetyIncidentSnapshot
import com.example.data.SafetyRecipient
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

internal enum class SafetySmsEventType(val wireName: String) {
    EMERGENCY("emergency"),
    SOS("sos"),
    DAILY("daily")
}

internal data class SafetySmsEvent(
    val type: SafetySmsEventType,
    val occurredAtMs: Long,
    val contactId: Int
) {
    val incidentId: String
        get() = "${type.wireName}:$occurredAtMs"

    companion object {
        fun parse(eventId: String): SafetySmsEvent? {
            val parts = eventId.split(':')
            if (parts.size != 3) return null
            val type = SafetySmsEventType.entries.firstOrNull { it.wireName == parts[0] }
                ?: return null
            val occurredAtMs = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
            val contactId = parts[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
            return SafetySmsEvent(type, occurredAtMs, contactId)
        }
    }
}

class SafetySmsRetryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = try {
        // TIME_SET can be missed while force-stopped; recovery must not trust old wall deadlines.
        SmsDispatchStore(applicationContext).rebasePendingAfterClockChange()
        val task = SafetySmsRetryTask(applicationContext)
        val requestedEventId = inputData.getString(KEY_EVENT_ID)
        val eventIds = requestedEventId?.let(::listOf) ?: task.pendingEventIds()
        eventIds.forEach { eventId ->
            task.run(eventId)?.let { nextRunAtMs ->
                enqueueAt(applicationContext, eventId, nextRunAtMs)
            }
        }
        Result.success()
    } catch (error: CancellationException) {
        throw error
    } catch (_: RuntimeException) {
        Result.retry()
    }

    companion object {
        private const val WORK_PREFIX = "lifelink-safety-sms"
        private const val RECOVERY_WORK_NAME = "$WORK_PREFIX:recovery"
        internal const val WORK_TAG = "lifelink-safety-sms-work"
        private const val KEY_EVENT_ID = "event_id"

        fun enqueueAt(context: Context, eventId: String, runAtMs: Long) {
            if (SafetySmsEvent.parse(eventId) == null && !SmsDispatchStore.isTestEvent(eventId)) return
            val request = OneTimeWorkRequestBuilder<SafetySmsRetryWorker>()
                .setInputData(Data.Builder().putString(KEY_EVENT_ID, eventId).build())
                .setInitialDelay(
                    (runAtMs - System.currentTimeMillis()).coerceAtLeast(1_000L),
                    TimeUnit.MILLISECONDS
                )
                .addTag(WORK_TAG)
                .build()
            workManager(context)?.enqueueUniqueWork(
                "$WORK_PREFIX:$eventId",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        fun enqueueRecovery(context: Context) {
            val request = OneTimeWorkRequestBuilder<SafetySmsRetryWorker>()
                .addTag(WORK_TAG)
                .build()
            workManager(context)?.enqueueUniqueWork(
                RECOVERY_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
        }

        private fun workManager(context: Context): WorkManager? = try {
            WorkManager.getInstance(context.applicationContext)
        } catch (error: IllegalStateException) {
            Log.e(WORK_TAG, "WorkManager is unavailable; the foreground loop will retry", error)
            null
        }
    }
}

internal class SafetySmsRetryTask(
    context: Context,
    private val store: MonitoringStore = MonitoringStore(context.applicationContext),
    private val incidents: SafetyIncidentRepository = SafetyIncidentRepository(
        AppDatabase.getDatabase(context.applicationContext)
    )
) {
    private val appContext = context.applicationContext
    private val repository = LifeLinkRepository(AppDatabase.getDatabase(appContext))

    suspend fun pendingEventIds(): List<String> = buildList {
        addAll(incidents.pendingRecipients().map(SafetyRecipient::eventId))
        val test = store.testSmsVerification
        if (test.state == TestSmsVerificationState.PENDING && SmsDispatchStore.isTestEvent(test.eventId)) {
            add(test.eventId)
        }
    }

    suspend fun run(eventId: String, nowMs: Long = System.currentTimeMillis()): Long? {
        if (SmsDispatchStore.isTestEvent(eventId)) {
            val dispatch = SmsDispatchStore(appContext)
            dispatch.markQueuedTimeoutIfNeeded(eventId, nowMs)
            val status = dispatch.status(eventId)
            when (status.state) {
                SmsDispatchState.SENT, SmsDispatchState.DELIVERED -> store.recordTestSmsResult(
                    eventId, TestSmsVerificationState.SUCCESS, "시험 문자 발송이 확인되었습니다."
                )
                SmsDispatchState.FAILED_FINAL -> store.recordTestSmsResult(
                    eventId, TestSmsVerificationState.FAILED,
                    "시험 문자 발송을 확인하지 못했습니다. 보호자 수신 여부와 SIM 상태를 확인한 뒤 다시 시도해 주세요."
                )
                SmsDispatchState.NOT_QUEUED -> {
                    val test = store.testSmsVerification
                    if (test.eventId != eventId || test.state != TestSmsVerificationState.PENDING) return null
                    // The app may have stopped before persisting the one-shot modem attempt.
                    val requestedAt = eventId.split(':').getOrNull(1)?.toLongOrNull()
                    if (requestedAt != null && requestedAt in 1..nowMs &&
                        nowMs - requestedAt < SmsDispatchStore.CALLBACK_TIMEOUT_MS
                    ) return requestedAt + SmsDispatchStore.CALLBACK_TIMEOUT_MS
                    store.recordTestSmsResult(
                        eventId, TestSmsVerificationState.FAILED,
                        "시험 문자의 발송 여부를 확인하지 못했습니다. 보호자 수신 여부를 확인한 뒤 다시 시도해 주세요."
                    )
                }
                else -> Unit
            }
            return if (status.state == SmsDispatchState.QUEUED) {
                status.updatedAtMs + SmsDispatchStore.CALLBACK_TIMEOUT_MS
            } else null
        }
        val event = SafetySmsEvent.parse(eventId) ?: return null
        val snapshot = incidents.get(event.incidentId) ?: return null
        val sender = EmergencySmsSender(appContext)
        if (snapshot.incident.completedAtMs != null) {
            // Late successful callbacks can correct a final timeout. Never reopen or resend it.
            if (SafetySmsStatusNotifier.hasFailureNotice(appContext, event.incidentId)) {
                val statuses = snapshot.recipients.map { recipient ->
                    sender.status(recipient.eventId, nowMs).also { incidents.recordStatus(recipient.eventId, it) }
                }
                SafetySmsStatusNotifier.showCompletion(appContext, event.type, statuses, event.incidentId)
            }
            return null
        }
        val recipient = snapshot.recipients.firstOrNull { it.eventId == eventId } ?: return null

        val superseded = when (event.type) {
            SafetySmsEventType.EMERGENCY -> !store.desiredEnabled || store.inactivityEventMs != event.occurredAtMs
            SafetySmsEventType.DAILY -> !store.dailyCheckInEnabled || store.dailyNextDueAtMs != event.occurredAtMs
            SafetySmsEventType.SOS -> false
        }
        if (superseded && (event.type == SafetySmsEventType.DAILY ||
            snapshot.recipients.all { sender.status(it.eventId, nowMs).attempt == 0 })
        ) {
            // Recovery must not start a never-sent alert from a superseded deadline.
            // Already attempted incidents keep their retry/delivery tracking.
            incidents.completeAndRedact(event.incidentId, nowMs)
            return null
        }

        if (recipient.phoneNumber.isBlank()) SmsDispatchStore(appContext).cancelRecipient(eventId, nowMs)
        var status = sender.status(eventId, nowMs)
        incidents.recordStatus(eventId, status)
        if (status.isResolved) {
            finalizeIfResolved(event, snapshot, nowMs)
            return null
        }
        if (
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.SEND_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return nowMs + BLOCKED_RETRY_MS
        }

        if (event.type == SafetySmsEventType.DAILY &&
            (!store.dailyCheckInEnabled || store.dailyNextDueAtMs != event.occurredAtMs)
        ) {
            incidents.completeAndRedact(event.incidentId, nowMs)
            return null
        }

        try {
            sender.queue(
                eventId = eventId,
                contact = recipient.asContact(),
                message = snapshot.incident.message,
                subscriptionId = snapshot.incident.subscriptionId,
                nowMs = nowMs
            )
        } catch (error: RuntimeException) {
            Log.e(SafetySmsRetryWorker.WORK_TAG, "Unable to queue immutable safety incident", error)
        }
        status = sender.status(eventId, nowMs)
        incidents.recordStatus(eventId, status)
        finalizeIfResolved(event, snapshot, nowMs)
        return when (status.state) {
            SmsDispatchState.QUEUED -> status.updatedAtMs + SmsDispatchStore.CALLBACK_TIMEOUT_MS
            SmsDispatchState.FAILED_RETRYABLE -> status.retryAtMs
            SmsDispatchState.NOT_QUEUED -> nowMs + BLOCKED_RETRY_MS
            else -> null
        }
    }

    private suspend fun finalizeIfResolved(
        event: SafetySmsEvent,
        originalSnapshot: SafetyIncidentSnapshot,
        nowMs: Long
    ) {
        val snapshot = incidents.get(event.incidentId) ?: originalSnapshot
        if (snapshot.incident.completedAtMs != null) return
        val sender = EmergencySmsSender(appContext)
        val statuses = snapshot.recipients.map { recipient ->
            sender.status(recipient.eventId, nowMs).also { status ->
                incidents.recordStatus(recipient.eventId, status)
            }
        }
        if (statuses.isEmpty() || statuses.any { !it.isResolved }) return

        if (event.type != SafetySmsEventType.DAILY || store.dailyNextDueAtMs == event.occurredAtMs) {
            SafetySmsStatusNotifier.showCompletion(appContext, event.type, statuses, event.incidentId)
        }

        when (event.type) {
            SafetySmsEventType.EMERGENCY -> {
                if (store.markEmergency(event.occurredAtMs)) {
                    repository.insertLog("INACTIVITY_CYCLE_CLOSED", "무활동 경고 처리 후 새 활동 확인을 기다립니다.",
                        "같은 무활동 경고는 새로 반복하지 않습니다. 새 활동이 확인되어야 다음 설정 시간을 계산합니다. 발송 성공 여부는 문자 결과 기록을 확인해 주세요.")
                }
            }
            SafetySmsEventType.SOS -> store.completeActiveSos(event.occurredAtMs)
            SafetySmsEventType.DAILY -> {
                if (store.dailyNextDueAtMs == event.occurredAtMs) {
                    store.markDailyCheckInAlerted(event.occurredAtMs)
                    store.advanceDailyCheckIn(event.occurredAtMs, nowMs)
                    store.dailyCheckInError = ""
                    DailyCheckInScheduler(appContext).ensureScheduled(nowMs)
                    NotificationManagerCompat.from(appContext).cancel(DailyCheckInTask.DAILY_NOTIFICATION_ID)
                }
            }
        }
        incidents.completeAndRedact(event.incidentId, nowMs)
    }

    companion object {
        private const val BLOCKED_RETRY_MS = 30 * 60 * 1_000L
    }
}

internal fun SafetyRecipient.asContact(): Contact = Contact(
    id = contactId,
    name = name,
    phoneNumber = phoneNumber,
    createdAt = updatedAtMs
)

internal suspend fun SafetyIncidentRepository.recordStatus(
    eventId: String,
    status: SmsDispatchStatus
) {
    updateRecipientStatus(
        eventId = eventId,
        attemptCount = status.attempt,
        dispatchState = status.state.name,
        updatedAtMs = status.updatedAtMs
    )
}
