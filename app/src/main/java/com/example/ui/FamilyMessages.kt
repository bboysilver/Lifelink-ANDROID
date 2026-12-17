package com.example.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.monitoring.AlertSound
import com.example.monitoring.SmsSetupState

// Only fixed labels may cross the device boundary. Raw errors and SIM labels can contain identifiers.
internal fun familyDeviceSummary(report: SafetyDiagnosticReport, sms: SmsSetupState): String = buildString {
    val env = report.environment
    appendLine("[라이프링크] ${diagnosticTime(report.checkedAtMs)} 기기 점검")
    appendLine(when {
        !report.snapshot.desiredEnabled -> "활동 감지 꺼짐"
        !report.heartbeatFresh -> "감지 서비스 최근 응답 미확인"
        !report.monitoringConfirmed -> "활동 감지 설정 확인 필요"
        else -> "감지 서비스 최근 응답 있음"
    })
    appendLine("배터리 ${env.batteryLabel}")
    appendLine(batteryPolicyLabel(env.batteryPolicy))
    appendLine(if (env.permissionsGranted) "필수 권한 허용됨" else "필수 권한 확인 필요")
    appendLine(if (env.hasActivitySensor) "활동 센서 있음" else "활동 센서 확인 필요")
    appendLine(if (sms is SmsSetupState.Ready && env.phoneGranted) "문자용 SIM 선택됨" else "문자용 SIM 확인 필요")
    if (env.airplaneModeEnabled) appendLine("비행기 모드 켜짐")
    appendLine(when {
        !env.notificationsGranted || env.alertSound == AlertSound.BLOCKED -> "알림 차단됨"
        env.alertSound == AlertSound.SILENT -> "알림 무음 또는 중요도 낮음"
        env.alertSound == AlertSound.CONFIGURED -> "알림 소리 설정됨"
        else -> "알림 소리 미확인"
    })
    append("점검 당시의 기기 상태입니다. 안부와 실제 문자 수신은 직접 확인해 주세요.")
}

@Composable
internal fun FamilyMessageButton(readStatus: (() -> String)? = null) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    OutlinedButton(
        onClick = { open = true },
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("open_family")
    ) {
        Text(if (readStatus == null) "설정 없이 가족 안부 주고받기" else "가족 안부 · 기기 상태 공유",
            fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
    if (open) FamilyMessageDialog(readStatus, { openTextSharesheet(context, it) }, { open = false })
}

@Composable
internal fun FamilyMessageDialog(
    readStatus: (() -> String)?,
    onShare: (String) -> Boolean,
    onDismiss: () -> Unit
) {
    var draft by remember { mutableStateOf<String?>(null) }
    val preview = draft
    var approved by remember(preview) { mutableStateOf(false) }
    var failed by remember(preview) { mutableStateOf(false) }
    val back: () -> Unit = { if (preview == null) onDismiss() else draft = null }
    AlertDialog(
        onDismissRequest = back,
        title = { Text(if (preview == null) "가족 안부" else "보낼 내용 확인") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (preview == null) {
                    Text("문자나 메신저로 직접 주고받으세요. 가족은 앱을 설치하지 않아도 답장할 수 있어요.")
                    FamilyAction("안부 묻기") { draft = "오늘은 어떠세요? 이 메시지에 답장하거나 전화해 주세요." }
                    FamilyAction("괜찮아요") { draft = "저는 지금 괜찮아요. 안부를 물어봐 줘서 고마워요." }
                    FamilyAction("전화 부탁하기") { draft = "통화하고 싶어요. 이 메시지를 보면 전화해 주세요." }
                    if (readStatus != null) FamilyAction("기기 상태 공유") { draft = readStatus() }
                    Text("여기서는 SOS 문자를 보내거나 매일 안부 확인을 완료하지 않습니다. 답장은 보낸 앱에서 확인하세요.")
                } else {
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
                        Text(preview, Modifier.fillMaxWidth().padding(14.dp).testTag("family_preview"), fontSize = 18.sp)
                    }
                    Text("공유창에서 앱과 받는 사람을 직접 고르세요. 외부 앱이 내용을 처리하며 문자·데이터 요금이 발생할 수 있습니다.")
                    Text("라이프링크는 전송·수신 여부를 알 수 없습니다.")
                    ShareConsentRow("내용을 확인하고 외부 앱으로 공유합니다", approved, "family_consent") {
                        approved = it
                    }
                    if (failed) Text("공유창을 열 수 없습니다. 다른 앱을 확인해 주세요.", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (preview != null) Button(
                enabled = approved,
                modifier = Modifier.testTag("family_share"),
                onClick = {
                    if (onShare(preview)) onDismiss() else failed = true
                }
            ) { Text("공유창 열기") }
        },
        dismissButton = { TextButton(onClick = back) { Text(if (preview == null) "닫기" else "뒤로") } }
    )
}

@Composable
private fun FamilyAction(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Text(label, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}
