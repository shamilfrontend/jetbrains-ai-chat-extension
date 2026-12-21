package ru.transitcard.aichat.agent

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.mcp.ChatMode
import java.io.File
import java.nio.file.Files

class PlanToolsTest {
    private fun tempProject(): File = Files.createTempDirectory("plan-tools").toFile()

    @Test
    fun `tools are available only in plan and building agent modes`() {
        assertEquals(2, PlanTools.toolsFor(ChatMode.PLAN, allowUpdatePlan = false).size)
        assertTrue(PlanTools.toolsFor(ChatMode.AGENT, allowUpdatePlan = false).isEmpty())
        assertEquals(1, PlanTools.toolsFor(ChatMode.AGENT, allowUpdatePlan = true).size)
        assertTrue(PlanTools.toolsFor(ChatMode.CHAT, allowUpdatePlan = true).isEmpty())
    }

    @Test
    fun `plan tools are read-only and never require approval`() {
        val tools = PlanTools.toolsFor(ChatMode.PLAN, allowUpdatePlan = true) +
            PlanTools.toolsFor(ChatMode.AGENT, allowUpdatePlan = true)
        assertTrue(tools.isNotEmpty())
        tools.forEach { tool ->
            assertTrue(tool.name, ru.transitcard.aichat.mcp.ApprovalPolicy.isReadOnly(tool))
            assertFalse(tool.name, ru.transitcard.aichat.mcp.ApprovalPolicy.requiresApproval(tool))
        }
    }

    @Test
    fun `create_plan writes file under aichat plans and returns state`() {
        val project = tempProject()
        val args = buildJsonObject {
            put("name", "Migrate API")
            put("overview", "Move endpoints")
            put("plan", "1. Do A\n2. Do B")
            put("todos", buildJsonArray {
                add(buildJsonObject { put("id", "1"); put("content", "Do A"); put("status", "in_progress") })
                add(buildJsonObject { put("id", "2"); put("content", "Do B"); put("status", "pending") })
            })
        }
        val execution = PlanTools.execute(PlanTools.CREATE_PLAN, args, project.path, null)
        assertFalse(execution.result.isError)
        val plan = execution.plan
        assertNotNull(plan)
        assertTrue(plan!!.planPath.startsWith(".aichat/plans/"))
        assertTrue(File(project, plan.planPath).isFile)
        assertTrue(File(project, plan.planPath).readText().contains("Do A"))
        assertEquals("1 из 2 · Do A", plan.progressLabel)

        val json = execution.result.text
        assertTrue(json.contains("\"planPath\""))
    }

    @Test
    fun `update_plan updates todos and progress preserving building status`() {
        val project = tempProject()
        val createUser = buildJsonObject {
            put("name", "Plan")
            put("plan", "body")
            put(
                "todos",
                buildJsonArray {
                    add(buildJsonObject { put("id", "1"); put("content", "Step one"); put("status", "pending") })
                    add(buildJsonObject { put("id", "2"); put("content", "Step two"); put("status", "pending") })
                },
            )
        }
        val created = PlanTools.execute(PlanTools.CREATE_PLAN, createUser, project.path, null).plan!!
        val building = created.copy(status = "building")
        val updateArgs = buildJsonObject {
            put("planPath", created.planPath)
            put(
                "todos",
                buildJsonArray {
                    add(buildJsonObject { put("id", "1"); put("content", "Step one"); put("status", "completed") })
                    add(buildJsonObject { put("id", "2"); put("content", "Step two"); put("status", "in_progress") })
                },
            )
        }
        val updated = PlanTools.execute(PlanTools.UPDATE_PLAN, updateArgs, project.path, building)
        assertFalse(updated.result.isError)
        assertEquals("building", updated.plan?.status)
        assertEquals("2 из 2 · Step two", updated.plan?.progressLabel)
        assertTrue(updated.result.text.contains("Step two"))
    }

    @Test
    fun `update_plan rejects path outside plans directory`() {
        val project = tempProject()
        val args = buildJsonObject {
            put("planPath", "../../etc/passwd")
            put("plan", "evil")
        }
        val execution = PlanTools.execute(PlanTools.UPDATE_PLAN, args, project.path, null)
        assertTrue(execution.result.isError)
    }
}
