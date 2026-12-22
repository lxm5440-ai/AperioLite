package com.xlm.aperiolite

import com.xlm.aperiolite.browser.BrowserHistory
import com.xlm.aperiolite.browser.BrowserStateCodec
import com.xlm.aperiolite.browser.TabManager
import com.xlm.aperiolite.browser.tabDisplayTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 浏览器多标签+历史纯逻辑：活 WebView 上限回收、关当前标签
 * 落点、历史限条/连续去重、JSON 往返。假时钟保证「最久未用」
 * 可确定复现，不靠真实时间。
 */
class BrowserTabsTest {

    private var clock = 1_000L
    private fun manager(maxLive: Int = TabManager.MAX_LIVE_VIEWS) =
        TabManager(maxLive) { clock }

    // ---------- 标签基本操作 ----------

    @Test fun newTabBecomesCurrentAndSwitchWorks() {
        val m = manager()
        val a = m.newTab("https://a.example/").tab
        clock += 10
        val b = m.newTab("https://b.example/").tab
        assertEquals(b.id, m.currentId)
        assertEquals(2, m.tabs().size)
        clock += 10
        val back = m.switchTo(a.id)!!
        assertEquals(a.id, m.currentId)
        assertFalse(back.needsReload)
        assertTrue(back.recycledIds.isEmpty())
        assertNull(m.switchTo(999L))
        assertNull(m.closeTab(999L))
    }

    @Test fun updateTitleAndUrlKeepOldTitleOnBlank() {
        val m = manager()
        val a = m.newTab("https://a.example/").tab
        m.updatePage(a.id, "甲站", "https://a.example/page")
        assertEquals("甲站", m.tab(a.id)!!.title)
        assertEquals("https://a.example/page", m.tab(a.id)!!.url)
        // 加载中途报空标题不能把已有标题冲掉
        m.updateTitle(a.id, "  ")
        m.updateUrl(a.id, "")
        assertEquals("甲站", m.tab(a.id)!!.title)
        assertEquals("https://a.example/page", m.tab(a.id)!!.url)
    }

    @Test fun displayTitleFallsBackToHostAndTruncates() {
        val m = manager()
        val a = m.newTab("https://news.example.com:8080/x?y=1").tab
        assertEquals("news.example.com", a.displayTitle)
        val blank = m.newTab().tab
        assertEquals("新标签页", blank.displayTitle)
        m.updateTitle(a.id, "这是一个特别特别长的网页标题啊")
        assertEquals("这是一个特别特别长…",
            tabDisplayTitle(m.tab(a.id)!!, maxChars = 10))
        assertEquals("这…", tabDisplayTitle(m.tab(a.id)!!, maxChars = 2))
    }

    // ---------- 活 WebView 上限回收 ----------

    @Test fun liveCapRecyclesLeastRecentlyUsed() {
        val m = manager(maxLive = 3)
        val ids = mutableListOf<Long>()
        repeat(3) {
            ids.add(m.newTab("https://s$it.example/").tab.id)
            clock += 10
        }
        assertEquals(3, m.liveCount())
        // 回去用一下最旧的，它就不再是最久未用
        m.switchTo(ids[0]); clock += 10
        m.switchTo(ids[2]); clock += 10
        val outcome = m.newTab("https://new.example/")
        // 超限回收 ids[1]（最久未用），当前与刚用过的不动
        assertEquals(listOf(ids[1]), outcome.recycledIds)
        assertEquals(3, m.liveCount())
        val recycled = m.tab(ids[1])!!
        assertFalse(recycled.hasLiveView)
        assertTrue(recycled.needsReload)
        assertTrue(m.tab(ids[0])!!.hasLiveView)
        assertTrue(m.currentTab()!!.hasLiveView)
    }

    @Test fun defaultCapIsFiveAndCurrentNeverRecycled() {
        assertEquals(5, TabManager.MAX_LIVE_VIEWS)
        val m = manager()
        repeat(8) {
            m.newTab("https://s$it.example/")
            clock += 10
            assertTrue(m.liveCount() <= 5)
            assertTrue(m.currentTab()!!.hasLiveView)
        }
        assertEquals(8, m.tabs().size)
        assertEquals(5, m.liveCount())
        assertEquals(3, m.tabs().count { it.needsReload })
    }

    @Test fun switchingToRecycledTabReportsNeedsReload() {
        val m = manager(maxLive = 2)
        val a = m.newTab("https://a.example/").tab; clock += 10
        m.newTab("https://b.example/"); clock += 10
        val c = m.newTab("https://c.example/").tab; clock += 10
        assertTrue(m.tab(a.id)!!.needsReload)
        val outcome = m.switchTo(a.id)!!
        assertTrue(outcome.needsReload)
        assertEquals("https://a.example/", outcome.tab.url)
        // 切回来占回活名额，腾位置回收了最久未用的 b
        assertEquals(2, m.liveCount())
        assertEquals(1, outcome.recycledIds.size)
        assertTrue(m.tab(c.id)!!.hasLiveView)
        assertFalse(m.tab(a.id)!!.needsReload)
    }

    @Test fun backgroundTabDoesNotTakeLiveSlot() {
        val m = manager(maxLive = 1)
        val a = m.newTab("https://a.example/").tab; clock += 10
        val bg = m.newTab("https://bg.example/", activate = false)
        assertEquals(a.id, m.currentId)
        assertEquals(1, m.liveCount())
        assertTrue(bg.recycledIds.isEmpty())
        assertTrue(bg.tab.needsReload)
        val outcome = m.switchTo(bg.tab.id)!!
        assertTrue(outcome.needsReload)
        assertEquals(listOf(a.id), outcome.recycledIds)
    }

    // ---------- 关当前标签落点 ----------

    @Test fun closeCurrentFallsToRightNeighbor() {
        val m = manager()
        val a = m.newTab("https://a.example/").tab; clock += 10
        val b = m.newTab("https://b.example/").tab; clock += 10
        val c = m.newTab("https://c.example/").tab
        m.switchTo(b.id)
        val outcome = m.closeTab(b.id)!!
        assertEquals(c.id, outcome.newCurrentId)
        assertEquals(c.id, m.currentId)
        assertEquals(listOf(a.id, c.id), m.tabs().map { it.id })
    }

    @Test fun closeCurrentAtEndFallsToLeftNeighbor() {
        val m = manager()
        val a = m.newTab("https://a.example/").tab; clock += 10
        val b = m.newTab("https://b.example/").tab
        val outcome = m.closeTab(b.id)!!
        assertEquals(a.id, outcome.newCurrentId)
        assertEquals(a.id, m.currentId)
    }

    @Test fun closeOnlyTabLeavesNoCurrent() {
        val m = manager()
        val a = m.newTab("https://a.example/").tab
        val outcome = m.closeTab(a.id)!!
        assertNull(outcome.newCurrentId)
        assertNull(m.currentId)
        assertTrue(m.tabs().isEmpty())
        // 关完还能继续开新标签，id 不复用
        val b = m.newTab("https://b.example/").tab
        assertTrue(b.id > a.id)
        assertEquals(b.id, m.currentId)
    }

    @Test fun closeNonCurrentKeepsCurrent() {
        val m = manager()
        val a = m.newTab("https://a.example/").tab; clock += 10
        val b = m.newTab("https://b.example/").tab
        val outcome = m.closeTab(a.id)!!
        assertEquals(b.id, outcome.newCurrentId)
        assertEquals(b.id, m.currentId)
    }

    // ---------- 历史：限条/去重/搜索/清除 ----------

    @Test fun historyDedupesConsecutiveSameUrlOnly() {
        val h = BrowserHistory { clock }
        assertTrue(h.record("https://a.example/", "甲", at = 100))
        // 连续同址：合并成一条，时间/标题刷新
        assertTrue(h.record("https://a.example/", "甲站", at = 200))
        assertEquals(1, h.size)
        assertEquals("甲站", h.entries()[0].title)
        assertEquals(200L, h.entries()[0].visitedAt)
        // 空标题合并时保留旧标题
        h.record("https://a.example/", "", at = 300)
        assertEquals("甲站", h.entries()[0].title)
        // 非连续重复是真实回访，各记一条，最新在前
        h.record("https://b.example/", "乙", at = 400)
        h.record("https://a.example/", "甲站", at = 500)
        assertEquals(3, h.size)
        assertEquals("https://a.example/", h.entries()[0].url)
        assertEquals("https://b.example/", h.entries()[1].url)
    }

    @Test fun historyCapsAtLimitDroppingOldest() {
        assertEquals(200, BrowserHistory.MAX_ENTRIES)
        val h = BrowserHistory(maxEntries = 3) { clock }
        for (i in 1..5) h.record("https://s$i.example/", "站$i",
            at = i * 100L)
        assertEquals(3, h.size)
        assertEquals("https://s5.example/", h.entries()[0].url)
        assertEquals("https://s3.example/", h.entries()[2].url)
    }

    @Test fun historyRejectsNonWebUrls() {
        val h = BrowserHistory { clock }
        assertFalse(h.record("javascript:alert(1)"))
        assertFalse(h.record("file:///sdcard/x.html"))
        assertFalse(h.record("data:text/html,hi"))
        assertFalse(h.record("about:blank"))
        assertFalse(h.record("  "))
        assertTrue(h.record("http://a.example/"))
        assertTrue(h.record("https://b.example/"))
        assertEquals(2, h.size)
    }

    @Test fun historySearchAndClearAndRemove() {
        val h = BrowserHistory { clock }
        h.record("https://news.example.com/", "新闻首页", at = 100)
        h.record("https://example.com/docs", "文档", at = 200)
        h.record("https://other.example/", "新闻二", at = 300)
        assertEquals(3, h.search("").size)
        assertEquals(2, h.search("新闻").size)
        assertEquals(1, h.search("DOCS").size)
        assertEquals(0, h.search("不存在").size)
        assertTrue(h.remove("https://example.com/docs", 200))
        assertEquals(2, h.size)
        assertFalse(h.remove("https://example.com/docs", 200))
        h.clear()
        assertEquals(0, h.size)
        assertTrue(h.entries().isEmpty())
    }

    // ---------- JSON 往返 ----------

    @Test fun tabsJsonRoundTripRestoresAsNeedsReload() {
        val m = manager()
        val a = m.newTab("https://a.example/", "甲站").tab; clock += 10
        val b = m.newTab("https://b.example/", "乙站").tab
        m.switchTo(a.id)
        val restored = TabManager.fromJson(m.toJson()) { clock }
        assertEquals(2, restored.tabs().size)
        assertEquals(a.id, restored.currentId)
        assertEquals("甲站", restored.tab(a.id)!!.title)
        assertEquals("https://b.example/", restored.tab(b.id)!!.url)
        // 进程重启后 WebView 没了：全部待重载、无活视图
        assertEquals(0, restored.liveCount())
        assertTrue(restored.tabs().all { it.needsReload })
        // 新标签 id 不与恢复的撞号
        val c = restored.newTab("https://c.example/").tab
        assertTrue(c.id > b.id)
    }

    @Test fun historyJsonRoundTrip() {
        val h = BrowserHistory { clock }
        h.record("https://a.example/", "甲 \"引号\" 站", at = 100)
        h.record("https://b.example/", "乙站", at = 200)
        val restored = BrowserHistory.fromJson(h.toJson()) { clock }
        assertEquals(h.entries(), restored.entries())
    }

    @Test fun codecRoundTripAndCorruptDataFallsBackEmpty() {
        val m = manager()
        m.newTab("https://a.example/", "甲站")
        val h = BrowserHistory { clock }
        h.record("https://a.example/", "甲站", at = 100)
        val (tabs2, history2) =
            BrowserStateCodec.decode(BrowserStateCodec.encode(m, h))
        assertEquals(1, tabs2.tabs().size)
        assertEquals("甲站", tabs2.currentTab()!!.title)
        assertEquals(1, history2.size)

        // 坏数据/空数据不抛异常，退回空状态让浏览器能打开
        val (emptyTabs, emptyHistory) =
            BrowserStateCodec.decode("这不是JSON{{{")
        assertTrue(emptyTabs.tabs().isEmpty())
        assertEquals(0, emptyHistory.size)
        assertTrue(TabManager.fromJson(null).tabs().isEmpty())
        assertTrue(TabManager.fromJson("").tabs().isEmpty())
        assertEquals(0, BrowserHistory.fromJson("{坏").size)
        // 存档里混入非 http 历史条目时丢弃那条，其余保留
        val mixed = BrowserHistory.fromJson(
            """{"entries":[{"url":"javascript:x","title":"坏","visitedAt":2},""" +
                """{"url":"https://ok.example/","title":"好","visitedAt":1}]}""")
        assertEquals(1, mixed.size)
        assertEquals("https://ok.example/", mixed.entries()[0].url)
    }

    @Test fun restoredCurrentFallsBackWhenMissing() {
        val json = """{"tabs":[{"id":7,"title":"甲","url":"https://a.example/",""" +
            """"createdAt":1,"lastUsedAt":1}],"currentId":99,"nextId":8}"""
        val restored = TabManager.fromJson(json) { clock }
        assertEquals(7L, restored.currentId)
        assertEquals(8L, restored.newTab().tab.id)
    }
}
