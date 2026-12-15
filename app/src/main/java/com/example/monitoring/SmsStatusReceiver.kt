package com.example.monitoring

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.telephony.SmsMessage
import com.example.data.AppDatabase
import com.example.data.LifeLinkRepository
import com.example.data.MonitoringStore
import com.example.data.TestSmsVerificationState
import com.example.data.SafetyIncidentRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SmsStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val eventId = intent.getStringExtra(EXTRA_EVENT_ID) ?: return
        val attempt = intent.getIntExtra(EXTRA_ATTEMPT, 0)
        val partIndex = intent.getIntExtra(EXTRA_PART_INDEX, -1)
        val totalParts = intent.getIntExtra(EXTRA_TOTAL_PARTS, 0)
        if (attempt <= 0 || partIndex !in 0 until totalParts) return

        // BroadcastReceiver 결과는 goAsync() 전에 캡처해야 비동기 처리 중에도 보존된다.
        val broadcastResult = resultCode
        val callbackStage = when (intent.action) {
            ACTION_SMS_SENT -> SmsCallbackStage.SENT
            ACTION_SMS_DELIVERED -> SmsCallbackStage.DELIVERED
            else -> return
        }
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val callbackResultCode = if (callbackStage == SmsCallbackStage.DELIVERED) {
                    deliveryResult(intent, broadcastResult)
                } else broadcastResult
                val dispatchStore = SmsDispatchStore(context.applicationContext)
                val outcome = dispatchStore.recordCallback(
                    stage = callbackStage,
                    eventId = eventId,
                    attempt = attempt,
                    partIndex = partIndex,
                    totalParts = totalParts,
                    resultCode = callbackResultCode
                )
                val status = dispatchStore.status(eventId)
                if (outcome != SmsCallbackOutcome.PENDING && outcome != SmsCallbackOutcome.IGNORED) {
                    if (SmsDispatchStore.isDailyEvent(eventId)) {
                        DailyCheckInWorker.enqueueForSmsStatus(
                            context = context.applicationContext,
                            eventId = eventId,
                            outcome = outcome,
                            retryAtMs = status.retryAtMs
                        )
                    } else if (SafetySmsEvent.parse(eventId) != null) {
                        val runAtMs = if (outcome == SmsCallbackOutcome.FAILED_RETRYABLE) {
                            status.retryAtMs
                        } else {
                            System.currentTimeMillis()
                        }
                        SafetySmsRetryWorker.enqueueAt(
                            context = context.applicationContext,
                            eventId = eventId,
                            runAtMs = runAtMs
                        )
                    }
                }
                SafetySmsEvent.parse(eventId)?.let { event ->
                    val incidents = SafetyIncidentRepository(AppDatabase.getDatabase(context.applicationContext))
                    incidents.recordStatus(eventId, status)
                    // Reports may arrive after the last SENT callback closed the incident.
                    if (status.deliveryFailed || outcome == SmsCallbackOutcome.DELIVERED &&
                        SafetySmsStatusNotifier.hasFailureNotice(context, event.incidentId)
                    ) {
                        incidents.get(event.incidentId)?.let { snapshot ->
                            SafetySmsStatusNotifier.showCompletion(context, event.type,
                                snapshot.recipients.map { dispatchStore.status(it.eventId) }, event.incidentId)
                        }
                    }
                }
                recordTestVerification(context.applicationContext, eventId, outcome)
                logOutcome(
                    context = context.applicationContext,
                    eventId = eventId,
                    outcome = outcome,
                    resultCode = callbackResultCode
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun recordTestVerification(
        context: Context,
        eventId: String,
        outcome: SmsCallbackOutcome
    ) {
        if (!SmsDispatchStore.isTestEvent(eventId)) return
        val store = MonitoringStore(context)
        when (outcome) {
            SmsCallbackOutcome.SENT,
            SmsCallbackOutcome.DELIVERED -> store.recordTestSmsResult(
                eventId,
                TestSmsVerificationState.SUCCESS,
                "시험 문자 발송이 확인되었습니다."
            )
            SmsCallbackOutcome.FAILED_RETRYABLE,
            SmsCallbackOutcome.FAILED_FINAL -> store.recordTestSmsResult(
                eventId,
                TestSmsVerificationState.FAILED,
                "시험 문자 발송에 실패했습니다. SIM과 통신 상태를 확인한 뒤 다시 시도해 주세요."
            )
            SmsCallbackOutcome.DELIVERY_UNCONFIRMED,
            SmsCallbackOutcome.PENDING,
            SmsCallbackOutcome.IGNORED -> Unit
        }
    }

    private suspend fun logOutcome(
        context: Context,
        eventId: String,
        outcome: SmsCallbackOutcome,
        resultCode: Int
    ) {
        val repository = LifeLinkRepository(AppDatabase.getDatabase(context))
        val isTest = SmsDispatchStore.isTestEvent(eventId)
        val event = SafetySmsEvent.parse(eventId)
        val target = if (isTest) "보호자 시험 문자" else "보호자 문자"
        val dailyNoLongerPending = event?.type == SafetySmsEventType.DAILY &&
            MonitoringStore(context).let { !it.dailyCheckInEnabled || it.dailyNextDueAtMs != event.occurredAtMs }
        when (outcome) {
            SmsCallbackOutcome.SENT -> repository.insertLog(
                "SMS_SENT",
                "$target 발송이 확인되었습니다."
            )
            SmsCallbackOutcome.DELIVERED -> repository.insertLog(
                "SMS_DELIVERED",
                "$target 전달이 확인되었습니다."
            )
            SmsCallbackOutcome.FAILED_RETRYABLE -> repository.insertLog(
                "SMS_FAILED",
                if (isTest) {
                    "$target 발송에 실패했습니다. 자동 재시도하지 않습니다."
                } else if (dailyNoLongerPending) {
                    "보호자 안부 문자 발송에 실패했습니다. 안부 확인 완료 또는 설정 변경으로 재시도하지 않습니다."
                } else {
                    "$target 발송에 실패해 5분 뒤 다시 시도합니다."
                },
                resultDescription(resultCode)
            )
            SmsCallbackOutcome.FAILED_FINAL -> repository.insertLog(
                "SMS_FAILED",
                if (isTest) "$target 발송에 실패했습니다. 자동 재시도하지 않습니다." else "$target 발송이 3회 실패했습니다.",
                resultDescription(resultCode)
            )
            SmsCallbackOutcome.DELIVERY_UNCONFIRMED -> repository.insertLog(
                "SMS_DELIVERY_UNCONFIRMED",
                if (resultCode == RESULT_DELIVERY_FAILED) "$target 전달 실패가 보고되었습니다. 직접 연락해 주세요."
                else "${target}의 전달 여부를 확인하지 못했습니다.",
                resultDescription(resultCode)
            )
            SmsCallbackOutcome.PENDING,
            SmsCallbackOutcome.IGNORED -> Unit
        }
    }

    private fun resultDescription(code: Int): String = when (code) {
        Activity.RESULT_OK -> "성공"
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "일반 오류"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "통신 서비스 없음"
        SmsManager.RESULT_ERROR_NULL_PDU -> "문자 데이터 오류"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "통신 기능 꺼짐"
        SmsDispatchStore.RESULT_CALLBACK_TIMEOUT -> "발송 결과 시간 초과"
        RESULT_UNCONFIRMED -> "전달 보고 없음 또는 전달 미확인"
        RESULT_DELIVERY_FAILED -> "통신사 전달 실패 보고"
        EmergencySmsSender.RESULT_QUEUE_EXCEPTION -> "발송 요청 오류"
        else -> "코드 $code"
    }

    companion object {
        internal const val RESULT_UNCONFIRMED = -10_003
        internal const val RESULT_DELIVERY_FAILED = -10_004

        // RESULT_OK describes the broadcast. Only 3GPP TP-Status zero proves receipt.
        internal fun deliveryResult(intent: Intent, result: Int): Int {
            if (result != Activity.RESULT_OK) return result
            val pdu = intent.getByteArrayExtra("pdu")
            if (intent.getStringExtra("format") != "3gpp" || pdu == null || pdu.isEmpty()) {
                return RESULT_UNCONFIRMED
            }
            val report = SmsMessage.createFromPdu(pdu, "3gpp")
            if (report == null || !report.isStatusReportMessage) return RESULT_UNCONFIRMED
            return when (report.status) {
                0 -> Activity.RESULT_OK
                in 64..127 -> RESULT_DELIVERY_FAILED
                else -> RESULT_UNCONFIRMED
            }
        }

        const val ACTION_SMS_SENT = "com.bboysilver.lifelink.SMS_SENT"
        const val ACTION_SMS_DELIVERED = "com.bboysilver.lifelink.SMS_DELIVERED"
        const val EXTRA_EVENT_ID = "event_id"
        const val EXTRA_CONTACT_NAME = "contact_name"
        const val EXTRA_PHONE_SUFFIX = "phone_suffix"
        const val EXTRA_ATTEMPT = "attempt"
        const val EXTRA_PART_INDEX = "part_index"
        const val EXTRA_TOTAL_PARTS = "total_parts"
    }
}
