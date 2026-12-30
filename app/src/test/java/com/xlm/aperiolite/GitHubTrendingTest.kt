package com.xlm.aperiolite

import com.xlm.aperiolite.tools.GitHubTrending
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubTrendingTest {
    @Test fun parsesTrendingCardsIntoConciseRepoRecords() {
        val html = """
            <article class="Box-row">
              <h2><a href="/owner/project"><span>owner</span> / project</a></h2>
              <p class="col-9 color-fg-muted my-1 pr-4">An AI assistant for research.</p>
              <span itemprop="programmingLanguage">Kotlin</span>
              <a href="/owner/project/stargazers" class="Link--muted">12,345</a>
              <span>Built by contributors</span><span>678 stars today</span>
            </article>
        """.trimIndent()
        val parsed = GitHubTrending.parse(html)
        assertEquals(1, parsed.size)
        assertEquals("owner / project", parsed[0].name)
        assertEquals("An AI assistant for research.", parsed[0].description)
        assertEquals("Kotlin", parsed[0].language)
        assertEquals("12,345", parsed[0].totalStars)
        assertEquals("678", parsed[0].todayStars)
        assertEquals("https://github.com/owner/project", parsed[0].url)
        assertTrue(GitHubTrending.render(parsed, "今日").contains("owner / project"))
    }

    @Test fun changeBatchInheritsUnspecifiedPeriodAndLanguage() {
        val inherited = GitHubTrending.resolveFilter(
            range = "", language = "go",
            previousRange = "weekly", previousLanguage = "typescript",
            excludePreviouslyShown = true)
        assertEquals("weekly", inherited.range)
        assertEquals("go", inherited.language)

        val bothInherited = GitHubTrending.resolveFilter(
            range = "", language = "",
            previousRange = "monthly", previousLanguage = "python",
            excludePreviouslyShown = true)
        assertEquals("monthly", bothInherited.range)
        assertEquals("python", bothInherited.language)

        val freshQuery = GitHubTrending.resolveFilter(
            range = "", language = "",
            previousRange = "weekly", previousLanguage = "python",
            excludePreviouslyShown = false)
        assertEquals("daily", freshQuery.range)
        assertEquals("", freshQuery.language)
    }

    @Test fun filtersPreviouslyShownRepositoriesWithoutChangingOrder() {
        val html = """
            <article class="Box-row"><h2><a href="/owner/one">owner / one</a></h2></article>
            <article class="Box-row"><h2><a href="/owner/two">owner / two</a></h2></article>
            <article class="Box-row"><h2><a href="/owner/three">owner / three</a></h2></article>
        """.trimIndent()
        val repos = GitHubTrending.parse(html)
        val remaining = GitHubTrending.filterUnseen(
            repos, setOf("https://github.com/owner/two"))
        assertEquals(listOf("owner / one", "owner / three"),
            remaining.map { it.name })
    }

    @Test fun rejectsMalformedCardsAndInvalidLimits() {
        assertTrue(GitHubTrending.parse("<html>no cards</html>").isEmpty())
        assertTrue(GitHubTrending.parse("<article class=\"Box-row\">bad</article>").isEmpty())
        assertTrue(GitHubTrending.parse("<article class=\"Box-row\">bad</article>", 0).isEmpty())
    }
    @Test fun parsesFallbackJsonFeedAndKeepsRepositoryLinks() {
        val json = """{"version":"https://jsonfeed.org/version/1.1","title":"GitHub Trending","items":[{"title":"owner/project","url":"https://github.com/owner/project","content_text":"A useful developer tool. 123 stars today"}]}"""
        val parsed = GitHubTrending.parseFallbackFeed(json)
        assertEquals(1, parsed.size)
        assertEquals("owner/project", parsed[0].name)
        assertEquals("https://github.com/owner/project", parsed[0].url)
        assertEquals("123", parsed[0].todayStars)
        assertTrue(GitHubTrending.render(parsed, "今日", sourceLabel = "备用网页源").contains("备用网页源"))
    }

    @Test fun rejectsInvalidFallbackFeed() {
        assertTrue(GitHubTrending.parseFallbackFeed("not-json").isEmpty())
        assertTrue(GitHubTrending.parseFallbackFeed("""{"items":[]}""").isEmpty())
    }

}
