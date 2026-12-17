package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import com.example.monitoring.TestReceipt
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.example.BuildConfig
import com.example.data.Contact
import com.example.data.EventLog
import com.example.data.FamilyFollowUpStatus
import com.example.data.MAX_GUARDIANS
import com.example.data.SafetyReviewItem
import com.example.data.MonitoringRuntimeState
import com.example.monitoring.SmsSetupIssue
import com.example.monitoring.SmsSetupState
import com.example.monitoring.userMessage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

@Composable
fun LifeLinkApp(viewModel: LifeLinkViewModel) {
    val context = LocalContext.current
    val setupCompleted by viewModel.setupCompleted.collectAsState()
    val setupStep by viewModel.setupStep.collectAsState()
    val testSmsVerification by viewModel.testSmsVerification.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val monitorHours by viewModel.monitorHours.collectAsState()
    val alertState by viewModel.alertState.collectAsState()
    val isMonitoring by viewModel.isMonitoring.collectAsState()
    val smsSetupState by viewModel.smsSetupState.collectAsState()
    val dailyCheckInDue by viewModel.dailyCheckInDue.collectAsState()
    val sosCountdownSeconds by viewModel.sosCountdownSeconds.collectAsState()
    val userNotice by viewModel.userNotice.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    var permissions by remember { mutableStateOf(SafetyPermissions.read(context)) }
    val refreshPermissions: () -> Unit = {
        val refreshed = SafetyPermissions.read(context)
        permissions = refreshed
        viewModel.refreshSmsSetup()
        if (setupCompleted && refreshed.allGranted) viewModel.ensureMonitoringStarted()
    }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissions()
    }
    val phonePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissions()
    }
    val activityPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissions()
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissions()
    }
    val requestNotificationAccess: () -> Unit = {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            context.startActivity(notificationSettingsIntent(context.packageName))
        }
    }

    LaunchedEffect(setupCompleted, contacts.isNotEmpty()) {
        refreshPermissions()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        refreshPermissions()
    }

    if (!setupCompleted) {
        SetupWizardDialog(
            step = setupStep,
            smsSetupState = smsSetupState,
            contacts = contacts,
            testSmsVerification = testSmsVerification,
            monitorHours = monitorHours,
            smsGranted = permissions.sms,
            phoneGranted = permissions.phone,
            activityGranted = permissions.activity,
            notificationGranted = permissions.notification,
            onRefreshDevice = viewModel::refreshSmsSetup,
            onSelectSmsLine = viewModel::selectSmsLine,
            onAddContact = viewModel::addContact,
            onDeleteContact = viewModel::deleteContact,
            onRequestSms = { smsPermissionLauncher.launch(Manifest.permission.SEND_SMS) },
            onRequestPhone = {
                phonePermissionLauncher.launch(Manifest.permission.READ_PHONE_STATE)
            },
            onRequestActivity = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    activityPermissionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                }
            },
            onRequestNotification = {
                requestNotificationAccess()
            },
            onSendTestSms = viewModel::sendTestSms,
            onSetHours = viewModel::updateMonitorHours,
            onAdvance = viewModel::advanceSetup,
            onComplete = viewModel::completeSetupAndStart,
            userNotice = userNotice
        )
    }
    when {
        sosCountdownSeconds > 0 -> SosCountdownDialog(
            seconds = sosCountdownSeconds,
            onCancel = viewModel::cancelSosCountdown
        )
        dailyCheckInDue -> DailyCheckInDialog(
            deadlineMs = viewModel.dailyDeadline.collectAsState().value,
            directOnly = viewModel.dailyDirectOnly.collectAsState().value,
            onSafe = viewModel::reportDailySafe,
            onHelp = viewModel::requestDailyHelp
        )
        alertState == 1 && isMonitoring -> PreAlertDialog(
            deadlineMs = viewModel.diagnostics.collectAsState().value.snapshot.deadlineMs,
            onDismiss = { viewModel.reportSurvival("사전 알림에서 무사 확인") }
        )
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Security, contentDescription = null) },
                    label = { Text("안심") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.People, contentDescription = null) },
                    label = { Text("연락처") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.AutoMirrored.Filled.ListAlt, contentDescription = null) },
                    label = { Text("기록") }
                )
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                0 -> DashboardTab(
                    viewModel = viewModel,
                    permissions = permissions,
                    smsSetupState = smsSetupState,
                    requestSmsPermission = { smsPermissionLauncher.launch(Manifest.permission.SEND_SMS) },
                    requestPhonePermission = {
                        phonePermissionLauncher.launch(Manifest.permission.READ_PHONE_STATE)
                    },
                    requestActivityPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            activityPermissionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                        }
                    },
                    requestNotificationPermission = {
                        requestNotificationAccess()
                    },
                    openSetup = viewModel::restartSetup,
                    onOpenContacts = { selectedTab = 1 }
                )
                1 -> ContactsTab(viewModel)
                else -> LogsTab(viewModel)
            }
        }
    }
}

@Composable
internal fun DashboardTab(
    viewModel: LifeLinkViewModel,
    permissions: SafetyPermissions,
    smsSetupState: SmsSetupState,
    requestSmsPermission: () -> Unit,
    requestPhonePermission: () -> Unit,
    requestActivityPermission: () -> Unit,
    requestNotificationPermission: () -> Unit,
    openSetup: () -> Unit,
    onOpenContacts: () -> Unit = {}
) {
    val permissionsReady = permissions.allGranted
    val remainingSeconds by viewModel.remainingSeconds.collectAsState()
    val lastActivity by viewModel.lastSensingMsg.collectAsState()
    val alertState by viewModel.alertState.collectAsState()
    val isMonitoring by viewModel.isMonitoring.collectAsState()
    val desiredMonitoring by viewModel.desiredMonitoring.collectAsState()
    val runtimeState by viewModel.runtimeState.collectAsState()
    val serviceError by viewModel.serviceError.collectAsState()
    val monitorHours by viewModel.monitorHours.collectAsState()
    val dailyCheckInEnabled by viewModel.dailyCheckInEnabled.collectAsState()
    val dailyCheckInHour by viewModel.dailyCheckInHour.collectAsState()
    val dailyDirectOnly by viewModel.dailyDirectOnly.collectAsState()
    val receipts by viewModel.receipts.collectAsState()
    val dailyCheckInDue by viewModel.dailyCheckInDue.collectAsState()
    val dailyScheduleText by viewModel.dailyScheduleText.collectAsState()
    val dailyCheckInError by viewModel.dailyCheckInError.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val testSmsVerification by viewModel.testSmsVerification.collectAsState()
    val debugMonitorMinutes by viewModel.debugMonitorMinutes.collectAsState()
    val userNotice by viewModel.userNotice.collectAsState()
    val simpleHome by viewModel.simpleHomeEnabled.collectAsState()
    val diagnostics by viewModel.diagnostics.collectAsState()
    val lastSmsSentAt by viewModel.lastSmsSentAt.collectAsState()
    val safetyReviews by viewModel.safetyReviews.collectAsState()
    val actualSmsObservation by viewModel.actualSmsObservation.collectAsState()
    val testSmsObservation by viewModel.testSmsObservation.collectAsState()
    val inactivityNotice = inactivityAlertNotice(diagnostics.snapshot, safetyReviews)
    val smsReady = smsSetupState is SmsSetupState.Ready
    val monitoringActive = isMonitoring || runtimeState == MonitoringRuntimeState.STARTING
    val monitoringBlockReason = SafetyReadiness.monitoringBlockReason(
        smsSetupState = smsSetupState,
        smsPermissionGranted = permissions.sms,
        phonePermissionGranted = permissions.phone,
        activityPermissionGranted = permissions.activity,
        notificationPermissionGranted = permissions.notification,
        hasEmergencyContacts = contacts.isNotEmpty(),
        testSmsState = testSmsVerification.readinessState
    )
    val sosBlockReason = SafetyReadiness.sosBlockReason(
        smsSetupState = smsSetupState,
        smsPermissionGranted = permissions.sms,
        hasEmergencyContacts = contacts.isNotEmpty()
    )
    val canStart = permissionsReady && smsReady && monitoringBlockReason == null
    var confirmStop by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var showFieldVisit by rememberSaveable { mutableStateOf(false) }

    if (showFieldVisit) {
        FieldVisitCheckScreen(
            report = FieldVisitReport(diagnostics, smsSetupState, contacts.size, actualSmsObservation, testSmsObservation),
            onRefresh = viewModel::refreshSmsSetup,
            onOpenContacts = onOpenContacts,
            onDismiss = { showFieldVisit = false }
        )
    }

    if (showDiagnostics) {
        SafetyDiagnosticsDialog(
            report = diagnostics,
            smsState = smsSetupState,
            lastSmsSentAtMs = lastSmsSentAt,
            onRefresh = viewModel::refreshSmsSetup,
            onRepairSetup = {
                showDiagnostics = false
                openSetup()
            },
            onDismiss = { showDiagnostics = false },
            onOpenFieldVisit = { showDiagnostics = false; showFieldVisit = true },
            actualSmsObservation = actualSmsObservation,
            testSmsObservation = testSmsObservation,
            confirmedCount = contacts.count { receipts[it.id]?.confirmedAtMs != null },
            contactCount = contacts.size
        )
    }

    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("모니터링을 중지할까요?") },
            text = {
                Text("중지하면 활동 감지와 무활동 긴급 문자가 작동하지 않습니다. 언제든 다시 시작할 수 있습니다.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmStop = false
                        viewModel.stopMonitoring()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) { Text("모니터링 중지") }
            },
            dismissButton = {
                TextButton(onClick = { confirmStop = false }) { Text("계속 모니터링") }
            }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(20.dp).testTag("dashboard_list"),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Favorite, null, tint = Color(0xFFF0645A), modifier = Modifier.size(30.dp))
                    Text("  라이프링크", fontSize = 24.sp, fontWeight = FontWeight.Black)
                }
                OutlinedButton(
                    onClick = {
                        if (monitoringActive) confirmStop = true else viewModel.startMonitoring()
                    },
                    modifier = Modifier.heightIn(min = 56.dp).testTag("toggle_monitoring_button")
                ) {
                    Icon(
                        if (monitoringActive) Icons.Default.PauseCircle else Icons.Default.PlayCircle,
                        contentDescription = null,
                        modifier = Modifier.size(28.dp)
                    )
                    Text(if (monitoringActive) " 모니터링 중지" else " 모니터링 시작")
                }
            }
        }

        if (!permissionsReady || !smsReady) {
            item {
                PermissionSetupCard(
                    smsGranted = permissions.sms,
                    phoneStateGranted = permissions.phone,
                    smsSetupState = smsSetupState,
                    activityGranted = permissions.activity,
                    notificationGranted = permissions.notification,
                    requestSmsPermission = requestSmsPermission,
                    requestPhonePermission = requestPhonePermission,
                    selectSmsLine = viewModel::selectSmsLine,
                    requestActivityPermission = requestActivityPermission,
                    requestNotificationPermission = requestNotificationPermission
                )
            }
        }

        item {
            val hasRuntimeError = desiredMonitoring && runtimeState == MonitoringRuntimeState.ERROR
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = when {
                        !canStart || hasRuntimeError -> MaterialTheme.colorScheme.errorContainer
                        alertState == 1 -> Color(0xFFFFF3CD)
                        alertState == 2 -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.primaryContainer
                    }
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        when {
                            !permissionsReady -> "권한 설정 필요"
                            !smsReady -> "문자 발송 설정 필요"
                            runtimeState == MonitoringRuntimeState.STARTING -> "모니터링 시작 중"
                            runtimeState == MonitoringRuntimeState.ERROR -> "모니터링 중단됨"
                            !monitoringActive -> "모니터링 중단됨"
                            alertState == 1 -> "안전 확인 대기 중"
                            alertState == 2 -> inactivityNotice?.headline ?: "긴급 문자 결과 확인 필요"
                            isMonitoring -> "정상 모니터링 중"
                            else -> "모니터링 중단됨"
                        },
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    if (!smsReady) {
                        Text(smsSetupState.userMessage(), textAlign = TextAlign.Center, fontSize = 16.sp)
                    }
                    if (!monitoringActive && monitoringBlockReason != null) {
                        Text(
                            monitoringBlockReason,
                            textAlign = TextAlign.Center,
                            fontSize = 16.sp
                        )
                        TextButton(onClick = openSetup) { Text("설정 완료하기") }
                    }
                    if (userNotice.isNotBlank() && userNotice != monitoringBlockReason) {
                        Text(userNotice, textAlign = TextAlign.Center, fontSize = 16.sp)
                    }
                    if (runtimeState == MonitoringRuntimeState.ERROR && serviceError.isNotBlank()) {
                        Text(serviceError, textAlign = TextAlign.Center, fontSize = 16.sp)
                        Spacer(Modifier.height(8.dp))
                        if (canStart) {
                            OutlinedButton(onClick = viewModel::restartMonitoring) {
                                Text("모니터링 다시 시작")
                            }
                        }
                    }
                    if (monitoringActive) {
                        Spacer(Modifier.height(12.dp))
                        if (inactivityNotice != null) {
                            InactivityCycleNotice(inactivityNotice)
                        } else {
                            Text("무활동 경고까지", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (simpleHome) SimpleRemainingTime(remainingSeconds) else Text(
                                formatRemaining(remainingSeconds),
                                fontSize = 42.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Black,
                                modifier = Modifier.testTag("remaining_time_text")
                            )
                        }
                        Text("마지막 활동: $lastActivity", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("휴대전화를 사용해도 시간이 갱신되지 않으면 '무사합니다'를 눌러 주세요.", fontSize = 14.sp)
                    }
                    if (!monitoringActive && inactivityNotice != null) {
                        InactivityCycleNotice(inactivityNotice)
                    }
                }
            }
        }

        item {
            Button(
                onClick = { viewModel.reportSurvival("수동 무사 확인") },
                enabled = isMonitoring,
                modifier = Modifier.fillMaxWidth().heightIn(min = if (simpleHome) 80.dp else 64.dp).testTag("survival_report_button")
            ) {
                Text("무사합니다", fontSize = if (simpleHome) 24.sp else 20.sp, fontWeight = FontWeight.Black)
            }
        }

        item {
            Button(
                onClick = viewModel::startSosCountdown,
                enabled = sosBlockReason == null,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth().heightIn(min = if (simpleHome) 80.dp else 64.dp).testTag("sos_button")
            ) {
                Text("SOS · 보호자에게 도움 요청", fontSize = if (simpleHome) 22.sp else 18.sp, fontWeight = FontWeight.Black)
            }
            Text(
                sosBlockReason
                    ?: "수동 SOS는 타이머와 별도입니다. 직접 누르면 5초 뒤 보호자에게 실제 문자를 보냅니다.",
                fontSize = 16.sp,
                color = if (sosBlockReason == null) Color.Unspecified else MaterialTheme.colorScheme.error
            )
            if (sosBlockReason != null) {
                TextButton(onClick = openSetup) { Text("왜 사용할 수 없나요? · 설정 완료하기") }
            }
        }

        item {
            FamilyMessageButton {
                viewModel.refreshSmsSetup()
                familyDeviceSummary(viewModel.diagnostics.value, viewModel.smsSetupState.value)
            }
        }

        item {
            SafetyToolsCard(
                simpleHome = simpleHome,
                onSimpleHomeChanged = viewModel::updateSimpleHome,
                onOpenDiagnostics = {
                    viewModel.refreshSmsSetup()
                    showDiagnostics = true
                }
            )
        }

        if (!simpleHome || dailyCheckInEnabled) item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("매일 안부 확인 · 선택 기능", fontWeight = FontWeight.Bold)
                    Text("사용 안 함을 선택하면 정기 안부 알림과 안부 미응답 문자를 보내지 않습니다. 무활동 감지는 계속 작동합니다.", fontSize = 14.sp)
                    if (dailyCheckInEnabled) {
                        if (!simpleHome) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("직접 응답만 인정", modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold)
                            Switch(checked = dailyDirectOnly, onCheckedChange = viewModel::updateDailyDirectOnly,
                                enabled = !dailyCheckInDue)
                        }
                        Text(if (dailyDirectOnly) "알림 후 2시간 안에 ‘괜찮아요’를 누르지 않으면 보호자에게 문자를 보냅니다. 잠금을 풀거나 걸어도 안부 요청은 유지됩니다."
                            else "알림 후 2시간 동안 응답도 감지된 활동도 없으면 보호자에게 문자를 보냅니다. 잠금 해제나 걸음 등 활동이 감지되면 자동 완료됩니다.", fontSize = 16.sp)
                        Text("무활동 감지 시간에는 영향을 주지 않는 설정입니다.", fontSize = 14.sp)
                    }
                    if (dailyScheduleText.isNotBlank()) {
                        Text(dailyScheduleText, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    if (dailyCheckInError.isNotBlank()) {
                        Text(
                            dailyCheckInError,
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 16.sp
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    if (!simpleHome) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FilterChip(
                                selected = !dailyCheckInEnabled,
                                onClick = { viewModel.updateDailyCheckIn(null) },
                                label = { Text("사용 안 함") }
                            )
                        }
                        items(listOf(9, 12, 18)) { hour ->
                            FilterChip(
                                selected = dailyCheckInEnabled && dailyCheckInHour == hour,
                                onClick = { viewModel.updateDailyCheckIn(hour) },
                                label = { Text("${hour}시") }
                            )
                        }
                    }
                    if (dailyCheckInEnabled) {
                        OutlinedButton(
                            onClick = viewModel::reportDailySafe,
                            enabled = dailyCheckInDue,
                            modifier = Modifier.fillMaxWidth().height(56.dp)
                        ) {
                            Text(
                                if (dailyCheckInDue) "오늘도 괜찮아요" else "안부 확인 시각을 기다리는 중",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        if (!simpleHome) item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Settings, null)
                        Text("  안전 확인 시간", fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(10.dp))
                    if (BuildConfig.DEBUG) {
                        Text("개발 빌드 빠른 검증", fontSize = 14.sp)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(listOf(1, 5)) { minutes ->
                                FilterChip(
                                    selected = debugMonitorMinutes == minutes,
                                    onClick = { viewModel.updateDebugMonitorMinutes(minutes) },
                                    label = { Text("${minutes}분") }
                                )
                            }
                        }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(listOf(6, 12, 24, 48, 72)) { hours ->
                            FilterChip(
                                selected = monitorHours == hours,
                                onClick = { viewModel.updateMonitorHours(hours) },
                                label = { Text("${hours}시간") }
                            )
                        }
                    }
                    Text(INACTIVITY_CYCLE_GUIDANCE, fontSize = 16.sp)
                    TextButton(onClick = openSetup) { Text("초기 안전 설정 다시 하기") }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    Icon(Icons.Default.Warning, null)
                    Text(
                        "  이 앱은 의료기기가 아니며 질병을 진단·치료·완치·예방하지 않습니다. 119나 전문 안전 서비스를 대신하지 않으며, 휴대전화 전원 꺼짐이나 앱 강제 종료 시 감지와 문자 발송이 작동하지 않을 수 있습니다.",
                        fontSize = 16.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionSetupCard(
    smsGranted: Boolean,
    phoneStateGranted: Boolean,
    smsSetupState: SmsSetupState,
    activityGranted: Boolean,
    notificationGranted: Boolean,
    requestSmsPermission: () -> Unit,
    requestPhonePermission: () -> Unit,
    selectSmsLine: (Int) -> Unit,
    requestActivityPermission: () -> Unit,
    requestNotificationPermission: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("안전 기능 설정을 확인해 주세요", fontWeight = FontWeight.Bold)
            Text(smsSetupState.userMessage(), fontSize = 16.sp)
            if (
                smsSetupState !is SmsSetupState.Blocked ||
                smsSetupState.issue != SmsSetupIssue.UNSUPPORTED_DEVICE
            ) {
                PermissionRow("긴급 문자 발송", smsGranted, requestSmsPermission)
                PermissionRow("SIM 상태 확인", phoneStateGranted, requestPhonePermission)
            }
            PermissionRow("휴대전화 활동 감지", activityGranted, requestActivityPermission)
            PermissionRow("사전 경고 알림", notificationGranted, requestNotificationPermission)

            if (
                smsSetupState is SmsSetupState.Blocked &&
                smsSetupState.issue == SmsSetupIssue.SIM_SELECTION_REQUIRED
            ) {
                smsSetupState.lines.forEach { line ->
                    OutlinedButton(
                        onClick = { selectSmsLine(line.subscriptionId) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("${line.label} 사용")
                    }
                }
            }
        }
    }
}
@Composable
private fun PermissionRow(label: String, granted: Boolean, request: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("$label: ${if (granted) "허용됨" else "필요"}")
        if (!granted) TextButton(onClick = request) { Text("허용") }
    }
}

@Composable
private fun ContactsTab(viewModel: LifeLinkViewModel) {
    val contacts by viewModel.contacts.collectAsState()
    val receipts by viewModel.receipts.collectAsState()
    val savedAlias by viewModel.deviceAlias.collectAsState()
    var alias by remember(savedAlias) { mutableStateOf(savedAlias) }
    var name by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("긴급 연락처 · ${contacts.size}/${MAX_GUARDIANS}명", fontSize = 24.sp, fontWeight = FontWeight.Black)
            Text("보호자를 최대 ${MAX_GUARDIANS}명까지 무료로 등록할 수 있습니다. 긴급 문자는 선택한 SIM으로 모든 보호자에게 보내며 인원과 문자 길이에 따라 통신사 요금이 발생할 수 있습니다.")
            Text("시험 문자가 도착했는지 보호자와 통화한 뒤 기록할 수 있습니다. 회선을 바꾸거나 다시 시험하면 해당 확인 기록이 초기화됩니다.")
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("문자에 표시할 사용자 이름", fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = alias,
                        onValueChange = { alias = it.take(30) },
                        label = { Text("예: 어머니 휴대전화") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(onClick = { viewModel.updateDeviceAlias(alias) }) { Text("이름 저장") }
                }
            }
        }

        if (contacts.size < MAX_GUARDIANS) item {
            OutlinedTextField(
                value = name,
                onValueChange = { if (it.length <= 30) name = it },
                label = { Text("보호자 이름") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = phone,
                onValueChange = { phone = guardianPhoneDigits(it) },
                label = { Text("전화번호") },
                placeholder = { Text("000-0000-0000") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                supportingText = { Text("국내는 010 또는 +82 10, 해외는 +와 국가번호로 시작하세요.") },
                visualTransformation = GuardianPhoneVisualTransformation,
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    viewModel.addContact(name, phone)
                    name = ""
                    phone = ""
                },
                enabled = name.isNotBlank() && isCompleteGuardianPhone(phone),
                modifier = Modifier.fillMaxWidth().height(56.dp)
            ) {
                Icon(Icons.Default.Add, null)
                Text(" 연락처 등록")
            }
        }
        items(contacts, key = { it.id }) { contact ->
            ContactItem(
                contact = contact,
                receipt = receipts[contact.id],
                onReceipt = { event, confirmed -> viewModel.setReceipt(contact.id, event, confirmed) },
                onTest = { viewModel.sendTestSms(contact) },
                onDelete = { viewModel.deleteContact(contact) }
            )
        }
    }
}

@Composable
internal fun ContactItem(contact: Contact, receipt: TestReceipt?, onReceipt: (String, Boolean) -> Unit,
    onTest: () -> Unit, onDelete: () -> Unit) {
    var confirmReceipt by remember(receipt?.eventId) { mutableStateOf(false) }
    if (confirmReceipt && receipt != null) {
        AlertDialog(
            onDismissRequest = { confirmReceipt = false },
            title = { Text("${contact.name} 보호자가 직접 받았다고 알려주셨나요?") },
            text = { Text("최근 시험 문자를 받았다고 확인한 경우에만 기록하세요. 이 기기에만 저장하며, 긴급 문자 발송에는 영향을 주지 않습니다.") },
            confirmButton = {
                Button(onClick = { confirmReceipt = false; onReceipt(receipt.eventId, true) }) { Text("확인했어요") }
            },
            dismissButton = { TextButton(onClick = { confirmReceipt = false }) { Text("취소") } }
        )
    }
    var confirmTest by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showNumber by remember { mutableStateOf(false) }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("${contact.name} 보호자를 삭제할까요?") },
            text = { Text("진행 중인 긴급 문자도 이 번호로 더 이상 재시도하지 않습니다. 통신사에 이미 접수한 문자는 회수할 수 없습니다. 다른 보호자에게는 계속 발송합니다.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("삭제하고 재시도 중단") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("취소") } }
        )
    }
    if (confirmTest) {
        AlertDialog(
            onDismissRequest = { confirmTest = false },
            title = { Text("테스트 문자를 보낼까요?") },
            text = {
                Text(
                    "${contact.name} 보호자(${formatGuardianPhone(contact.phoneNumber)})에게 실제 SMS를 보냅니다. 긴 문자는 여러 건으로 과금될 수 있습니다. " +
                        "이 문자는 자동 재시도하지 않으며 60초 동안 다시 보낼 수 없습니다."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmTest = false
                        onTest()
                    }
                ) { Text("1회 보내기") }
            },
            dismissButton = {
                TextButton(onClick = { confirmTest = false }) { Text("취소") }
            }
        )
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(contact.name, fontWeight = FontWeight.Bold)
                TextButton(onClick = { showNumber = !showNumber }) {
                    Text(if (showNumber) "${formatGuardianPhone(contact.phoneNumber)} · 숨기기"
                        else "**** ${contact.phoneNumber.takeLast(4)} · 번호 확인")
                }
                if (!isCompleteGuardianPhone(guardianPhoneDigits(contact.phoneNumber))) {
                    Text("기존 번호를 확인해 주세요. 잘못된 번호는 삭제 후 다시 등록하세요.", color = MaterialTheme.colorScheme.error)
                }
                TextButton(
                    onClick = { confirmTest = true },
                    modifier = Modifier.height(56.dp)
                ) { Text("테스트 문자 보내기") }
                when {
                    receipt == null -> Text("현재 회선의 시험 문자 수신 기록 없음")
                    receipt.confirmedAtMs == null ->
                        OutlinedButton(onClick = { confirmReceipt = true }) { Text("시험 문자 수신 확인 기록") }
                    else -> {
                        Text("시험 문자 수신 · 직접 기록\n${diagnosticTime(receipt.confirmedAtMs)}")
                        TextButton(onClick = { onReceipt(receipt.eventId, false) }) { Text("확인 기록 취소") }
                    }
                }
            }
            IconButton(onClick = { confirmDelete = true }, modifier = Modifier.size(56.dp)) {
                Icon(Icons.Default.Delete, contentDescription = "삭제", tint = MaterialTheme.colorScheme.error)
            }
        }
    }
}
private const val LOG_PAGE_SIZE = 50

@Composable
internal fun LogsTab(viewModel: LifeLinkViewModel) {
    var days by rememberSaveable { mutableIntStateOf(90) }
    var logLimit by rememberSaveable(days) { mutableIntStateOf(LOG_PAGE_SIZE) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { nowMs = System.currentTimeMillis() }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            nowMs = System.currentTimeMillis()
        }
    }
    val sinceMs = nowMs - TimeUnit.DAYS.toMillis(days.toLong())
    val familyNotice by viewModel.familyNotice.collectAsState()
    val uriHandler = LocalUriHandler.current
    var showPrivacy by remember { mutableStateOf(false) }
    var showFamilyReviews by rememberSaveable { mutableStateOf(false) }
    var familyFilterName by rememberSaveable { mutableStateOf(FamilyReviewFilter.ALL.name) }
    val familyFilter = FamilyReviewFilter.valueOf(familyFilterName)
    val reviews = if (showFamilyReviews) key(days) {
        remember(viewModel, sinceMs) { viewModel.familyHistory(sinceMs) }
            .collectAsState(initial = emptyList()).value
    } else emptyList()
    val filteredReviews = remember(reviews, familyFilter) { filterSafetyReviews(reviews, familyFilter) }
    val eventLogs = if (!showFamilyReviews) key(days) {
        remember(viewModel, sinceMs, logLimit) { viewModel.eventHistory(sinceMs, logLimit + 1) }
            .collectAsState(initial = emptyList()).value
    } else emptyList()
    var pendingFollowUp by remember { mutableStateOf<Pair<SafetyReviewItem, FamilyFollowUpStatus>?>(null) }

    pendingFollowUp?.let { (incident, status) ->
        AlertDialog(
            onDismissRequest = { pendingFollowUp = null },
            title = { Text("${status.label}으로 기록할까요?") },
            text = {
                Text("직접 통화하거나 확인한 결과만 입력해 주세요. 이 기기에만 저장되며 보호자 앱의 응답이 아닙니다. '도움 필요' 기록은 SOS를 보내지 않으며, 어떤 기록도 문자 재시도나 모니터링을 중지하지 않습니다.")
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.recordFamilyFollowUp(incident.incidentId, status)
                    pendingFollowUp = null
                }) { Text("직접 확인한 결과 기록") }
            },
            dismissButton = { TextButton(onClick = { pendingFollowUp = null }) { Text("취소") } }
        )
    }

    if (showPrivacy) {
        PrivacyDialog(
            onDismiss = { showPrivacy = false },
            onOpenPolicy = { uriHandler.openUri(PRIVACY_POLICY_URL) }
        )
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("발송 및 동작 기록", fontSize = 24.sp, fontWeight = FontWeight.Black)
            Text("실제 발송·전달 콜백 결과와 재시도 상태를 기록합니다.")
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.padding(16.dp)) {
                    Text("현재 전송 방식", fontWeight = FontWeight.Bold)
                    Text("선택한 활성 SIM을 통한 자동 문자")
                    Text("이 버전은 위치 정보를 수집하거나 전송하지 않습니다.", fontSize = 16.sp)
                }
            }
        }

        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { showPrivacy = true }) { Text("개인정보 처리방침") }
                TextButton(onClick = viewModel::clearAllLogs) { Text("기록 삭제") }
            }
            HorizontalDivider()
        }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item { FilterChip(!showFamilyReviews, { showFamilyReviews = false }, label = { Text("동작 기록") }) }
                item { FilterChip(showFamilyReviews, { showFamilyReviews = true }, label = { Text("가족 안부 확인 기록") }) }
            }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf(7, 30, 90)) { period ->
                    FilterChip(
                        selected = days == period,
                        onClick = { days = period },
                        label = { Text("최근 ${period}일") },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
            if (familyNotice.isNotBlank()) Text(familyNotice, fontWeight = FontWeight.Bold)
        }
        if (showFamilyReviews) {
            item {
                Text("최근 ${days}일 · ${filteredReviews.size}건 · 발생 시각 최신순")
                Text("이 단말에 기록한 메모입니다. 원격 보호자의 응답이나 문자 수신·열람을 자동 확인한 결과가 아닙니다.")
                Text("가족 확인과 시험 문자 수신 확인 기록은 90일 후 정리됩니다. 기록을 삭제해도 이미 접수한 문자와 진행 중인 재시도는 취소되지 않습니다.")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(FamilyReviewFilter.entries) { filter ->
                        FilterChip(
                            selected = familyFilter == filter,
                            onClick = { familyFilterName = filter.name },
                            label = { Text(filter.label) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("family_filter_${filter.name}")
                        )
                    }
                }
                if (filteredReviews.isEmpty()) Text(if (reviews.isEmpty()) "이 기간에는 보호자 문자 발송을 시도한 사건이 없습니다." else "이 상태의 기록이 없습니다.")
            }
            items(filteredReviews, key = { "review:${it.incidentId}" }) { review ->
                FamilyReviewCard(review) { status -> pendingFollowUp = review to status }
            }
        } else {
            if (eventLogs.isEmpty()) item { Text("이 기간에는 기록이 없습니다.") }
            items(eventLogs.take(logLimit), key = { it.id }) { LogItem(it) }
            if (eventLogs.size > logLimit) item {
                OutlinedButton(
                    onClick = { logLimit += LOG_PAGE_SIZE },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                ) { Text("이전 기록 더 보기") }
            }
        }
    }
}

@Composable
private fun LogItem(eventLog: EventLog) {
    val time = remember(eventLog.timestamp) {
        SimpleDateFormat("MM월 dd일 HH:mm:ss", Locale.KOREA).format(Date(eventLog.timestamp))
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text(eventLog.message, fontWeight = FontWeight.Bold)
            Text(time, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (eventLog.detail.isNotBlank()) Text(eventLog.detail, fontSize = 16.sp)
        }
    }
}

@Composable
private fun SosCountdownDialog(seconds: Int, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        icon = { Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text("SOS 전송까지 ${seconds}초") },
        text = { Text("취소하지 않으면 등록한 보호자에게 도움 요청 문자를 보냅니다.") },
        confirmButton = {
            Button(onClick = onCancel, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text("취소")
            }
        }
    )
}

@Composable
private fun DailyCheckInDialog(deadlineMs: Long, directOnly: Boolean, onSafe: () -> Unit, onHelp: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("오늘도 괜찮으신가요?") },
        text = {
            Column {
                Text(if (directOnly) "직접 응답 설정입니다. ‘괜찮아요’를 눌러야 완료됩니다."
                    else "큰 버튼 하나를 눌러 오늘의 안부를 알려 주세요.")
                if (deadlineMs > 0L) Text("미응답 문자 발송 예정 ${diagnosticTime(deadlineMs)}")
            }
        },
        confirmButton = {
            Button(onClick = onSafe, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text("괜찮아요", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onHelp, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text("도움이 필요해요", color = MaterialTheme.colorScheme.error)
            }
        }
    )
}
@Composable
private fun PreAlertDialog(deadlineMs: Long, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Default.Warning, null) },
        title = { Text("잘 계신가요?") },
        text = { Text("${com.example.monitoring.deadlineNotice(deadlineMs, System.currentTimeMillis())}\n활동이 감지되거나 '무사합니다'를 누르면 취소됩니다.") },
        confirmButton = {
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text("무사합니다", fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
internal fun StartupSetupDialog(onComplete: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Default.Favorite, null, tint = Color(0xFFF0645A)) },
        title = { Text("라이프링크 시작하기") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("한 번 설정하면 휴대전화 활동을 백그라운드에서 확인합니다.")
                Text("설정한 시간 동안 활동이 없거나 매일 안부 확인의 응답 기한을 넘기면 최대 ${MAX_GUARDIANS}명의 보호자에게 SIM 문자를 보냅니다. 홈 화면 SOS로 직접 도움을 요청할 수도 있습니다.")
                Text("문자·SIM 상태·활동 감지·알림 권한은 다음 화면에서 각각 설명하고 요청합니다. 위치 정보는 수집하지 않습니다.", fontSize = 16.sp)
                Text("이 앱은 의료기기가 아니며 119나 전문 안전 서비스를 대신하지 않습니다.", fontSize = 16.sp)
            }
        },
        confirmButton = {
            Button(onClick = onComplete, modifier = Modifier.height(56.dp)) {
                Text("설정 시작")
            }
        }
    )
}

@Composable
private fun PrivacyDialog(onDismiss: () -> Unit, onOpenPolicy: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("개인정보 처리방침") },
        text = {
            Text(
                "보호자 이름과 전화번호, 선택한 SIM, 설정, 매일 안부 응답, 최근 활동 시각, SOS·문자 결과와 수동 가족 확인 기록은 이 기기에만 저장됩니다. " +
                    "긴급 시 사용자 이름, 발송 사유, 마지막 감지 활동·예정 마감·점검 시각과 배터리 상태를 문자 유형에 따라 등록한 보호자에게 기기 SIM 문자로 전달합니다. 활동 감시를 확인할 수 없으면 기록 누락 가능성도 안내합니다. " +
                    "위치, Firebase, Twilio, 광고 SDK, 광고 ID, 결제 SDK 또는 외부 클라우드는 사용하지 않습니다. " +
                    "가족 안부 문구, 기기 상태와 현장 점검 요약은 미리보기와 별도 동의 후 선택한 외부 앱으로만 직접 공유합니다. 가족에게 기기 상태를 공유하면 점검 시각·배터리·절전·권한·SIM·알림·센서·서비스 상태가 포함됩니다. 이름·전화번호·정확한 활동 이력·문자 본문은 제외하고 임시 점검 별칭은 현장 점검에서 선택한 경우에만 포함합니다. 외부 앱의 전송·보관은 해당 앱에서 관리합니다. " +
                    "시험 문자 수신은 보호자에게 확인한 뒤 직접 기록합니다. 동작·가족 확인·시험 문자 수신 기록은 90일 후 정리되며 기록 삭제로 지울 수 있습니다. 보호자 삭제 시 해당 번호로 새 발송 요청을 중단합니다. " +
                    "앱 데이터는 기기 백업에서 제외되며 앱 삭제 시 제거됩니다. 발송 문자는 기기 문자 앱과 상대방 기기에 별도로 남을 수 있으며 회수할 수 없습니다.",
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("확인") } },
        dismissButton = { TextButton(onClick = onOpenPolicy) { Text("전체 방침 열기") } }
    )
}

internal fun notificationSettingsIntent(packageName: String): Intent =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())
    }

private fun formatRemaining(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val remaining = seconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, remaining)
}

internal const val PRIVACY_POLICY_URL =
    "https://bboysilver.github.io/Lifelink-ANDROID/privacy-policy.html"
