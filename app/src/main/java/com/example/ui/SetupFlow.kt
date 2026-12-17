package com.example.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.data.Contact
import com.example.data.MAX_GUARDIANS
import com.example.data.TestSmsVerification
import com.example.data.TestSmsVerificationState
import com.example.monitoring.SmsSetupIssue
import com.example.monitoring.SmsSetupState
import com.example.monitoring.userMessage

enum class SetupStep {
    DEVICE,
    INTRO,
    CONTACT,
    PERMISSIONS,
    TEST_SMS,
    MONITORING;

    companion object {
        fun fromStored(value: Int): SetupStep = entries.getOrElse(value) { DEVICE }
    }
}

internal enum class OnboardingPage {
    GUIDE,
    PROTECTOR,
    MONITORING
}

private val domesticMobile = Regex("010[0-9]{8}")
private val koreanMobile = Regex("\\+8210[0-9]{8}")
private val internationalPhone = Regex("\\+[1-9][0-9]{7,14}")

internal fun guardianPhoneDigits(input: String): String {
    val compact = input.filterNot { it == '-' || it.isWhitespace() }
    return when {
        koreanMobile.matches(compact) -> "0" + compact.drop(3)
        compact.removePrefix("+").all { it in '0'..'9' } -> compact
        else -> input
    }
}

internal fun formatGuardianPhone(input: String): String {
    val digits = guardianPhoneDigits(input)
    return when {
        !digits.startsWith("010") || digits.length > 11 || !digits.all(Char::isDigit) -> digits
        digits.length <= 3 -> digits
        digits.length <= 7 -> "${digits.take(3)}-${digits.drop(3)}"
        else -> "${digits.take(3)}-${digits.substring(3, 7)}-${digits.drop(7)}"
    }
}

internal object GuardianPhoneVisualTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (!text.text.startsWith("010") || text.length > 11 || !text.text.all { it in '0'..'9' }) {
            return TransformedText(text, OffsetMapping.Identity)
        }
        val formatted = formatGuardianPhone(text.text)
        val offsetMapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int =
                formatGuardianPhone(text.text.take(offset)).length

            override fun transformedToOriginal(offset: Int): Int =
                formatted.take(offset).count(Char::isDigit)
        }
        return TransformedText(AnnotatedString(formatted), offsetMapping)
    }
}

internal fun isCompleteGuardianPhone(input: String): Boolean =
    domesticMobile.matches(input) || (!input.startsWith("+82") && internationalPhone.matches(input))

internal fun SetupStep.onboardingPage(): OnboardingPage = when (this) {
    SetupStep.DEVICE,
    SetupStep.INTRO -> OnboardingPage.GUIDE
    SetupStep.CONTACT,
    SetupStep.PERMISSIONS,
    SetupStep.TEST_SMS -> OnboardingPage.PROTECTOR
    SetupStep.MONITORING -> OnboardingPage.MONITORING
}
internal object SafetyReadiness {
    fun monitoringBlockReason(
        smsSetupState: SmsSetupState,
        smsPermissionGranted: Boolean,
        phonePermissionGranted: Boolean,
        activityPermissionGranted: Boolean,
        notificationPermissionGranted: Boolean,
        hasEmergencyContacts: Boolean,
        testSmsState: TestSmsVerificationState
    ): String? {
        if (smsSetupState is SmsSetupState.Blocked) return smsSetupState.userMessage()
        if (!notificationPermissionGranted) return "사전 경고를 받으려면 알림 권한을 허용해 주세요."
        if (!activityPermissionGranted) return "활동을 확인하려면 활동 인식 권한을 허용해 주세요."
        if (!phonePermissionGranted) return "SMS 회선을 확인하려면 전화 상태 권한을 허용해 주세요."
        if (!smsPermissionGranted) return "보호자에게 문자를 보내려면 SMS 권한을 허용해 주세요."
        if (!hasEmergencyContacts) return "비상연락처를 최소 1명 등록해 주세요."
        if (testSmsState != TestSmsVerificationState.SUCCESS) {
            return "보호자 시험 문자 발송을 확인한 뒤 모니터링을 시작해 주세요."
        }
        return null
    }

    fun sosBlockReason(
        smsSetupState: SmsSetupState,
        smsPermissionGranted: Boolean,
        hasEmergencyContacts: Boolean
    ): String? {
        if (smsSetupState is SmsSetupState.Blocked) {
            return when (smsSetupState.issue) {
                SmsSetupIssue.UNSUPPORTED_DEVICE ->
                    "Wi-Fi 전용 기기에서는 SOS 문자를 보낼 수 없습니다. SMS가 가능한 기기를 사용해 주세요."
                SmsSetupIssue.NO_ACTIVE_SIM -> "활성화된 SMS 가능 SIM이 없습니다."
                else -> smsSetupState.userMessage()
            }
        }
        if (!hasEmergencyContacts) return "비상연락처를 먼저 등록해 주세요."
        if (!smsPermissionGranted) return "SOS 문자를 보내려면 SMS 권한을 허용해 주세요."
        return null
    }
}

@Composable
internal fun SetupWizardDialog(
    step: SetupStep,
    smsSetupState: SmsSetupState,
    contacts: List<Contact>,
    testSmsVerification: TestSmsVerification,
    monitorHours: Int,
    smsGranted: Boolean,
    phoneGranted: Boolean,
    activityGranted: Boolean,
    notificationGranted: Boolean,
    onRefreshDevice: () -> Unit,
    onSelectSmsLine: (Int) -> Unit,
    onAddContact: (String, String) -> Unit,
    onDeleteContact: (Contact) -> Unit,
    onRequestSms: () -> Unit,
    onRequestPhone: () -> Unit,
    onRequestActivity: () -> Unit,
    onRequestNotification: () -> Unit,
    onSendTestSms: (Contact) -> Unit,
    onSetHours: (Int) -> Unit,
    onAdvance: (SetupStep) -> Unit,
    onComplete: () -> Unit,
    userNotice: String = ""
) {
    val page = step.onboardingPage()
    val uriHandler = LocalUriHandler.current
    var consented by rememberSaveable { mutableStateOf(page != OnboardingPage.GUIDE) }
    var contactName by rememberSaveable { mutableStateOf("") }
    var deletingContact by remember { mutableStateOf<Contact?>(null) }
    deletingContact?.let { contact ->
        AlertDialog(
            onDismissRequest = { deletingContact = null },
            title = { Text("${contact.name} 보호자를 삭제하고 다시 입력할까요?") },
            text = { Text("이 번호로 새 문자를 요청하지 않습니다. 통신사에 접수한 문자는 취소할 수 없습니다.") },
            confirmButton = {
                TextButton(onClick = { deletingContact = null; onDeleteContact(contact) }) { Text("삭제") }
            },
            dismissButton = { TextButton(onClick = { deletingContact = null }) { Text("취소") } }
        )
    }
    var contactPhone by rememberSaveable { mutableStateOf("") }
    val permissionsReady = smsGranted && phoneGranted && activityGranted && notificationGranted
    val smsReady = smsSetupState is SmsSetupState.Ready
    val onboardingContact = contacts.firstOrNull()

    AlertDialog(
        onDismissRequest = {},
        title = {
            Column {
                Text("안전 설정 ${page.ordinal + 1}/3", fontWeight = FontWeight.Bold)
                Text(setupTitle(page))
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (page) {
                    OnboardingPage.GUIDE -> {
                        FamilyMessageButton()
                        Text("Life Link의 긴급 알림은 기기의 활성 SIM으로 실제 SMS를 보냅니다.")
                        Text(smsSetupState.userMessage(), fontWeight = FontWeight.Bold)
                        if (smsSetupState is SmsSetupState.Blocked &&
                            smsSetupState.issue == SmsSetupIssue.UNSUPPORTED_DEVICE
                        ) {
                            Text(
                                "이 기기는 이동통신사 SMS를 지원하지 않아 핵심 기능을 사용할 수 없습니다. " +
                                    "SMS가 가능한 스마트폰 또는 SIM 지원 태블릿에서 설치해 주세요."
                            )
                        }
                        OutlinedButton(onClick = onRefreshDevice, modifier = Modifier.fillMaxWidth()) {
                            Text("기기 상태 다시 확인")
                        }
                        Spacer(Modifier.height(4.dp))
                        Text("설정 시간 동안 유효한 활동이 없으면 등록한 보호자에게 SMS를 보냅니다.")
                        Text("같은 무활동 경고는 반복하지 않습니다. 새 활동이 확인되면 설정 시간을 다시 계산합니다. 실패 재시도는 별도입니다.")
                        Text("119 신고나 의료기기를 대신하지 않으며, 전원 꺼짐·강제 종료·통신 장애에서는 작동하지 않을 수 있습니다.")
                        Text("위치는 수집하지 않습니다. 연락처, 활동 확인 시각과 문자 결과는 기기에 저장합니다. 발송한 문자는 기기의 문자 앱에도 남을 수 있습니다.")
                        Text("사용자 이름·발송 사유·마지막 감지 활동·예정 마감·점검·요청 시각·배터리 상태는 등록한 보호자에게 문자로 전송되며, 통신 요금제에 따라 문자 요금이 발생할 수 있습니다.")
                        TextButton(onClick = { uriHandler.openUri(PRIVACY_POLICY_URL) }) {
                            Text("개인정보처리방침 읽기")
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = consented, onCheckedChange = { consented = it })
                            Text("개인정보 처리방침과 SMS 발송 안내에 동의합니다.")
                        }
                    }
                    OnboardingPage.PROTECTOR -> {
                        Text("처음에는 문자를 받을 보호자 1명만 등록합니다.", fontWeight = FontWeight.Bold)
                        Text("설정 후 연락처 화면에서 최대 ${MAX_GUARDIANS}명까지 무료로 등록할 수 있습니다. 통신사 문자 요금은 별도입니다.")
                        if (onboardingContact == null) {
                            OutlinedTextField(
                                value = contactName,
                                onValueChange = { if (it.length <= 30) contactName = it },
                                label = { Text("보호자 이름") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = contactPhone,
                                onValueChange = { contactPhone = guardianPhoneDigits(it) },
                                label = { Text("전화번호") },
                                placeholder = {
                                    Text(
                                        "000-0000-0000",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                visualTransformation = GuardianPhoneVisualTransformation,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    onAddContact(contactName, contactPhone)
                                    if (contactName.isNotBlank() && isCompleteGuardianPhone(contactPhone)) {
                                        contactName = ""
                                        contactPhone = ""
                                    }
                                },
                                enabled = contactName.isNotBlank() && isCompleteGuardianPhone(contactPhone),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("보호자 1명 등록") }
                            Text("국내 휴대전화는 010 또는 +82 10, 해외 번호는 +와 국가번호로 시작해 주세요.")
                        } else {
                            Text(
                                "등록 완료: ${onboardingContact.name} · " +
                                    formatGuardianPhone(onboardingContact.phoneNumber)
                            )
                            TextButton(onClick = { deletingContact = onboardingContact }) { Text("삭제 후 다시 입력") }
                        }

                        Spacer(Modifier.height(4.dp))
                        Text("각 권한은 표시된 안전 기능에만 사용합니다.")
                        SetupPermissionRow("1. 사전 경고 알림", notificationGranted, onRequestNotification)
                        SetupPermissionRow("2. 활동 인식", activityGranted, onRequestActivity)
                        SetupPermissionRow("3. SIM 상태 확인", phoneGranted, onRequestPhone)
                        SetupPermissionRow("4. 보호자 SMS 발송", smsGranted, onRequestSms)
                        Text(smsSetupState.userMessage(), fontWeight = FontWeight.Bold)
                        if (smsSetupState is SmsSetupState.Blocked &&
                            smsSetupState.issue in setOf(
                                SmsSetupIssue.SIM_SELECTION_REQUIRED,
                                SmsSetupIssue.SIM_CHANGED
                            )
                        ) {
                            smsSetupState.lines.forEach { line ->
                                OutlinedButton(
                                    onClick = { onSelectSmsLine(line.subscriptionId) },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("${line.label} 사용") }
                            }
                        }

                        Spacer(Modifier.height(4.dp))
                        Text("모니터링을 켜기 전에 번호와 보호자 동의를 확인하세요. 아래 버튼을 누르면 실제 시험 문자를 보냅니다. 긴 문자는 여러 건으로 과금될 수 있습니다.")
                        Text("시험 문자는 자동 재시도하지 않으며 60초 동안 다시 보낼 수 없습니다.")
                        onboardingContact?.let { contact ->
                            OutlinedButton(
                                onClick = { onSendTestSms(contact) },
                                enabled = permissionsReady && smsReady &&
                                    testSmsVerification.state != TestSmsVerificationState.PENDING,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("${contact.name}에게 시험 문자 보내기") }
                        }
                        val message = testSmsVerification.message.ifBlank {
                            "아직 시험 문자 발송을 확인하지 않았습니다."
                        }
                        Text(message, fontWeight = FontWeight.Bold)
                    }
                    OnboardingPage.MONITORING -> {
                        Text("활동이 없을 때 보호자에게 알릴 시간을 선택해 주세요.")
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(6, 12, 24).forEach { hours ->
                                FilterChip(
                                    selected = monitorHours == hours,
                                    onClick = { onSetHours(hours) },
                                    label = { Text("${hours}시간") }
                                )
                            }
                        }
                        Text("선택: ${monitorHours}시간")
                        Text("설정을 마치면 백그라운드 안전 모니터링이 시작됩니다.")
                    }
                }
                if (userNotice.isNotBlank()) {
                    Text(userNotice, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(4.dp))
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    when (page) {
                        OnboardingPage.GUIDE -> onAdvance(SetupStep.CONTACT)
                        OnboardingPage.PROTECTOR -> onAdvance(SetupStep.MONITORING)
                        OnboardingPage.MONITORING -> onComplete()
                    }
                },
                enabled = when (page) {
                    OnboardingPage.GUIDE -> consented && (
                        smsSetupState !is SmsSetupState.Blocked ||
                            smsSetupState.issue in setOf(
                                SmsSetupIssue.PHONE_PERMISSION_REQUIRED,
                                SmsSetupIssue.SIM_SELECTION_REQUIRED,
                                SmsSetupIssue.SIM_CHANGED
                            )
                        )
                    OnboardingPage.PROTECTOR -> onboardingContact != null && permissionsReady &&
                        smsReady && testSmsVerification.state == TestSmsVerificationState.SUCCESS
                    OnboardingPage.MONITORING -> true
                }
            ) { Text(if (page == OnboardingPage.MONITORING) "안전 모니터링 시작" else "다음") }
        },
        dismissButton = {
            if (page != OnboardingPage.GUIDE) {
                TextButton(
                    onClick = {
                        onAdvance(
                            if (page == OnboardingPage.MONITORING) SetupStep.CONTACT else SetupStep.DEVICE
                        )
                    }
                ) {
                    Text("이전")
                }
            }
        }
    )
}

@Composable
private fun SetupPermissionRow(label: String, granted: Boolean, request: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Text(if (granted) "허용됨" else "허용 필요")
        Switch(
            checked = granted,
            onCheckedChange = { checked ->
                if (checked && !granted) request()
            },
            enabled = !granted,
            modifier = Modifier.semantics {
                contentDescription = "$label 권한 ${if (granted) "허용됨" else "허용 필요"}"
            }
        )
    }
}

private fun setupTitle(page: OnboardingPage): String = when (page) {
    OnboardingPage.GUIDE -> "기능·기기 안내"
    OnboardingPage.PROTECTOR -> "보호자·권한·시험 문자"
    OnboardingPage.MONITORING -> "안심 시간과 시작"
}
