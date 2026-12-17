package com.example.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.data.MonitoringRuntimeState
import com.example.data.MonitoringSnapshot
import com.example.monitoring.AlertSound
import com.example.monitoring.SmsLine
import com.example.monitoring.SmsSetupIssue
import com.example.monitoring.SmsSetupState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FamilyMessageTest {
    @get:Rule val composeRule = createComposeRule()

    private val snapshot = MonitoringSnapshot(true, MonitoringRuntimeState.RUNNING,
        "private error", 50_000, 40, 0, 100, "private activity", 0, "private alias")
    private val environment = DiagnosticEnvironment(true, true, true, true, true,
        BatteryPolicy.RESTRICTED, alertSound = AlertSound.SILENT, batteryPercent = 20)

    @Test fun deviceMessageUsesOnlyApprovedLabelsAndDoesNotClaimSafety() {
        val report = SafetyDiagnosticReport(snapshot, environment, "private reason", 10_000)
        val sms = SmsSetupState.Ready(SmsLine(44, 2, "private 01012345678"))
        val text = familyDeviceSummary(report, sms)
        listOf("20%", "충전", "백그라운드 제한", "무음", "최근 응답 미확인").forEach {
            assertTrue(it, it in text)
        }
        listOf("private", "01012345678", "괜찮아요", "실행이 확인되었습니다").forEach {
            assertFalse(it, it in text)
        }
        val missing = familyDeviceSummary(report.copy(environment = environment.copy(
            batteryPercent = null, smsGranted = false, hasActivitySensor = false, airplaneModeEnabled = true
        )), SmsSetupState.Blocked(SmsSetupIssue.NO_ACTIVE_SIM))
        listOf("잔량 미확인", "권한 확인 필요", "센서 확인 필요", "비행기 모드", "SIM 확인 필요").forEach {
            assertTrue(it, it in missing)
        }
    }

    @Test fun unknownBatteryIsNotReportedAsEmptyOrFullyCharged() {
        for (value in listOf(null, -1, 101)) {
            assertEquals("잔량 미확인", environment.copy(batteryPercent = value).batteryLabel)
        }
        assertTrue("충전" in environment.copy(batteryPercent = 0).batteryLabel)
        assertEquals("21%", environment.copy(batteryPercent = 21).batteryLabel)
    }

    @Test fun manualRequestsWorkBeforeSetupAndNeverIncludeDeviceData() {
        val shared = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme { FamilyMessageDialog(null, { shared.add(it) }, {}) }
        }
        composeRule.onNodeWithText("기기 상태 공유").assertDoesNotExist()
        composeRule.onNodeWithText("안부 묻기").performScrollTo().performClick()
        composeRule.onNodeWithTag("family_preview").assertTextContains("답장", substring = true)
        composeRule.onNodeWithTag("family_consent").performScrollTo().performClick()
        composeRule.onNodeWithText("뒤로").performClick()
        composeRule.onNodeWithText("괜찮아요").performScrollTo().performClick()
        composeRule.onNodeWithTag("family_share").assertIsNotEnabled()
        assertTrue(shared.isEmpty())
        composeRule.onNodeWithTag("family_consent").performScrollTo().performClick()
        composeRule.onNodeWithTag("family_share").performClick()
        composeRule.runOnIdle { assertEquals(listOf("저는 지금 괜찮아요. 안부를 물어봐 줘서 고마워요."), shared) }
    }

    @Test fun previewIsFrozenUntilReselectedAndFailureDoesNotClaimDelivery() {
        var reads = 0
        var submitted = ""
        composeRule.setContent {
            MaterialTheme {
                FamilyMessageDialog({ "점검 결과 ${++reads}" }, { submitted = it; false }, {})
            }
        }
        composeRule.onNodeWithText("기기 상태 공유").performScrollTo().performClick()
        composeRule.onNodeWithTag("family_consent").performScrollTo().performClick()
        composeRule.onNodeWithTag("family_share").performClick()
        composeRule.onNodeWithText("공유창을 열 수 없습니다", substring = true).assertExists()
        composeRule.runOnIdle {
            assertEquals("점검 결과 1", submitted)
            assertEquals(1, reads)
        }
    }
}
