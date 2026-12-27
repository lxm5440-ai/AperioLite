package com.xlm.aperiolite

import com.xlm.aperiolite.tools.PlatformReach
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformReachTest {
    @Test fun intentAndKeyword() {
        assertEquals("bilibili", PlatformReach.intentOf("B站搜原神攻略"))
        assertEquals("原神攻略", PlatformReach.keywordOf("B站搜原神攻略", "bilibili"))
        assertEquals("xiaohongshu", PlatformReach.intentOf("小红书上看看露营装备"))
        assertEquals("露营装备 site:xiaohongshu.com",
            PlatformReach.siteQuery("小红书上看看露营装备"))
        assertEquals("github", PlatformReach.intentOf("github 搜 agent"))
        assertNull(PlatformReach.intentOf("今天新闻"))
        assertNull(PlatformReach.siteQuery("今天新闻"))
    }

    @Test fun platformAndIds() {
        assertEquals("bilibili",
            PlatformReach.platformOf("https://www.bilibili.com/video/BV1xx411c7mD"))
        assertEquals("BV1xx411c7mD",
            PlatformReach.bilibiliId("https://www.bilibili.com/video/BV1xx411c7mD?p=2"))
        assertEquals("dQw4w9WgXcQ",
            PlatformReach.youtubeId("https://youtu.be/dQw4w9WgXcQ?t=3"))
        assertEquals("dQw4w9WgXcQ", PlatformReach.youtubeId(
            "https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals(listOf("lxm5440-ai", "AperioLite"),
            PlatformReach.githubPath("https://github.com/lxm5440-ai/AperioLite"))
        assertTrue(PlatformReach.looksFeedUrl("https://example.com/feed"))
        assertTrue(PlatformReach.looksFeedUrl("https://example.com/rss.xml"))
        // 不把恶意拼接域名误认成官方平台。
        assertNull(PlatformReach.platformOf(
            "https://notbilibili.com/video/BV1xx411c7mD"))
        assertNull(PlatformReach.platformOf(
            "https://youtube.com.attacker.example/watch?v=dQw4w9WgXcQ"))
    }

    @Test fun inlineHtmlCleanupKeepsWordsTogether() {
        assertEquals("原神攻略", PlatformReach.clean("<em>原神</em>攻略"))
        assertEquals("甲 乙", PlatformReach.clean("甲<br>乙"))
        assertEquals("A&B", PlatformReach.clean("A&amp;B"))
    }

    @Test fun bilibiliParsers() {
        val search = """{"code":0,"data":{"result":[{"title":"<em>原神</em>攻略",
            "author":"up主","play":123456,"duration":"10:24","bvid":"BV1xx411c7mD",
            "description":"新手入门","pubdate":1735689600}]}}"""
        val out = PlatformReach.parseBilibiliSearch(search, "原神")!!
        assertTrue(out.contains("原神攻略"))
        assertTrue(out.contains("播放 12.3万"))
        assertTrue(out.contains("https://www.bilibili.com/video/BV1xx411c7mD"))
        val view = """{"code":0,"data":{"title":"标题","desc":"简介内容",
            "duration":754,"pubdate":1735689600,"bvid":"BV1xx411c7mD",
            "owner":{"name":"up主"},"stat":{"view":10000,"like":500}}}"""
        val v = PlatformReach.parseBilibiliView(view)!!
        assertTrue(v.contains("时长 12:34"))
        assertTrue(v.contains("简介：简介内容"))
        assertNull(PlatformReach.parseBilibiliSearch("""{"code":-400}""", "x"))
    }

    @Test fun youtubeParsers() {
        val search = """[{"type":"video","title":"教程","author":"频道",
            "viewCount":20000,"lengthSeconds":61,"videoId":"dQw4w9WgXcQ",
            "publishedText":"2 days ago","description":"说明"},
            {"type":"channel","title":"频道页"}]"""
        val out = PlatformReach.parseYoutubeSearch(search, "教程")!!
        assertTrue(out.contains("[1] 教程"))
        assertTrue(out.contains("播放 2.0万"))
        val video = """{"title":"标题","author":"作者","lengthSeconds":3600,
            "viewCount":100000000,"description":"长简介"}"""
        val v = PlatformReach.parseYoutubeVideo(video, "dQw4w9WgXcQ")!!
        assertTrue(v.contains("时长 1:00:00"))
        assertTrue(v.contains("播放 1.0亿"))
    }

    @Test fun redditParsers() {
        val search = """{"data":{"children":[{"data":{"title":"帖子题",
            "subreddit_name_prefixed":"r/android","score":42,
            "num_comments":7,"selftext":"正文","permalink":"/r/android/comments/abc/x/"}}]}}"""
        val out = PlatformReach.parseRedditSearch(search, "android")!!
        assertTrue(out.contains("r/android"))
        val post = """[{"data":{"children":[{"data":{"title":"题","selftext":"正文内容",
            "author":"a","score":10,"subreddit_name_prefixed":"r/x",
            "permalink":"/r/x/comments/1/t/"}}]}},
            {"data":{"children":[{"data":{"author":"b","body":"好评论"}},
            {"data":{"author":"c","body":"[deleted]"}}]}}]"""
        val p = PlatformReach.parseRedditPost(post)!!
        assertTrue(p.contains("正文内容"))
        assertTrue(p.contains("好评论"))
        assertTrue(!p.contains("[deleted]"))
    }

    @Test fun githubParsers() {
        val search = """{"items":[{"full_name":"a/b","description":"好项目",
            "stargazers_count":125796,"language":"Python",
            "updated_at":"2026-12-27T00:00:00Z","html_url":"https://github.com/a/b"}]}"""
        val out = PlatformReach.parseGithubSearch(search, "agent")!!
        assertTrue(out.contains("a/b"))
        assertTrue(out.contains("★ 12.6万"))
        val repo = """{"full_name":"a/b","description":"简介",
            "stargazers_count":100,"language":"Kotlin",
            "license":{"spdx_id":"MIT"},"pushed_at":"2026-12-27T00:00:00Z",
            "html_url":"https://github.com/a/b"}"""
        assertTrue(PlatformReach.parseGithubRepo(repo)!!.contains("MIT"))
        val issue = """{"number":7,"title":"问题","state":"open",
            "user":{"login":"xlm"},"comments":2,"body":"详情",
            "html_url":"https://github.com/a/b/issues/7"}"""
        assertTrue(PlatformReach.parseGithubIssue(issue)!!.contains("Issue #7"))
    }

    @Test fun feedParser() {
        val rss = """<?xml version="1.0"?><rss version="2.0"><channel>
            <title>示例源</title>
            <item><title>第一篇</title><link>https://example.com/1</link>
            <description><![CDATA[摘要内容]]></description>
            <pubDate>Sat, 27 Dec 2026 10:00:00 GMT</pubDate></item>
            </channel></rss>"""
        val out = PlatformReach.parseFeed(rss)!!
        assertTrue(out.contains("示例源"))
        assertTrue(out.contains("第一篇"))
        assertTrue(out.contains("https://example.com/1"))
        assertNull(PlatformReach.parseFeed("<html>不是订阅源</html>"))
    }

    @Test fun searchFallsBackForNoApiPlatform() {
        var called = false
        val out = PlatformReach.search("小红书搜露营") { called = true; 200 to "{}" }
        assertNull(out)
        assertTrue(!called)
    }
}
