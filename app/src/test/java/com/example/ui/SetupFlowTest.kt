package com.example.ui

import com.example.data.TestSmsVerificationState
import com.example.monitoring.SmsLine
import com.example.monitoring.SmsSetupIssue
import com.example.monitoring.SmsSetupState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import androidx.compose.ui.text.AnnotatedString

class SetupFlowTest {
    @Test
    fun guardianPhoneFormatsAsDigitsAreEntered() {
        assertEquals("010", formatGuardianPhone("010"))
        assertEquals("010-1234", formatGuardianPhone("0101234"))
        assertEquals("010-1234-5678", formatGuardianPhone("01012345678"))
    }

    @Test
    fun guardianPhoneDoesNotTurnInvalidInputIntoADifferentNumber() {
        assertEquals("010a1234-567899", guardianPhoneDigits("010a1234-567899"))
        assertEquals("010123456789", guardianPhoneDigits("010123456789"))
        assertEquals("+14155550123", guardianPhoneDigits("+1 415 555 0123"))
    }

    @Test
    fun internationalKoreanMobileRetainsEverySubscriberDigit() {
        assertEquals("01000000000", guardianPhoneDigits("+82 10 0000 0000"))
    }

    @Test
    fun guardianPhoneKeepsRawDigitsSeparateFromDisplayedHyphens() {
        assertEquals("01012345678", guardianPhoneDigits("010-1234-5678"))
        val transformed = GuardianPhoneVisualTransformation.filter(AnnotatedString("01012345678"))

        assertEquals("010-1234-5678", transformed.text.text)
        assertEquals(5, transformed.offsetMapping.originalToTransformed(4))
        assertEquals(4, transformed.offsetMapping.transformedToOriginal(5))
    }

    @Test
    fun unsupportedDeviceExplainsWhySosCannotRun() {
        val reason = SafetyReadiness.sosBlockReason(
            smsSetupState = SmsSetupState.Blocked(SmsSetupIssue.UNSUPPORTED_DEVICE),
            smsPermissionGranted = false,
            hasEmergencyContacts = true
        )

        assertEquals(
            "Wi-Fi 전용 기기에서는 SOS 문자를 보낼 수 없습니다. SMS가 가능한 기기를 사용해 주세요.",
            reason
        )
    }

    @Test
    fun monitoringRequiresSuccessfulTestSms() {
        val reason = SafetyReadiness.monitoringBlockReason(
            smsSetupState = readyState(),
            smsPermissionGranted = true,
            phonePermissionGranted = true,
            activityPermissionGranted = true,
            notificationPermissionGranted = true,
            hasEmergencyContacts = true,
            testSmsState = TestSmsVerificationState.FAILED
        )

        assertEquals("보호자 시험 문자 발송을 확인한 뒤 모니터링을 시작해 주세요.", reason)
    }

    @Test
    fun allVerifiedRequirementsAllowMonitoring() {
        assertNull(
            SafetyReadiness.monitoringBlockReason(
                smsSetupState = readyState(),
                smsPermissionGranted = true,
                phonePermissionGranted = true,
                activityPermissionGranted = true,
                notificationPermissionGranted = true,
                hasEmergencyContacts = true,
                testSmsState = TestSmsVerificationState.SUCCESS
            )
        )
    }

    private fun readyState(): SmsSetupState = SmsSetupState.Ready(
        SmsLine(subscriptionId = 1, slotIndex = 0, label = "SIM 1")
    )
    @Test
    fun legacySetupStepsCollapseIntoThreeOnboardingPages() {
        assertEquals(OnboardingPage.GUIDE, SetupStep.DEVICE.onboardingPage())
        assertEquals(OnboardingPage.GUIDE, SetupStep.INTRO.onboardingPage())
        assertEquals(OnboardingPage.PROTECTOR, SetupStep.CONTACT.onboardingPage())
        assertEquals(OnboardingPage.PROTECTOR, SetupStep.PERMISSIONS.onboardingPage())
        assertEquals(OnboardingPage.PROTECTOR, SetupStep.TEST_SMS.onboardingPage())
        assertEquals(OnboardingPage.MONITORING, SetupStep.MONITORING.onboardingPage())
    }
}
