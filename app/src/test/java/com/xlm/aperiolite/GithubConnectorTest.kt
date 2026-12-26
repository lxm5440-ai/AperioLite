package com.xlm.aperiolite

import com.xlm.aperiolite.tools.GithubConnector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class GithubConnectorTest {
    @Test fun savedGithubCredentialIsNotReportedAsVerifiedConnection() {
        assertEquals(
            com.xlm.aperiolite.core.ConnectorRegistry.Health.NEEDS_CONFIG,
            com.xlm.aperiolite.core.ConnectorRegistry.githubHealth(false)
        )
        assertEquals(
            com.xlm.aperiolite.core.ConnectorRegistry.Health.NEEDS_CHECK,
            com.xlm.aperiolite.core.ConnectorRegistry.githubHealth(true)
        )
        assertEquals(
            com.xlm.aperiolite.core.ConnectorRegistry.Health.CONNECTED,
            com.xlm.aperiolite.core.ConnectorRegistry.githubHealth(true, 1L)
        )
    }

    @Test fun parsesRepositoryFromOwnerRepoAndJson() {
        assertEquals("openai" to "whisper",
            GithubConnector.parseRepository("列出 openai/whisper 的问题"))
        assertEquals("lxm5440-ai" to "AperioLite",
            GithubConnector.parseRepository("""{"repository":"lxm5440-ai/AperioLite"}"""))
        assertEquals("octocat" to "hello-world",
            GithubConnector.parseRepository("""{"owner":"octocat","repo":"hello-world"}"""))
        assertEquals("octocat" to "hello-world",
            GithubConnector.parseRepository("https://github.com/octocat/hello-world/issues"))
    }

    @Test fun rejectsMalformedRepository() {
        assertNull(GithubConnector.parseRepository("没有仓库"))
        assertNull(GithubConnector.parseRepository("""{"owner":"../bad","repo":"repo"}"""))
    }

    @Test fun parsesIssuePayloadWithoutInventingMissingTitle() {
        val input = GithubConnector.parseIssueInput(
            """{"repository":"openai/whisper","title":"Bug report","body":"Steps"}""")
        assertNotNull(input)
        assertEquals("openai", input!!.owner)
        assertEquals("whisper", input.repo)
        assertEquals("Bug report", input.title)
        assertEquals("Steps", input.body)
        assertNull(GithubConnector.parseIssueInput(
            """{"repository":"openai/whisper","body":"No title"}"""))
    }

    @Test fun parsesHumanIssuePayload() {
        val input = GithubConnector.parseIssueInput(
            "仓库：openai/whisper\n标题：转写异常\n内容：复现步骤")
        assertNotNull(input)
        assertEquals("转写异常", input!!.title)
        assertEquals("复现步骤", input.body)
    }
}
