package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.mcp.McpTool

class VerifyPolicyTest {
    private fun tool(serverId: String = "ide", name: String) = McpTool(
        serverId = serverId,
        serverLabel = serverId,
        name = name,
        exposedName = name,
        description = name,
        inputSchema = JsonObject(emptyMap()),
    )

    @Test
    fun `detects verification and fix tools by real IDE names`() {
        assertTrue(VerifyPolicy.isVerificationTool(tool(name = "get_file_problems")))
        assertTrue(VerifyPolicy.isVerificationTool(tool(name = "lint_files")))
        assertTrue(VerifyPolicy.isVerificationTool(tool(name = "build_project")))
        assertTrue(VerifyPolicy.isVerificationTool(tool(name = "execute_terminal_command")))
        assertTrue(VerifyPolicy.isVerificationTool(tool(name = "execute_run_configuration")))

        assertTrue(VerifyPolicy.isFixTool(tool(name = "apply_patch")))
        assertTrue(VerifyPolicy.isFixTool(tool(name = "create_new_file")))
        assertTrue(VerifyPolicy.isFixTool(tool(name = "reformat_file")))
        assertFalse(VerifyPolicy.isFixTool(tool(name = "read_file")))
        assertFalse(VerifyPolicy.isFixTool(tool(serverId = "jira", name = "jira_create_issue")))
    }

    @Test
    fun `fix before verification does not count and after verification increments`() {
        val apply = tool(name = "apply_patch")
        val problems = tool(name = "get_file_problems")

        var state = VerifyPolicy.advance(VerifyRoundState(), listOf(apply))
        assertFalse(state.sawVerification)
        assertEquals(0, state.fixRounds)

        state = VerifyPolicy.advance(state, listOf(problems))
        assertTrue(state.sawVerification)
        assertEquals(0, state.fixRounds)

        state = VerifyPolicy.advance(state, listOf(apply))
        assertEquals(1, state.fixRounds)
        state = VerifyPolicy.advance(state, listOf(apply))
        assertEquals(2, state.fixRounds)
    }

    @Test
    fun `wouldExceed blocks the fix after the round limit only`() {
        val apply = tool(name = "apply_patch")
        val problems = tool(name = "get_file_problems")

        assertFalse(VerifyPolicy.wouldExceed(VerifyRoundState(), apply, 5))

        val verified = VerifyRoundState(sawVerification = true, fixRounds = 5)
        assertTrue(VerifyPolicy.wouldExceed(verified, apply, 5))
        assertFalse(VerifyPolicy.wouldExceed(verified, problems, 5))

        val four = VerifyRoundState(sawVerification = true, fixRounds = 4)
        assertFalse(VerifyPolicy.wouldExceed(four, apply, 5))
    }

    @Test
    fun `slash verify request is detected in user text`() {
        assertTrue(VerifyPolicy.userRequestedVerify("/verify"))
        assertTrue(VerifyPolicy.userRequestedVerify("почини тесты /verify пожалуйста"))
        assertTrue(VerifyPolicy.userRequestedVerify("(/verify)"))
        assertFalse(VerifyPolicy.userRequestedVerify("verify these changes"))
        assertFalse(VerifyPolicy.userRequestedVerify("/verification"))
    }

    @Test
    fun `prompt and limit messages mention real tool names and round count`() {
        val prompt = VerifyPolicy.prompt(5)
        assertTrue(prompt.contains("get_file_problems"))
        assertTrue(prompt.contains("build_project"))
        assertTrue(prompt.contains("execute_terminal_command"))
        assertTrue(prompt.contains("5 fix rounds"))

        assertTrue(VerifyPolicy.limitMessage(4).contains("4"))
        assertTrue(VerifyPolicy.limitNudge(4).contains("VERIFY-UNTIL-GREEN"))
    }
}
