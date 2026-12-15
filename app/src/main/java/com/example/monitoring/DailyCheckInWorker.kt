package com.example.monitoring

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.MainActivity
import com.example.data.AppDatabase
import com.example.data.DailyCheckInPhase
import com.example.data.LifeLinkRepository
import com.example.data.MonitoringStore
import com.example.data.SafetyIncidentRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

class DailyCheckInWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = try {
        val result = DailyCheckInTask(applicationContext).run(restorePrompt = inputData.getBoolean(KEY_RESTORE_PROMPT, false))
        result.nextRunAtMs?.let { enqueueAt(applicationContext, result.dueAtMs, it) }
        Result.success()
    } catch (error: CancellationException) {
        throw error
    } catch (error: RuntimeException) {
        MonitoringStore(applicationContext).dailyCheckInError =
            error.message ?: "매일 안부 확인 작업을 처리하지 못했습니다."
        Result.retry()
    }

    companion object {
        private const val WORK_PREFIX = "lifelink-daily-check-in"
        internal const val WORK_TAG = "lifelink-daily-check-in-work"
        private const val KEY_RESTORE_PROMPT = "restore_prompt"

        fun enqueueFromAlarm(context: Context, action: String) {
            val dueAtMs = MonitoringStore(context).dailyCheckInStatus().dueAtMs
            enqueue(
                context = context,
                uniqueName = "$WORK_PREFIX:alarm:$action:$dueAtMs",
                delayMs = 0L
            )
        }

        fun enqueueFromRecovery(context: Context) {
            val status = MonitoringStore(context).dailyCheckInStatus()
            enqueue(
                context = context,
                uniqueName = "$WORK_PREFIX:recovery:${status.dueAtMs}",
                delayMs = 0L,
                restorePrompt = true
            )
        }

        fun enqueueForSmsStatus(
            context: Context,
            eventId: String,
            outcome: SmsCallbackOutcome,
            retryAtMs: Long = 0L
        ) {
            val nowMs = System.currentTimeMillis()
            val delayMs = if (outcome == SmsCallbackOutcome.FAILED_RETRYABLE) {
                (retryAtMs - nowMs).coerceAtLeast(1_000L)
            } else {
                0L
            }
            enqueue(
                context = context,
                uniqueName = "$WORK_PREFIX:callback:$eventId:${outcome.name}:$retryAtMs",
                delayMs = delayMs
            )
        }

        fun enqueueAt(context: Context, dueAtMs: Long, runAtMs: Long) {
            val normalizedRunAtMs = (runAtMs / 1_000L) * 1_000L
            enqueue(
                context = context,
                uniqueName = "$WORK_PREFIX:follow-up:$dueAtMs:$normalizedRunAtMs",
                delayMs = (runAtMs - System.currentTimeMillis()).coerceAtLeast(1_000L)
            )
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag(WORK_TAG)
        }

        private fun enqueue(
            context: Context,
            uniqueName: String,
            delayMs: Long,
            restorePrompt: Boolean = false
        ) {
            val request = OneTimeWorkRequestBuilder<DailyCheckInWorker>()
                .setInputData(Data.Builder().putBoolean(KEY_RESTORE_PROMPT, restorePrompt).build())
                .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .addTag(WORK_TAG)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                uniqueName,
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}

internal data class DailyCheckInRunResult(
    val dueAtMs: Long,
    val nextRunAtMs: Long? = null
)

internal class DailyCheckInTask(
    context: Context,
    private val store: MonitoringStore = MonitoringStore(context.applicationContext),
    private val repository: LifeLinkRepository = LifeLinkRepository(
        AppDatabase.getDatabase(context.applicationContext)
    ),
    private val incidents: SafetyIncidentRepository = SafetyIncidentRepository(
        AppDatabase.getDatabase(context.applicationContext)
    )
) {
    private val appContext = context.applicationContext

    suspend fun run(
        nowMs: Long = System.currentTimeMillis(),
        restorePrompt: Boolean = false,
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime()
    ): DailyCheckInRunResult {
        val status = store.dailyCheckInStatus(nowMs, elapsedRealtimeMs)
        return when (status.phase) {
            DailyCheckInPhase.DUE -> {
                if (!SafetyNotificationCapability.canPost(appContext)) {
                    skipBecauseNotificationsAreBlocked(status.dueAtMs)
                } else if (!store.wasDailyCheckInPrompted(status.dueAtMs)) {
                    store.dailyCheckInError = ""
                    if (store.markDailyCheckInPrompted(status.dueAtMs, nowMs, elapsedRealtimeMs)) {
                        showPromptNotification(status.dueAtMs)
                        DailyCheckInScheduler(appContext).ensureScheduled(nowMs, elapsedRealtimeMs)
                        repository.insertLog("DAILY_CHECK_IN", "오늘의 안부 확인을 요청했습니다.")
                    }
                } else if (restorePrompt) {
                    showPromptNotification(status.dueAtMs, silent = true)
                    repository.insertLog("DAILY_CHECK_IN", "기기 재시작 후 안부 확인 알림을 다시 표시했습니다.")
                }
                DailyCheckInRunResult(status.dueAtMs)
            }
            DailyCheckInPhase.OVERDUE -> {
                when {
                    !SafetyNotificationCapability.canPost(appContext) -> {
                        skipBecauseNotificationsAreBlocked(status.dueAtMs)
                        DailyCheckInRunResult(status.dueAtMs)
                    }
                    !store.wasDailyCheckInPrompted(status.dueAtMs) -> {
                        val deferredDueAtMs = store.deferDailyCheckInToNow(nowMs)
                        if (store.markDailyCheckInPrompted(deferredDueAtMs, nowMs, elapsedRealtimeMs)) {
                            showPromptNotification(deferredDueAtMs)
                            DailyCheckInScheduler(appContext).ensureScheduled(nowMs, elapsedRealtimeMs)
                            repository.insertLog(
                                "DAILY_CHECK_IN",
                                "표시되지 않은 안부 확인을 지금부터 다시 시작했습니다."
                            )
                        }
                        DailyCheckInRunResult(deferredDueAtMs)
                    }
                    store.wasDailyCheckInAlerted(status.dueAtMs) ->
                        DailyCheckInRunResult(status.dueAtMs)
                    else -> dispatchMissedCheckIn(status.dueAtMs, nowMs, elapsedRealtimeMs)
                }
            }
            else -> DailyCheckInRunResult(status.dueAtMs)
        }
    }

    private suspend fun skipBecauseNotificationsAreBlocked(dueAtMs: Long) {
        val message = "알림이 꺼져 있어 안부 확인 문자를 보내지 않았습니다. 알림 권한과 채널을 확인해 주세요."
        store.dailyCheckInError = message
        store.advanceDailyCheckIn(dueAtMs)
        DailyCheckInScheduler(appContext).ensureScheduled()
        NotificationManagerCompat.from(appContext).cancel(DAILY_NOTIFICATION_ID)
        repository.insertLog("SYSTEM_ERROR", message)
    }

    private suspend fun dispatchMissedCheckIn(
        dueAtMs: Long,
        nowMs: Long,
        elapsedRealtimeMs: Long
    ): DailyCheckInRunResult {
        val incidentId = "${SafetySmsEventType.DAILY.wireName}:$dueAtMs"
        val existingSnapshot = incidents.get(incidentId)
        val contactsForNewIncident = if (existingSnapshot == null) {
            repository.allContacts.first().take(3)
        } else {
            emptyList()
        }
        if (!isCurrentOverdue(dueAtMs, nowMs, elapsedRealtimeMs)) return DailyCheckInRunResult(dueAtMs)
        if (existingSnapshot == null && contactsForNewIncident.isEmpty()) {
            return blocked(
                dueAtMs,
                nowMs,
                "등록된 긴급 연락처가 없어 안부 미응답 문자를 보낼 수 없습니다."
            )
        }
        if (
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.SEND_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return blocked(
                dueAtMs,
                nowMs,
                "문자 권한이 없어 안부 미응답 문자를 보낼 수 없습니다."
            )
        }

        val snapshot = existingSnapshot ?: run {
            val smsSetup = SmsDeviceManager(appContext, store).inspect()
            if (smsSetup !is SmsSetupState.Ready) {
                return blocked(dueAtMs, nowMs, smsSetup.userMessage())
            }
            if (!isCurrentOverdue(dueAtMs, nowMs, elapsedRealtimeMs)) return DailyCheckInRunResult(dueAtMs)
            incidents.getOrCreate(
                incidentId = incidentId,
                type = SafetySmsEventType.DAILY.wireName,
                occurredAtMs = dueAtMs,
                deviceAlias = store.deviceAlias,
                message = EmergencyMessageBuilder.buildDailyCheckInMissed(
                    store.deviceAlias, dueAtMs, store.snapshot(nowMs).lastActivityMs,
                    directOnly = store.dailyDirectOnly
                ),
                batteryPercent = null,
                subscriptionId = smsSetup.line.subscriptionId,
                contacts = contactsForNewIncident,
                nowMs = nowMs
            )
        }

        if (snapshot.recipients.isEmpty()) {
            return blocked(dueAtMs, nowMs, "안부 미응답 문자 수신자 기록이 없습니다.")
        }

        val sender = EmergencySmsSender(appContext, repository = repository)
        if (!isCurrentOverdue(dueAtMs, nowMs, elapsedRealtimeMs)) {
            incidents.completeAndRedact(incidentId, nowMs)
            repository.insertLog("SMS_CANCELLED", "응답 또는 설정 변경으로 안부 미응답 문자의 추가 발송을 취소했습니다.")
            return DailyCheckInRunResult(dueAtMs)
        }
        var queuedAny = false
        snapshot.recipients.forEach { recipient ->
            if (!isCurrentOverdue(dueAtMs, nowMs, elapsedRealtimeMs)) {
                incidents.completeAndRedact(incidentId, nowMs)
                return DailyCheckInRunResult(dueAtMs)
            }
            try {
                if (
                    sender.queue(
                        eventId = recipient.eventId,
                        contact = recipient.asContact(),
                        message = snapshot.incident.message,
                        subscriptionId = snapshot.incident.subscriptionId,
                        nowMs = nowMs
                    ) == SmsQueueResult.QUEUED
                ) {
                    queuedAny = true
                    repository.insertLog(
                        "SMS_QUEUED",
                        "보호자 안부 미응답 문자 결과를 기다리고 있습니다."
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                repository.insertLog(
                    "SMS_FAILED",
                    "보호자 안부 미응답 문자 요청에 실패했습니다.",
                    error.javaClass.simpleName
                )
            }
            incidents.recordStatus(recipient.eventId, sender.status(recipient.eventId, nowMs))
        }

        val statuses = snapshot.recipients.map { sender.status(it.eventId, nowMs) }
        if (statuses.all { it.isResolved }) {
            if (store.dailyNextDueAtMs == dueAtMs) {
                store.markDailyCheckInAlerted(dueAtMs)
                store.advanceDailyCheckIn(dueAtMs, nowMs)
                store.dailyCheckInError = ""
                NotificationManagerCompat.from(appContext).cancel(DAILY_NOTIFICATION_ID)
            }
            incidents.completeAndRedact(incidentId, nowMs)
            DailyCheckInScheduler(appContext).ensureScheduled(nowMs, elapsedRealtimeMs)
            SafetySmsStatusNotifier.showCompletion(appContext, SafetySmsEventType.DAILY, statuses, incidentId)
            return DailyCheckInRunResult(dueAtMs)
        }

        if (queuedAny) {
            val format = java.text.SimpleDateFormat("MM/dd HH:mm:ss", java.util.Locale.KOREA)
            repository.insertLog("DAILY_DISPATCH", "매일 안부 확인 미응답 문자 발송 요청",
                "설정: ${store.dailyCheckInHour}시, 요청 기준: ${format.format(java.util.Date(dueAtMs))}, " +
                    "응답 마감: ${format.format(java.util.Date(store.dailyResponseDeadlineAtMs))}")
        }
        val nextRunAtMs = statuses
            .filterNot { it.isResolved }
            .map { smsStatus ->
                when (smsStatus.state) {
                    SmsDispatchState.QUEUED ->
                        smsStatus.updatedAtMs + SmsDispatchStore.CALLBACK_TIMEOUT_MS
                    SmsDispatchState.FAILED_RETRYABLE -> smsStatus.retryAtMs
                    else -> nowMs + BLOCKED_RETRY_MS
                }
            }
            .minOrNull()
            ?.coerceAtLeast(nowMs + 1_000L)
        return DailyCheckInRunResult(dueAtMs, nextRunAtMs)
    }
    private fun isCurrentOverdue(dueAtMs: Long, nowMs: Long, elapsedRealtimeMs: Long): Boolean {
        val current = store.dailyCheckInStatus(nowMs, elapsedRealtimeMs)
        return current.phase == DailyCheckInPhase.OVERDUE && current.dueAtMs == dueAtMs &&
            store.wasDailyCheckInPrompted(dueAtMs)
    }
    private suspend fun blocked(
        dueAtMs: Long,
        nowMs: Long,
        message: String
    ): DailyCheckInRunResult {
        if (store.dailyCheckInError != message) {
            store.dailyCheckInError = message
            repository.insertLog("SMS_FAILED", message)
            showStatusNotification("안부 확인 문자 전송 대기", message)
        }
        return DailyCheckInRunResult(dueAtMs, nowMs + BLOCKED_RETRY_MS)
    }

    private fun showPromptNotification(dueAtMs: Long, silent: Boolean = false) {
        createAlertChannel()
        val safeIntent = PendingIntent.getBroadcast(
            appContext,
            2,
            Intent(appContext, DailyCheckInReceiver::class.java)
                .setAction(DailyCheckInReceiver.ACTION_SAFE)
                .setData("lifelink://daily-response/$dueAtMs".toUri())
                .putExtra(DailyCheckInReceiver.EXTRA_DUE_AT, dueAtMs),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val instruction = if (store.dailyDirectOnly) "꼭 ‘괜찮아요’를 눌러 주세요."
            else "‘괜찮아요’를 누르거나 활동이 감지되면 완료됩니다."
        val notice = "${deadlineNotice(store.dailyResponseDeadlineAtMs)} · $instruction"
        val notification = NotificationCompat.Builder(
            appContext,
            SafetyNotificationCapability.ALERT_CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("오늘도 괜찮으신가요?")
            .setContentText(notice)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice))
            .setWhen(store.dailyResponseDeadlineAtMs).setUsesChronometer(true).setChronometerCountDown(true)
            .setContentIntent(launchAppIntent())
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setOnlyAlertOnce(true)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
            .setNumber(0)
            .setSilent(silent)
            .setAutoCancel(false)
            .addAction(confirmedAction("괜찮아요", safeIntent))
            .build()
        notifyIfAllowed(DAILY_NOTIFICATION_ID, notification)
    }

    private fun showStatusNotification(title: String, body: String) {
        createAlertChannel()
        val notification = NotificationCompat.Builder(
            appContext,
            SafetyNotificationCapability.ALERT_CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(launchAppIntent())
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setOnlyAlertOnce(true)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
            .setNumber(0)
            .setAutoCancel(false)
            .build()
        notifyIfAllowed(ALERT_NOTIFICATION_ID, notification)
    }

    private fun launchAppIntent(): PendingIntent = PendingIntent.getActivity(
        appContext,
        0,
        MainActivity.openIntent(appContext),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    @SuppressLint("MissingPermission")
    private fun notifyIfAllowed(id: Int, notification: android.app.Notification) {
        if (SafetyNotificationCapability.canPost(appContext)) {
            NotificationManagerCompat.from(appContext).notify(id, notification)
        }
    }

    private fun createAlertChannel() {
        SafetyNotificationCapability.createAlertChannel(appContext)
    }

    companion object {
        private const val ALERT_NOTIFICATION_ID = 1008
        internal const val DAILY_NOTIFICATION_ID = 1003
        private const val BLOCKED_RETRY_MS = 30 * 60 * 1_000L
    }
}
