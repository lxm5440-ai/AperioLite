package com.xlm.aperiolite

import com.xlm.aperiolite.ui.CircleSearchLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 圈选搜索结果解析：链接可点开/复制的前提是条目结构化。 */
class CircleSearchTest {

    private val rss = """
        <rss><channel>
        <item><title>Google Play：畅玩 &amp; 游戏</title>
        <link>https://google.play/games/zh-CN/</link>
        <description>在 PC 上&lt;b&gt;畅玩&lt;/b&gt;游戏</description></item>
        <item><title>重复链接</title>
        <link>https://google.play/games/zh-CN/</link>
        <description>去重</description></item>
        <item><title><![CDATA[第二条]]></title>
        <link>https://example.com/a?x=1&amp;y=2</link></item>
        <item><title>坏协议</title>
        <link>javascript:alert(1)</link>
        <description>不该出现</description></item>
        <item><title></title>
        <link>http://example.org/</link>
        <description>标题空拿链接兜底 &#8212; 好</description></item>
        </channel></rss>
    """.trimIndent()

    @Test fun parseHitsKeepsOnlyWebLinksAndDedupes() {
        val hits = CircleSearchLogic.parseHits(rss)
        assertEquals(3, hits.size)
        assertEquals("Google Play：畅玩 & 游戏", hits[0].title)
        assertEquals("在 PC 上畅玩游戏", hits[0].desc)
        assertEquals("https://google.play/games/zh-CN/", hits[0].url)
        assertEquals("第二条", hits[1].title)
        assertEquals("https://example.com/a?x=1&y=2", hits[1].url)
        assertEquals("", hits[1].desc)
        assertEquals("http://example.org/", hits[2].title)
        assertTrue(hits[2].desc.contains("—"))
        assertTrue(hits.none { it.url.startsWith("javascript:") })
    }

    @Test fun plainTextCarriesTitleDescAndUrlForCopy() {
        val hits = CircleSearchLogic.parseHits(rss)
        val text = CircleSearchLogic.plainText("Play 商店", hits)
        assertTrue(text.startsWith("搜索「Play 商店」："))
        assertTrue(text.contains("https://google.play/games/zh-CN/"))
        assertTrue(text.contains("https://example.com/a?x=1&y=2"))
    }

    @Test fun emptyBodyGivesNoHits() {
        assertTrue(CircleSearchLogic.parseHits("").isEmpty())
        assertTrue(CircleSearchLogic.parseHits("<rss></rss>").isEmpty())
    }
}
