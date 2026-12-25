package com.claudebot.app.ui

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.claudebot.app.MonitorController
import com.claudebot.app.ui.screens.MissionControlContent
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class MonitorTabTest {
    @get:Rule val rule = createComposeRule()
    private val server = MockWebServer()
    private val actions = CopyOnWriteArrayList<String>()
    @Volatile private var paused = false

    @After fun close() = server.shutdown()

    private fun show() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                fun item() = """{"id":"test-timer","name":"Team updates","kind":"timer",
                  "schedule":"Every 15 minutes","state":"${if (paused) "paused" else "active"}",
                  "last_run":1700000000,"last_result":"success","next_run":${if (paused) "null" else "1800000000"}}"""
                if (request.getHeader("Authorization") != "Bearer test") return MockResponse().setResponseCode(403)
                if (request.method == "GET" && request.path == "/api/monitors/0") {
                    val worker = """{"id":"test-pm","name":"Review checks","kind":"pm2","schedule":"Every minute","state":"active"}"""
                    return MockResponse().setBody("[${item()},$worker]")
                }
                actions.add("${request.path} ${request.body.readUtf8()}")
                if (request.path == "/api/monitors/0/test-pm") return MockResponse().setResponseCode(409)
                paused = !paused
                return MockResponse().setBody(item())
            }
        }
        server.start()
        val url = server.url("/api/monitors/0")
        rule.setContent {
            val scope = rememberCoroutineScope()
            val monitors = remember {
                MonitorController(scope, OkHttpClient()) {
                    Request.Builder().url(url).header("Authorization", "Bearer test")
                }
            }
            MissionControlContent(
                activeTasks = emptyMap(), scheduledTasks = emptyList(), monitors = monitors, goals = emptyList(),
                onCancel = {}, onPause = {}, onResume = {}, onJumpToSession = {},
                onToggleSchedule = { _, _ -> }, onTriggerSchedule = {}, onEditSchedule = { _, _, _, _ -> },
                onDeleteSchedule = {}, onAddSchedule = {}, onPauseGoal = {}, onResumeGoal = {},
                onCancelGoal = {}, onDeleteGoal = {},
            )
        }
        rule.onNodeWithText("Monitors").performClick()
        waitForText("2 active")
    }

    private fun waitForText(text: String) {
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun timerRoundTripAndReopen() {
        show()
        rule.onNodeWithText("Succeeded", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("monitor-action-test-timer").performClick()
        waitForText("Resume")
        rule.onNodeWithText("Next ", substring = true).assertDoesNotExist()
        rule.onNode(hasText("Active") and hasClickAction() and isSelectable()).performClick()
        rule.onNodeWithText("Monitors").performClick()
        waitForText("1 paused")
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasTestTag("monitor-action-test-timer") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("monitor-action-test-timer").performClick()
        waitForText("Next ")
        assertEquals(listOf("/api/monitors/0/test-timer {\"action\":\"pause\"}",
            "/api/monitors/0/test-timer {\"action\":\"resume\"}"), actions.toList())
    }

    @Test fun pmConfirmationAndBusyRecovery() {
        show()
        rule.onNodeWithTag("monitor-action-test-pm").performClick()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(0, actions.size)
        rule.onNodeWithTag("monitor-action-test-pm").performClick()
        rule.onNodeWithText("Pause monitor").performClick()
        waitForText("Work is in progress")
        rule.onNodeWithTag("monitor-action-test-pm").assertIsNotEnabled()
        rule.onNodeWithText("Refresh").performClick()
        waitForText("2 active")
        rule.onNodeWithTag("monitor-action-test-pm").assertIsEnabled()
        assertEquals(listOf("/api/monitors/0/test-pm {\"action\":\"pause\"}"), actions.toList())
    }
}
