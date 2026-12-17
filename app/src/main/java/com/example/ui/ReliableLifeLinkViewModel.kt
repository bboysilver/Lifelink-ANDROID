package com.example.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.Contact
import com.example.data.ContactInsertResult
import com.example.data.DailyCheckInPhase
import com.example.data.FamilyFollowUpStatus
import com.example.data.FollowUpSaveResult
import com.example.data.SafetyReviewItem
import com.example.data.LifeLinkRepository
import com.example.data.MAX_GUARDIANS
import com.example.data.MonitoringRuntimeState
import com.example.data.MonitoringStore
import com.example.data.TestSmsVerification
import com.example.data.TestSmsVerificationState
import com.example.monitoring.EmergencyMessageBuilder
import com.example.monitoring.DailyCheckInScheduler
import com.example.monitoring.DailyCheckInWorker
import com.example.monitoring.EmergencySmsSender
import com.example.monitoring.MaintenanceWorker
import com.example.monitoring.MonitoringService
import com.example.monitoring.SafetyNotificationCapability
import com.example.monitoring.SafetySmsRetryWorker
import com.example.monitoring.SmsDeviceManager
import com.example.monitoring.SmsDispatchStore
import com.example.monitoring.TestReceipt
import com.example.monitoring.SmsQueueResult
import com.example.monitoring.SmsRetryPolicy
import com.example.monitoring.SmsSetupIssue
import com.example.monitoring.SmsSetupState
import com.example.monitoring.userMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class LifeLinkViewModel(application: Application) : AndroidViewModel(application) {
    private val context get() = getApplication<Application>().applicationContext
    private val repository = LifeLinkRepository(AppDatabase.getDatabase(context))
    private val monitoringStore = MonitoringStore(context)
    private val smsDispatchStore = SmsDispatchStore(context)
    private val smsDeviceManager = SmsDeviceManager(context, monitoringStore)
    private val dailyCheckInScheduler = DailyCheckInScheduler(context)
    private var diagnosticEnvironment = SafetyDiagnosticsReader.read(context)

    val contacts: StateFlow<List<Contact>> = repository.allContacts.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )
    internal fun eventHistory(sinceMs: Long, limit: Int) = repository.eventHistory(sinceMs, limit)
    internal fun familyHistory(sinceMs: Long) = repository.familyHistory(sinceMs)

    val lastSmsSentAt: StateFlow<Long?> = repository.lastSmsSentAt.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = null
    )
    val safetyReviews: StateFlow<List<SafetyReviewItem>> = repository.recentSafetyReviews.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )
    internal val actualSmsObservation: StateFlow<SmsObservation?> = repository.latestSmsRecord.map { record ->
        record?.let {
            val status = smsDispatchStore.status(it.eventId)
            if (status.updatedAtMs >= it.updatedAtMs && status.attempt > 0) {
                smsObservation(false, status.state.name, status.updatedAtMs, status.lastResultCode)
            } else {
                smsObservation(false, it.dispatchState, it.updatedAtMs)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    private val _testSmsObservation = MutableStateFlow<SmsObservation?>(null)
    internal val testSmsObservation: StateFlow<SmsObservation?> = _testSmsObservation.asStateFlow()
    private val _familyNotice = MutableStateFlow("")
    val familyNotice: StateFlow<String> = _familyNotice.asStateFlow()
    private val _simpleHomeEnabled = MutableStateFlow(monitoringStore.simpleHomeEnabled)
    val simpleHomeEnabled: StateFlow<Boolean> = _simpleHomeEnabled.asStateFlow()
    private val _diagnostics = MutableStateFlow(
        SafetyDiagnosticReport(
            monitoringStore.snapshot(), diagnosticEnvironment,
            "설정을 확인하는 중입니다.", System.currentTimeMillis()
        )
    )
    val diagnostics: StateFlow<SafetyDiagnosticReport> = _diagnostics.asStateFlow()

    private val _smsSetupState = MutableStateFlow<SmsSetupState>(
        SmsSetupState.Blocked(SmsSetupIssue.CHECKING)
    )
    val smsSetupState: StateFlow<SmsSetupState> = _smsSetupState.asStateFlow()

    private val _monitorHours = MutableStateFlow(12)
    val monitorHours: StateFlow<Int> = _monitorHours.asStateFlow()

    private val _dailyCheckInEnabled = MutableStateFlow(false)
    val dailyCheckInEnabled: StateFlow<Boolean> = _dailyCheckInEnabled.asStateFlow()

    private val _dailyCheckInHour = MutableStateFlow(9)
    val dailyCheckInHour: StateFlow<Int> = _dailyCheckInHour.asStateFlow()

    private val _dailyDirectOnly = MutableStateFlow(monitoringStore.dailyDirectOnly)
    val dailyDirectOnly = _dailyDirectOnly.asStateFlow()
    private val _dailyDeadline = MutableStateFlow(0L)
    val dailyDeadline = _dailyDeadline.asStateFlow()
    private val _receipts = MutableStateFlow<Map<Int, TestReceipt>>(emptyMap())
    internal val receipts = _receipts.asStateFlow()

    private val _dailyCheckInDue = MutableStateFlow(false)
    val dailyCheckInDue: StateFlow<Boolean> = _dailyCheckInDue.asStateFlow()

    private val _dailyScheduleText = MutableStateFlow("")
    val dailyScheduleText: StateFlow<String> = _dailyScheduleText.asStateFlow()

    private val _dailyCheckInError = MutableStateFlow("")
    val dailyCheckInError: StateFlow<String> = _dailyCheckInError.asStateFlow()

    private val _sosCountdownSeconds = MutableStateFlow(0)
    val sosCountdownSeconds: StateFlow<Int> = _sosCountdownSeconds.asStateFlow()
    private val _remainingSeconds = MutableStateFlow(12 * 3600L)
    val remainingSeconds: StateFlow<Long> = _remainingSeconds.asStateFlow()

    private val _isMonitoring = MutableStateFlow(false)
    val isMonitoring: StateFlow<Boolean> = _isMonitoring.asStateFlow()

    private val _desiredMonitoring = MutableStateFlow(false)
    val desiredMonitoring: StateFlow<Boolean> = _desiredMonitoring.asStateFlow()

    private val _runtimeState = MutableStateFlow(MonitoringRuntimeState.STOPPED)
    val runtimeState: StateFlow<MonitoringRuntimeState> = _runtimeState.asStateFlow()

    private val _serviceError = MutableStateFlow("")
    val serviceError: StateFlow<String> = _serviceError.asStateFlow()

    private val _deviceAlias = MutableStateFlow("")
    val deviceAlias: StateFlow<String> = _deviceAlias.asStateFlow()

    private val _alertState = MutableStateFlow(0)
    val alertState: StateFlow<Int> = _alertState.asStateFlow()

    private val _sensorPulse = MutableStateFlow(false)
    val sensorPulse: StateFlow<Boolean> = _sensorPulse.asStateFlow()

    private val _lastSensingMsg = MutableStateFlow("활동 기록을 불러오는 중입니다.")
    val lastSensingMsg: StateFlow<String> = _lastSensingMsg.asStateFlow()

    private val _setupCompleted = MutableStateFlow(false)
    val setupCompleted: StateFlow<Boolean> = _setupCompleted.asStateFlow()

    private val _setupStep = MutableStateFlow(SetupStep.DEVICE)
    val setupStep: StateFlow<SetupStep> = _setupStep.asStateFlow()

    private val _testSmsVerification = MutableStateFlow(
        TestSmsVerification(TestSmsVerificationState.NOT_SENT, -1, "", "")
    )
    val testSmsVerification: StateFlow<TestSmsVerification> = _testSmsVerification.asStateFlow()

    private val _debugMonitorMinutes = MutableStateFlow(0)
    val debugMonitorMinutes: StateFlow<Int> = _debugMonitorMinutes.asStateFlow()

    private val _userNotice = MutableStateFlow("")
    val userNotice: StateFlow<String> = _userNotice.asStateFlow()

    private var tickerJob: Job? = null
    private var sosJob: Job? = null
    private var lastObservedActivityMs = 0L

    init {
        viewModelScope.launch {
            val savedHours = repository.getSetting(
                LifeLinkRepository.KEY_MONITOR_HOURS,
                monitoringStore.monitorHours.toString()
            ).toIntOrNull()?.coerceIn(6, 72) ?: 12
            _monitorHours.value = savedHours
            monitoringStore.monitorHours = savedHours

            val legacySetupCompleted = repository.getSetting(
                LifeLinkRepository.KEY_SETUP_COMPLETED,
                "false"
            ).toBoolean()
            if (legacySetupCompleted && !monitoringStore.isSetupCompleted) {
                monitoringStore.beginSetupReview()
            }
            if (monitoringStore.isSetupCompleted && !monitoringStore.isSetupCurrent) {
                MonitoringService.stop(context)
                monitoringStore.beginSetupReview()
            }
            _setupCompleted.value = monitoringStore.isSetupCurrent
            monitoringStore.initializeDeadlineIfMissing()
            dailyCheckInScheduler.ensureScheduled()
            MaintenanceWorker.ensureScheduled(context)
            val pendingTest = monitoringStore.testSmsVerification
            if (pendingTest.state == TestSmsVerificationState.PENDING) {
                SafetySmsRetryWorker.enqueueAt(context, pendingTest.eventId, System.currentTimeMillis())
            }
            refreshSmsSetup()
            startTicker()
        }
    }

    fun ensureMonitoringStarted() {
        if (!monitoringStore.isSetupCurrent || !monitoringStore.desiredEnabled) return
        val reason = monitoringBlockReason()
        if (reason != null) {
            monitoringStore.markServiceError(reason)
            _userNotice.value = reason
            refreshUi()
            return
        }
        startServiceWithoutReset()
    }

    fun startMonitoring() {
        if (!monitoringStore.isSetupCurrent) {
            _userNotice.value = "초기 안전 설정을 완료해 주세요."
            return
        }
        val reason = monitoringBlockReason()
        if (reason != null) {
            _userNotice.value = reason
            logValidationError(reason)
            refreshUi()
            return
        }
        _userNotice.value = ""
        monitoringStore.beginStart(reason = "사용자가 모니터링 시작")
        startServiceWithoutReset()
        viewModelScope.launch {
            repository.insertLog("SETTINGS_CHANGED", "안심 모니터링 시작을 요청했습니다.")
        }
        refreshUi()
    }

    fun restartMonitoring() {
        if (!monitoringStore.desiredEnabled || readySmsLineOrLog() == null) return
        monitoringStore.markServiceStarting()
        startServiceWithoutReset()
        refreshUi()
    }

    fun stopMonitoring() {
        MonitoringService.stop(context, notifyUser = true)
        viewModelScope.launch {
            repository.insertLog("SETTINGS_CHANGED", "안심 모니터링을 일시 중지했습니다.")
        }
        refreshUi()
    }

    fun reportSurvival(reason: String = "사용자 직접 무사 확인") {

        monitoringStore.recordActivity(System.currentTimeMillis(), reason)
        if (monitoringStore.desiredEnabled) {
            try {
                MonitoringService.reset(context, reason)
            } catch (error: RuntimeException) {
                monitoringStore.markServiceError(error.message ?: "활동 확인 전달에 실패했습니다.")
            }
        }
        viewModelScope.launch {
            repository.insertLog("SENSOR_RESET", "활동 확인으로 안심 마감시각을 갱신했습니다.", reason)
        }
        refreshUi()
    }

    fun updateDailyDirectOnly(enabled: Boolean) {
        if (monitoringStore.dailyCheckInStatus().needsResponse) {
            logValidationError("진행 중인 안부 확인을 마친 뒤 응답 방식을 바꿔 주세요.")
            return
        }
        monitoringStore.dailyDirectOnly = enabled
        refreshUi()
    }

    fun updateDailyCheckIn(hour: Int?) {
        if (hour != null && contacts.value.isEmpty()) {
            logValidationError("매일 안부 확인을 사용하려면 보호자 연락처를 먼저 등록해 주세요.")
            return
        }
        if (hour != null && !SafetyNotificationCapability.canPost(context)) {
            val message = "알림 권한과 안전 확인 알림 채널을 켠 뒤 매일 안부 확인을 설정해 주세요."
            monitoringStore.dailyCheckInError = message
            logValidationError(message)
            refreshUi()
            return
        }

        val nextDueAtMs = monitoringStore.configureDailyCheckIn(hour)
        if (hour == null) DailyCheckInWorker.cancelAll(context)
        dailyCheckInScheduler.ensureScheduled()
        viewModelScope.launch {
            repository.insertLog(
                "SETTINGS_CHANGED",
                if (hour == null) {
                    "매일 안부 확인을 사용하지 않습니다."
                } else {
                    dailyScheduleMessage(nextDueAtMs)
                }
            )
        }
        refreshUi()
    }

    fun reportDailySafe() {
        val completedDueAtMs = monitoringStore.confirmDailyCheckIn()
        if (completedDueAtMs == null) {
            logValidationError("아직 오늘의 안부 확인 시간이 아닙니다.")
            return
        }
        dailyCheckInScheduler.ensureScheduled()
        MonitoringService.cancelDailyNotification(context)
        reportSurvival("매일 안부 확인에서 괜찮음 응답")
    }

    fun requestDailyHelp() {
        // Asking for help (or cancelling SOS) is not a confirmation of safety.
        beginSosCountdown()
    }

    fun startSosCountdown() {
        beginSosCountdown()
    }

    private fun beginSosCountdown(): Boolean {
        if (contacts.value.isEmpty()) {
            logValidationError("SOS를 보낼 보호자 연락처를 먼저 등록해 주세요.")
            return false
        }
        if (
            ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) !=
            PackageManager.PERMISSION_GRANTED || readySmsLineOrLog() == null
        ) return false
        if (sosJob?.isActive == true) return false
        val sendAtMs = System.currentTimeMillis() + SOS_COUNTDOWN_SECONDS * 1_000L
        if (monitoringStore.beginSos(sendAtMs) != sendAtMs) {
            logValidationError("이미 처리 중인 SOS 요청이 있습니다.")
            return false
        }
        try {
            // Start immediately so the persisted countdown survives the UI leaving the foreground.
            MonitoringService.triggerSos(context)
        } catch (error: RuntimeException) {
            monitoringStore.clearSos()
            monitoringStore.markServiceError(error.message ?: "SOS 요청을 전달하지 못했습니다.")
            viewModelScope.launch {
                repository.insertLog("SYSTEM_ERROR", "SOS 요청을 전달하지 못했습니다.", error.message.orEmpty())
            }
            return false
        }

        sosJob = viewModelScope.launch {
            for (seconds in SOS_COUNTDOWN_SECONDS downTo 1) {
                _sosCountdownSeconds.value = seconds
                delay(1_000)
            }
            _sosCountdownSeconds.value = 0
            if (monitoringStore.sosEventMs > 0L) {
                repository.insertLog("SOS_REQUESTED", "사용자가 SOS 문자 발송을 요청했습니다.")
            }
        }
        return true
    }

    fun cancelSosCountdown() {
        val cancelled = monitoringStore.cancelPendingSos()
        sosJob?.cancel()
        _sosCountdownSeconds.value = 0
        viewModelScope.launch {
            repository.insertLog(
                if (cancelled) "SOS_CANCELLED" else "SOS_CANCEL_TOO_LATE",
                if (cancelled) {
                    "사용자가 SOS 요청을 취소했습니다."
                } else {
                    "이미 문자 발송이 시작되어 SOS를 취소할 수 없습니다."
                }
            )
        }
    }

    fun updateMonitorHours(hours: Int) {
        if (hours !in 6..72) {
            logValidationError("안심 시간은 6~72시간으로 설정해야 합니다.")
            return
        }
        _monitorHours.value = hours
        monitoringStore.debugMonitorMinutes = 0
        monitoringStore.monitorHours = hours
        if (monitoringStore.desiredEnabled) monitoringStore.resetDeadline(reason = "안심 시간 변경")
        viewModelScope.launch {
            repository.saveSetting(LifeLinkRepository.KEY_MONITOR_HOURS, hours.toString())
        }
        refreshUi()
    }

    fun updateDeviceAlias(alias: String) {
        monitoringStore.deviceAlias = alias
        _deviceAlias.value = monitoringStore.deviceAlias
        viewModelScope.launch {
            repository.insertLog("SETTINGS_CHANGED", "사용자 이름을 변경했습니다.")
        }
    }

    fun advanceSetup(step: SetupStep) {
        monitoringStore.setSetupStep(step.ordinal)
        _setupStep.value = step
        _userNotice.value = ""
    }

    fun updateSimpleHome(enabled: Boolean) {
        monitoringStore.simpleHomeEnabled = enabled
        _simpleHomeEnabled.value = enabled
    }

    fun recordFamilyFollowUp(incidentId: String, status: FamilyFollowUpStatus) {
        viewModelScope.launch {
            try {
                _familyNotice.value = when (repository.recordFamilyFollowUp(incidentId, status)) {
                    FollowUpSaveResult.SAVED -> "${status.label} · 이 기기에 기록했습니다."
                    FollowUpSaveResult.UNCHANGED -> "이미 같은 확인 결과가 기록되어 있습니다."
                    FollowUpSaveResult.EVENT_UNAVAILABLE -> "삭제되었거나 발송 시도가 없는 사건입니다."
                }
            } catch (error: SQLiteException) {
                _familyNotice.value = "확인 결과를 저장하지 못했습니다. 다시 시도해 주세요."
            }
        }
    }

    fun restartSetup() {
        MonitoringService.stop(context)
        monitoringStore.beginSetupReview()
        _setupCompleted.value = false
        _setupStep.value = SetupStep.DEVICE
        _userNotice.value = "필수 안전 설정을 다시 확인합니다. 기존 연락처는 유지됩니다."
        refreshUi()
    }

    fun completeSetupAndStart() {
        val reason = monitoringBlockReason()
        if (reason != null) {
            _userNotice.value = reason
            logValidationError(reason)
            return
        }
        monitoringStore.completeSetup()
        monitoringStore.beginStart(reason = "초기 설정 완료")
        _setupCompleted.value = true
        _setupStep.value = SetupStep.MONITORING
        _userNotice.value = ""
        startServiceWithoutReset()
        viewModelScope.launch {
            repository.saveSetting(LifeLinkRepository.KEY_SETUP_COMPLETED, "true")
            repository.insertLog("SAFETY_INIT", "시험 문자 확인 후 초기 설정과 모니터링을 시작했습니다.")
        }
        refreshUi()
    }

    fun updateDebugMonitorMinutes(minutes: Int) {
        monitoringStore.debugMonitorMinutes = minutes
        _debugMonitorMinutes.value = monitoringStore.debugMonitorMinutes
        if (monitoringStore.desiredEnabled) monitoringStore.resetDeadline(reason = "개발 테스트 시간 변경")
        refreshUi()
    }

    fun addContact(name: String, phone: String) {
        val normalizedPhone = guardianPhoneDigits(phone)
        when {
            name.isBlank() -> logValidationError("보호자 이름을 입력해 주세요.")
            !isCompleteGuardianPhone(normalizedPhone) -> logValidationError("보호자 휴대전화 번호와 국가번호를 확인해 주세요.")
            contacts.value.size >= MAX_GUARDIANS -> logValidationError("긴급 연락처는 최대 ${MAX_GUARDIANS}명까지 등록할 수 있습니다.")
            else -> viewModelScope.launch {
                when (repository.insertContact(Contact(name = name.trim(), phoneNumber = normalizedPhone))) {
                    ContactInsertResult.ADDED -> Unit
                    ContactInsertResult.DUPLICATE -> logValidationError("이미 등록된 전화번호입니다. 같은 보호자는 한 번만 등록해 주세요.")
                    ContactInsertResult.LIMIT_REACHED -> logValidationError("긴급 연락처는 최대 ${MAX_GUARDIANS}명까지 등록할 수 있습니다.")
                }
            }
        }
    }

    internal fun setReceipt(id: Int, eventId: String, confirmed: Boolean) {
        val line = readySmsLineOrLog() ?: return
        if (contacts.value.none { it.id == id } ||
            !smsDispatchStore.setReceipt(id, line.subscriptionId, eventId, confirmed)
        ) {
            logValidationError("연락처나 시험 문자 상태가 바뀌었습니다. 다시 확인해 주세요.")
        }
        refreshUi()
    }

    fun sendTestSms(contact: Contact) {
        if (
            ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            logValidationError("테스트 문자를 보내려면 문자 권한이 필요합니다.")
            return
        }
        val smsLine = readySmsLineOrLog() ?: return
        if (monitoringStore.testSmsVerification.state == TestSmsVerificationState.PENDING) {
            logValidationError("앞선 시험 문자 발송 결과를 확인한 뒤 다시 시도해 주세요.")
            return
        }
        val nowMs = System.currentTimeMillis()
        val cooldownRemainingMs = smsDispatchStore.reserveTestSend(contact.id, nowMs)
        if (cooldownRemainingMs > 0L) {
            val seconds = (cooldownRemainingMs + 999L) / 1_000L
            logValidationError("테스트 문자는 ${seconds}초 뒤에 다시 보낼 수 있습니다.")
            return
        }

        val eventId = EmergencySmsSender.testEventId(nowMs, contact.id)
        monitoringStore.markTestSmsPending(contact.id, eventId)
        refreshUi()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = EmergencySmsSender(context).queue(
                    eventId = eventId,
                    contact = contact,
                    message = EmergencyMessageBuilder.buildTest(monitoringStore.deviceAlias),
                    subscriptionId = smsLine.subscriptionId,
                    retryPolicy = SmsRetryPolicy.ONE_SHOT,
                    nowMs = nowMs
                )
                if (smsDispatchStore.status(eventId).state == com.example.monitoring.SmsDispatchState.CANCELLED) {
                    monitoringStore.forgetTestContact(contact.id)
                    refreshUi()
                    return@launch
                }
                repository.insertLog(
                    "SMS_TEST_QUEUED",
                    if (result == SmsQueueResult.QUEUED) {
                        "보호자에게 1회 전용 테스트 문자를 요청했습니다."
                    } else {
                        "테스트 문자 발송 결과를 기다리고 있습니다."
                    }
                )
            } catch (error: Exception) {
                monitoringStore.recordTestSmsResult(
                    eventId,
                    TestSmsVerificationState.FAILED,
                    "시험 문자 발송 요청에 실패했습니다. SIM과 통신 상태를 확인해 주세요."
                )
                repository.insertLog(
                    "SMS_FAILED",
                    "보호자 테스트 문자 요청에 실패했습니다.",
                    error.javaClass.simpleName
                )
                refreshUi()
            }
        }
    }
    fun deleteContact(contact: Contact) {
        viewModelScope.launch {
            if (monitoringStore.desiredEnabled && monitoringStore.testSmsVerification.verifiedContactIds == setOf(contact.id)) {
                logValidationError("시험 문자로 확인한 보호자입니다. 모니터링을 중지한 뒤 삭제하고, 새 보호자에게 시험 문자를 보내 주세요.")
                return@launch
            }
            val requireRemaining = monitoringStore.desiredEnabled ||
                monitoringStore.dailyCheckInEnabled || monitoringStore.sosEventMs > 0L
            if (!repository.deleteContact(contact, requireRemaining)) {
                logValidationError("안전 기능을 사용하는 동안 보호자 1명은 필요합니다. 다른 보호자를 먼저 등록하거나 안전 기능을 중지해 주세요.")
                return@launch
            }
            smsDispatchStore.forgetTest(contact.id)
            monitoringStore.forgetTestContact(contact.id)
            refreshUi()
        }
    }

    fun clearAllLogs() {
        smsDispatchStore.clearResolved()
        monitoringStore.clearAutomaticActivity()
        viewModelScope.launch {
            repository.clearLogs()
            _familyNotice.value = "기록을 삭제했습니다. 진행 중인 문자 전송은 유지됩니다."
        }
    }

    fun refreshSmsSetup() {
        _smsSetupState.value = smsDeviceManager.inspect()
        diagnosticEnvironment = SafetyDiagnosticsReader.read(context)
        refreshUi()
    }

    fun selectSmsLine(subscriptionId: Int) {
        if (monitoringStore.smsSubscriptionId != subscriptionId) {
            contacts.value.forEach { smsDispatchStore.forgetTest(it.id) }
            monitoringStore.invalidateTestSmsVerification()
        }
        monitoringStore.smsSubscriptionId = subscriptionId
        refreshSmsSetup()
        val state = _smsSetupState.value
        if (state is SmsSetupState.Ready) {
            viewModelScope.launch {
                repository.insertLog("SETTINGS_CHANGED", "긴급 문자 회선을 ${state.line.label}(으)로 설정했습니다.")
            }
            ensureMonitoringStarted()
        }
    }

    private fun monitoringBlockReason(): String? = SafetyReadiness.monitoringBlockReason(
        smsSetupState = smsDeviceManager.inspect(),
        smsPermissionGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED,
        phonePermissionGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED,
        activityPermissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED,
        notificationPermissionGranted = SafetyNotificationCapability.canPost(context),
        hasEmergencyContacts = contacts.value.isNotEmpty(),
        testSmsState = monitoringStore.testSmsVerification.readinessState
    )

    private fun readySmsLineOrLog(): com.example.monitoring.SmsLine? {
        refreshSmsSetup()
        val state = _smsSetupState.value
        if (state is SmsSetupState.Ready) return state.line
        monitoringStore.markServiceError(state.userMessage())
        logValidationError(state.userMessage())
        refreshUi()
        return null
    }

    private fun startServiceWithoutReset() {
        try {
            MonitoringService.start(context)
        } catch (error: RuntimeException) {
            monitoringStore.markServiceError(error.message ?: "백그라운드 모니터링을 시작하지 못했습니다.")
            viewModelScope.launch {
                repository.insertLog(
                    "SYSTEM_ERROR",
                    "백그라운드 모니터링을 시작하지 못했습니다.",
                    error.message ?: "알 수 없는 오류"
                )
            }
        }
    }

    private fun logValidationError(message: String) {
        _userNotice.value = message
        viewModelScope.launch { repository.insertLog("SYSTEM_ERROR", message) }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = viewModelScope.launch {
            while (true) {
                if (_sosCountdownSeconds.value > 0 && monitoringStore.sosEventMs <= 0L) {
                    sosJob?.cancel()
                    _sosCountdownSeconds.value = 0
                }
                refreshUi()
                delay(1_000)
            }
        }
    }

    private fun refreshUi() {
        val snapshot = monitoringStore.snapshot()
        _diagnostics.value = SafetyDiagnosticReport(
            snapshot = snapshot,
            environment = diagnosticEnvironment,
            setupProblem = SafetyReadiness.monitoringBlockReason(
                smsSetupState = _smsSetupState.value,
                smsPermissionGranted = diagnosticEnvironment.smsGranted,
                phonePermissionGranted = diagnosticEnvironment.phoneGranted,
                activityPermissionGranted = diagnosticEnvironment.activityGranted,
                notificationPermissionGranted = diagnosticEnvironment.notificationsGranted,
                hasEmergencyContacts = contacts.value.isNotEmpty(),
                testSmsState = monitoringStore.testSmsVerification.readinessState
            ),
            checkedAtMs = System.currentTimeMillis()
        )
        _dailyCheckInEnabled.value = monitoringStore.dailyCheckInEnabled
        _dailyCheckInHour.value = monitoringStore.dailyCheckInHour
        _dailyDirectOnly.value = monitoringStore.dailyDirectOnly
        _dailyDeadline.value = monitoringStore.dailyResponseDeadlineAtMs
        val line = (_smsSetupState.value as? SmsSetupState.Ready)?.line
        _receipts.value = if (line == null) emptyMap() else contacts.value.mapNotNull { contact ->
            smsDispatchStore.testReceipt(contact.id, line.subscriptionId)?.let { contact.id to it }
        }.toMap()
        _dailyCheckInDue.value = monitoringStore.dailyCheckInStatus().phase.let {
            it == DailyCheckInPhase.DUE || it == DailyCheckInPhase.OVERDUE
        }
        _dailyScheduleText.value = if (monitoringStore.dailyCheckInEnabled) {
            dailyScheduleMessage(monitoringStore.dailyNextDueAtMs)
        } else {
            ""
        }
        _dailyCheckInError.value = monitoringStore.dailyCheckInError
        _setupStep.value = SetupStep.fromStored(monitoringStore.setupStep)
        _testSmsVerification.value = monitoringStore.testSmsVerification
        _testSmsObservation.value = monitoringStore.testSmsVerification.eventId.takeIf { it.isNotEmpty() }?.let { eventId ->
            val status = smsDispatchStore.status(eventId)
            smsObservation(true, status.state.name, status.updatedAtMs, status.lastResultCode)
        }
        _debugMonitorMinutes.value = monitoringStore.debugMonitorMinutes
        _remainingSeconds.value = snapshot.remainingSeconds
        _isMonitoring.value = snapshot.isRunning
        _desiredMonitoring.value = snapshot.desiredEnabled
        _runtimeState.value = snapshot.runtimeState
        _serviceError.value = snapshot.serviceError
        _deviceAlias.value = snapshot.deviceAlias
        _alertState.value = snapshot.alertState
        _lastSensingMsg.value = if (snapshot.lastActivityMs > 0L) {
            val time = java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.KOREA)
                .format(java.util.Date(snapshot.lastActivityMs))
            "$time · ${snapshot.lastActivityReason}"
        } else snapshot.lastActivityReason
        if (snapshot.lastActivityMs != 0L && snapshot.lastActivityMs != lastObservedActivityMs) {
            lastObservedActivityMs = snapshot.lastActivityMs
            viewModelScope.launch {
                _sensorPulse.value = true
                delay(400)
                _sensorPulse.value = false
            }
        }
    }

    private fun dailyScheduleMessage(dueAtMs: Long): String {
        if (dueAtMs <= 0L) return "다음 안부 확인 시각을 준비하고 있습니다."
        val now = Calendar.getInstance()
        val due = Calendar.getInstance().apply { timeInMillis = dueAtMs }
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        val prefix = when {
            sameLocalDay(now, due) -> "오늘"
            sameLocalDay(tomorrow, due) -> "내일부터"
            else -> SimpleDateFormat("M월 d일부터", Locale.KOREA).format(Date(dueAtMs))
        }
        return "$prefix 매일 ${due.get(Calendar.HOUR_OF_DAY)}시에 확인합니다."
    }

    private fun sameLocalDay(first: Calendar, second: Calendar): Boolean =
        first.get(Calendar.ERA) == second.get(Calendar.ERA) &&
            first.get(Calendar.YEAR) == second.get(Calendar.YEAR) &&
            first.get(Calendar.DAY_OF_YEAR) == second.get(Calendar.DAY_OF_YEAR)

    private companion object {
        const val SOS_COUNTDOWN_SECONDS = 5
    }
}

class LifeLinkViewModelFactory(private val application: Application) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(LifeLinkViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return LifeLinkViewModel(application) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
