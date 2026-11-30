package com.openminis.app.agent

import com.openminis.app.tools.AgentTools
import com.openminis.app.tools.FinishGoalTool
import com.openminis.app.ui.chat.ChatPayloadCodec
import com.openminis.app.ui.settings.FeatureTutorialCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalModeEngineTest {

    @Test
    fun parseSlashInput_handlesStartCancelStatusUsageAndFullWidthSlash() {
        assertEquals(
            GoalModeEngine.SlashAction.Start("Migrate auth to OAuth2 and verify all tests pass"),
            GoalModeEngine.parseSlashInput("/goal Migrate auth to OAuth2 and verify all tests pass"),
        )
        assertEquals(
            GoalModeEngine.SlashAction.Start("修复所有失败单测"),
            GoalModeEngine.parseSlashInput("／goal 修复所有失败单测"),
        )
        assertEquals(GoalModeEngine.SlashAction.Cancel, GoalModeEngine.parseSlashInput("/goal cancel"))
        assertEquals(GoalModeEngine.SlashAction.Cancel, GoalModeEngine.parseSlashInput("/GOAL STOP"))
        assertEquals(GoalModeEngine.SlashAction.Status, GoalModeEngine.parseSlashInput("/goal status"))
        assertEquals(GoalModeEngine.SlashAction.ShowUsage, GoalModeEngine.parseSlashInput("/goal"))
        assertNull(GoalModeEngine.parseSlashInput("/plan"))
        assertNull(GoalModeEngine.parseSlashInput("goal without slash"))
    }

    @Test
    fun singleActiveGoalInvariant_startingNewGoalCancelsPriorActiveGoal() {
        val g1 = GoalModeEngine.createGoal("First objective", nowMs = 1_000L)
        val h1 = GoalModeEngine.activateInHistory(emptyList(), g1, nowMs = 1_000L)
        assertEquals(1, h1.size)
        assertTrue(h1[0].isActive)

        val g2 = GoalModeEngine.createGoal("Second objective", nowMs = 5_000L)
        val h2 = GoalModeEngine.activateInHistory(h1, g2, nowMs = 5_000L)
        assertEquals(2, h2.size)
        assertEquals(GoalModeEngine.GoalStatus.CANCELLED, h2[0].status)
        assertEquals(5_000L, h2[0].endedAtMs)
        assertEquals(GoalModeEngine.GoalStatus.ACTIVE, h2[1].status)
        assertEquals("Second objective", h2[1].objective)
    }

    @Test
    fun stopHookReminder_containsAuditMetadataAndIsHiddenBySystemReminderStripper() {
        val g1 = GoalModeEngine.createGoal("Ensure gradle check passes", nowMs = 10_000L)
        val h1 = GoalModeEngine.activateInHistory(emptyList(), g1, nowMs = 10_000L)
        val (incremented, _) = GoalModeEngine.incrementContinuationInHistory(h1)
        assertNotNull(incremented)
        assertEquals(1, incremented!!.continuationCount)

        val reminder = GoalModeEngine.buildStopHookReminder(incremented, nowMs = 135_000L)
        assertTrue(GoalModeEngine.isStopHookReminderText(reminder))
        assertTrue(reminder.contains("#1"))
        assertTrue(reminder.contains("2m 05s"))
        assertTrue(reminder.contains("Ensure gradle check passes"))
        assertTrue(reminder.contains("finish_goal"))

        // Critical invariant: hidden stop-hook nudges must never render as user bubbles on reload.
        assertEquals("", ChatPayloadCodec.stripSystemReminders(reminder).trim())
    }

    @Test
    fun finishGoalTool_requiresEvidenceForCompletionAndAllowsCancellation() {
        val active = GoalModeEngine.createGoal("Ship /goal mode", nowMs = 1_000L)

        // Reject completion with no evidence.
        val (missingEvCall, missingEvResult) = FinishGoalTool.evaluate(
            argsJson = """{"status":"completed","summary":"All done"}""",
            activeGoal = active,
        )
        assertNull(missingEvCall)
        assertFalse(missingEvResult.success)
        assertTrue(missingEvResult.output.contains("Evidence required"))

        // Accept completion with concrete evidence.
        val (validCall, validResult) = FinishGoalTool.evaluate(
            argsJson = """{"status":"completed","summary":"Implemented /goal","evidence":["GoalModeEngine.kt added","GoalModeEngineTest passed 6/6"]}""",
            activeGoal = active,
        )
        assertNotNull(validCall)
        assertTrue(validResult.success)
        assertEquals(GoalModeEngine.GoalStatus.COMPLETED, validCall!!.status)
        assertEquals(2, validCall.evidence.size)

        // Accept cancellation without evidence.
        val (cancelCall, cancelResult) = FinishGoalTool.evaluate(
            argsJson = """{"status":"cancelled","summary":"User asked to stop"}""",
            activeGoal = active,
        )
        assertNotNull(cancelCall)
        assertTrue(cancelResult.success)
        assertEquals(GoalModeEngine.GoalStatus.CANCELLED, cancelCall!!.status)

        // Reject when no active goal exists.
        val (noGoalCall, noGoalResult) = FinishGoalTool.evaluate(
            argsJson = """{"status":"cancelled","summary":"Stop"}""",
            activeGoal = null,
        )
        assertNull(noGoalCall)
        assertFalse(noGoalResult.success)
    }

    @Test
    fun agentTools_exposesFinishGoalOnlyForActivePrimaryGoal() {
        val normalNames = AgentTools.makeAgentTools(goalActive = false, isHelper = false).map { it.name }.toSet()
        assertFalse(FinishGoalTool.NAME in normalNames)

        val goalNames = AgentTools.makeAgentTools(goalActive = true, isHelper = false).map { it.name }.toSet()
        assertTrue(FinishGoalTool.NAME in goalNames)

        val helperNames = AgentTools.makeAgentTools(goalActive = true, isHelper = true).map { it.name }.toSet()
        assertFalse(FinishGoalTool.NAME in helperNames)
    }

    @Test
    fun systemPromptAndTutorialCatalog_coverGoalMode() {
        val active = GoalModeEngine.createGoal("Refactor cache layer", nowMs = 0L)
        val prompt = GoalModeEngine.buildSystemPromptFragment(active, nowMs = 65_000L)
        assertTrue(prompt.contains("<goal_mode>"))
        assertTrue(prompt.contains("Refactor cache layer"))
        assertTrue(prompt.contains("1m 05s"))
        assertTrue(prompt.contains("finish_goal"))

        assertEquals("goal_mode", FeatureTutorialCatalog.filter("/goal").first().id)
    }
}
