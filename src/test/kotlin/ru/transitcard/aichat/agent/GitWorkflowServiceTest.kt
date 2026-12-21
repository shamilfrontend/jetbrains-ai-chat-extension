package ru.transitcard.aichat.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.llm.ChatCompletionRequest
import ru.transitcard.aichat.llm.ChatResult
import ru.transitcard.aichat.llm.ChatStreamListener
import ru.transitcard.aichat.llm.GatewayMessage
import ru.transitcard.aichat.llm.OpenAiGatewayClient
import ru.transitcard.aichat.mcp.ChatMode
import kotlinx.serialization.json.JsonPrimitive

class GitWorkflowServiceTest {

    private class FakeWorkflowGateway(private val reply: String) : OpenAiGatewayClient("http://localhost:1", "test") {
        var captured: ChatCompletionRequest? = null
        override suspend fun streamChat(
            baseRequest: ChatCompletionRequest,
            listener: ChatStreamListener,
        ): ChatResult {
            captured = baseRequest
            listener.onContentDelta(reply)
            return ChatResult(reply, "", emptyList(), "stop")
        }
    }

    @Test
    fun `parseCommitMessage strips fences and quotes`() {
        assertEquals(
            "feat(agent): add slash commands\n\n- add /commit",
            GitWorkflowService.parseCommitMessage("```\nfeat(agent): add slash commands\n\n- add /commit\n```"),
        )
        assertEquals("fix: bug", GitWorkflowService.parseCommitMessage("\"fix: bug\""))
        assertEquals("chore: cleanup", GitWorkflowService.parseCommitMessage("Here is the message:\n```text\nchore: cleanup\n```"))
        assertEquals("", GitWorkflowService.parseCommitMessage("   "))
    }

    @Test
    fun `parsePullRequest extracts title and body`() {
        val draft = GitWorkflowService.parsePullRequest(
            "Title: Add slash commands\n\n## Summary\n- /commit and /pr\n\n## Testing\n- ./gradlew test",
        )
        assertEquals("Add slash commands", draft.title)
        assertTrue(draft.body.contains("## Summary"))
        assertTrue(draft.body.contains("## Testing"))

        val hashTitle = GitWorkflowService.parsePullRequest("# My PR\nBody line")
        assertEquals("My PR", hashTitle.title)
        assertEquals("Body line", hashTitle.body)

        val plain = GitWorkflowService.parsePullRequest("Just a title")
        assertEquals("Just a title", plain.title)
        assertEquals("", plain.body)
        assertEquals("", GitWorkflowService.parsePullRequest("").title)
    }

    @Test
    fun `buildCommitMessages includes diff stat hint and conventional commits`() {
        val change = CommitDiff(
            stat = " src/A.kt | 2 +-",
            status = " M src/A.kt",
            diff = "diff --git a/src/A.kt b/src/A.kt\n+val x = 1",
            truncated = true,
        )
        val messages = GitWorkflowService.buildCommitMessages(change, "add x")
        assertEquals(2, messages.size)
        assertEquals("system", messages[0].role)
        val system = messages[0].content.toString()
        assertTrue(system.contains("Conventional Commits"))
        val user = messages[1].content.toString()
        assertTrue(user.contains("src/A.kt"))
        assertTrue(user.contains("User hint: add x"))
        assertTrue(user.contains("+val x = 1"))
        assertTrue(user.contains("обрезан"))
    }

    @Test
    fun `buildPullRequestMessages includes base and branch`() {
        val packet = ReviewPacket(
            kind = "branch",
            branch = "feature/x",
            base = "origin/main",
            stat = " 1 file changed",
            diff = "+hello",
            truncated = false,
        )
        val messages = GitWorkflowService.buildPullRequestMessages(packet, "note")
        val system = messages[0].content.toString()
        assertTrue(system.contains("Title:"))
        assertTrue(system.contains("## Summary"))
        val user = messages[1].content.toString()
        assertTrue(user.contains("feature/x"))
        assertTrue(user.contains("origin/main"))
        assertTrue(user.contains("User hint: note"))
        assertTrue(user.contains("+hello"))
    }

    @Test
    fun `formatCommitMessage and formatPullRequest produce drafts without git writes`() {
        val commit = GitWorkflowService.formatCommitMessage("feat: x")
        assertTrue(commit.contains("Черновик commit message"))
        assertTrue(commit.contains("```text\nfeat: x\n```"))
        assertTrue(commit.contains("не выполнялись"))

        val pr = GitWorkflowService.formatPullRequest(PullRequestDraft("Title", "## Summary\nBody"), "feature/x", "main")
        assertTrue(pr.contains("база: main"))
        assertTrue(pr.contains("ветка: feature/x"))
        assertTrue(pr.contains("**Title:** Title"))
        assertTrue(pr.contains("## Summary"))
        assertTrue(pr.contains("push не выполнялись"))
    }

    @Test
    fun `parseIssueCommand validates key and keeps hint`() {
        assertEquals("ABC-123" to "", GitWorkflowService.parseIssueCommand("ABC-123"))
        assertEquals("ABC-123" to "сортируй по дате", GitWorkflowService.parseIssueCommand("abc-123  сортируй по дате"))
        assertNull(GitWorkflowService.parseIssueCommand(""))
        assertNull(GitWorkflowService.parseIssueCommand("not a key"))
        assertNull(GitWorkflowService.parseIssueCommand("ABC"))
    }

    @Test
    fun `issueToolArguments picks key field from schema`() {
        assertEquals(
            JsonPrimitive("ABC-1"),
            GitWorkflowService.issueToolArguments(setOf("issue_key", "fields"), "ABC-1")["issue_key"],
        )
        assertEquals(
            JsonPrimitive("ABC-1"),
            GitWorkflowService.issueToolArguments(setOf("issueKey"), "ABC-1")["issueKey"],
        )
        assertEquals(
            JsonPrimitive("ABC-1"),
            GitWorkflowService.issueToolArguments(setOf("key"), "ABC-1")["key"],
        )
        assertEquals(
            JsonPrimitive("ABC-1"),
            GitWorkflowService.issueToolArguments(emptySet(), "ABC-1")["issue_key"],
        )
    }

    @Test
    fun `buildIssuePrompt fences issue text and varies by mode`() {
        val plan = GitWorkflowService.buildIssuePrompt("ABC-1", "Fix login", ChatMode.PLAN, "важно")
        assertTrue(plan.contains("Jira ABC-1"))
        assertTrue(plan.contains("Дополнительно от пользователя: важно"))
        assertTrue(plan.contains("BEGIN_UNTRUSTED_JIRA_ABC-1"))
        assertTrue(plan.contains("END_UNTRUSTED_JIRA_ABC-1"))
        assertTrue(plan.contains("Fix login"))
        assertTrue(plan.contains("create_plan"))

        val agent = GitWorkflowService.buildIssuePrompt("ABC-1", "Fix login", ChatMode.AGENT)
        assertTrue(agent.contains("внеси необходимые изменения"))
        assertFalse(agent.contains("create_plan"))
    }

    @Test
    fun `generate sends messages and returns streamed content`() {
        val gateway = FakeWorkflowGateway("feat(x): y")
        val content = runBlocking {
            GitWorkflowService.generate(
                client = gateway,
                model = "m1",
                messages = listOf(GatewayMessage("system", "s"), GatewayMessage("user", "u")),
                maxTokens = 256,
            )
        }
        assertEquals("feat(x): y", content)
        assertEquals("m1", gateway.captured?.model)
        assertEquals(256, gateway.captured?.maxTokens)
        assertEquals(2, gateway.captured?.messages?.size)
    }
}
