package com.example.ui

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.monitoring.SmsSetupIssue
import com.example.monitoring.SmsSetupState
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DashboardUiTest {
    @get:Rule val composeRule = createComposeRule()
    private val viewModelStore = ViewModelStore()
    private lateinit var viewModel: LifeLinkViewModel

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("lifelink_monitoring", Context.MODE_PRIVATE).edit().clear().commit()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        viewModel = LifeLinkViewModel(context)
        viewModelStore.put("dashboard-test", viewModel)
    }

    @After fun tearDown() { viewModelStore.clear() }

    @Test fun homeKeepsSafetyControlsAndHasNoSubscriptionTeaser() {
        composeRule.setContent {
            MaterialTheme {
                DashboardTab(viewModel, SafetyPermissions(false, false, false, false),
                    SmsSetupState.Blocked(SmsSetupIssue.NO_ACTIVE_SIM), {}, {}, {}, {}, {})
            }
        }
        composeRule.onNodeWithText("라이프링크", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_list").performScrollToNode(hasText("이 앱은 의료기기가", substring = true))
        composeRule.onNodeWithText("Life Link Family", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("무료 체험 예정", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("3,900원", substring = true).assertDoesNotExist()
    }

    @Test fun diagnosticsRoutesToFieldVisitWithoutRestartingSetup() {
        var setupRestarted = false
        composeRule.setContent {
            MaterialTheme {
                DashboardTab(viewModel, SafetyPermissions(false, false, false, false),
                    SmsSetupState.Blocked(SmsSetupIssue.NO_ACTIVE_SIM), {}, {}, {}, {}, { setupRestarted = true })
            }
        }
        composeRule.onNodeWithTag("dashboard_list").performScrollToNode(hasTestTag("open_diagnostics"))
        composeRule.onNodeWithTag("open_diagnostics").performClick()
        composeRule.onNodeWithTag("open_field_visit").performScrollTo().performClick()
        composeRule.onNodeWithText("현장 방문 · 기기 상태 점검").assertIsDisplayed()
        composeRule.runOnIdle { assertFalse(setupRestarted) }
    }

    @Test fun familyActionsAreFreeAndStatusPreviewCannotSendWithoutConsent() {
        viewModel.updateSimpleHome(true)
        composeRule.setContent {
            MaterialTheme {
                DashboardTab(viewModel, SafetyPermissions(false, false, false, false),
                    SmsSetupState.Blocked(SmsSetupIssue.NO_ACTIVE_SIM), {}, {}, {}, {}, {})
            }
        }
        composeRule.onNodeWithTag("dashboard_list").performScrollToNode(hasTestTag("open_family"))
        composeRule.onNodeWithTag("open_family").performClick()
        composeRule.onNodeWithText("기기 상태 공유").performScrollTo().performClick()
        composeRule.onNodeWithTag("family_preview").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("family_share").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText("뒤로").performClick()
        composeRule.onNodeWithText("안부 묻기").performScrollTo().performClick()
        composeRule.onNodeWithTag("family_share").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test fun historyWindowAppliesToBothLogsAndFamilyReviews() {
        composeRule.setContent { MaterialTheme { LogsTab(viewModel) } }
        composeRule.onNodeWithText("최근 90일").performScrollTo().assertIsSelected()
        composeRule.onNodeWithText("최근 7일").performClick()
        composeRule.onNodeWithText("가족 안부 확인 기록").performScrollTo().performClick()
        composeRule.onNodeWithText("최근 7일").assertIsSelected()
        composeRule.onNodeWithText("최근 7일 · 0건", substring = true).performScrollTo().assertIsDisplayed()
    }
}
