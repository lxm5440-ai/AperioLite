package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.MsgVariant
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.WorkPage
import com.xlm.aperiolite.data.cleanMsgs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * 性能攒批 C（2026-12-24）：saveHistory/saveWorkPages 改
 * cache 同步更新 + 后台串行合并落盘后，行为不许变：
 * save 后立刻 load/切页读到新值、连存最终一份真落盘、
 * cleanMsgs 快路径与原清洗结果逐字段一致。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PerfStoreMirrorTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        // 等上一测的异步页写排空再清，免得旧写落到清后复活
        Thread.sleep(800)
        Store.invalidateProfileCache()
        ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(ctx.filesDir, "chat_pages").deleteRecursively()
        Store.invalidateProfileCache()
    }

    @Test fun cleanMsgsFastPathIdentityAndEquivalence() {
        val clean = listOf(
            Msg("user", "你好", at = 1L),
            Msg("assistant", "在的", at = 2L, trace = "过程"))
        // 整表已干净：原样返回同一实例，调用方靠 === 判没变
        assertSame(clean, cleanMsgs(clean))

        // 脏数据仍走完整清洗，结果与旧管线一致
        val dirty = listOf(
            Msg("bad-role", "丢掉"),
            Msg("user", "   "),
            Msg("user", "留我", at = -5L, trace = "x".repeat(7_000)),
            Msg("assistant", "正文", variants =
                listOf(MsgVariant("别的版本"))))
        val out = cleanMsgs(dirty)
        assertEquals(2, out.size)
        assertEquals("留我", out[0].text)
        assertEquals(0L, out[0].at)
        assertEquals(6_000, out[0].trace.length)
        // 单变体清掉，正文以 Msg.text 为准不被变体盖
        assertEquals("正文", out[1].text)
        assertTrue(out[1].variants.isEmpty())
        assertEquals(0, out[1].variantIndex)

        // 单条超长仍截断并明说
        val long = cleanMsgs(listOf(
            Msg("assistant", "长".repeat(20_001))))
        assertTrue(long[0].text.length <= 20_000)
        assertTrue(long[0].text.contains("截断"))

        // 总字数超预算仍从最旧开始丢、保留最近一段
        val many = (0 until 100).map {
            Msg("user", "m$it-" + "字".repeat(10_000))
        }
        val capped = cleanMsgs(many)
        assertTrue(capped.size < many.size)
        assertEquals(many.last().text, capped.last().text)
        assertTrue(capped.sumOf { it.text.length } <= 900_000)
    }

    @Test fun saveHistoryImmediateLoadAndSwitchConsistent() {
        val store = Store(ctx)
        val first = listOf(
            Msg("user", "第一页的问题", at = 1L),
            Msg("assistant", "第一页的回答", at = 2L))
        store.saveHistory(first)
        // 后台镜像还没落盘，cache 已是新值，立刻读一致
        assertEquals(first, store.loadHistory())
        val firstPageId = store.currentChatId
        assertTrue(firstPageId != 0L)

        val second = store.newChatPage()
        assertEquals(emptyList<Msg>(), store.loadHistory())
        val secondMsgs = listOf(Msg("user", "第二页的问题", at = 3L))
        store.saveHistory(secondMsgs)
        assertEquals(secondMsgs, store.loadHistory())
        assertEquals(second.id, store.currentChatId)

        // 切回第一页：消息与 history 镜像一起换，不串页
        assertEquals(first, store.switchChatPage(firstPageId))
        assertEquals(first, store.loadHistory())
        // 再切回第二页仍是第二页内容
        assertEquals(secondMsgs, store.switchChatPage(second.id))
        assertEquals(secondMsgs, store.loadHistory())
    }

    @Test fun rapidSavesCoalesceAndFinalValueLandsOnDisk() {
        val store = Store(ctx)
        var last: List<Msg> = emptyList()
        repeat(30) { i ->
            last = listOf(Msg("assistant", "第${i}版回复", at = i.toLong()))
            store.saveHistory(last)
        }
        assertEquals(last, store.loadHistory())
        // 后台合并落盘：SP 里最终是最后一版，不是中间版
        val sp = ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)
        val deadline = System.currentTimeMillis() + 5_000
        var raw = ""
        while (System.currentTimeMillis() < deadline) {
            raw = sp.getString("history", "") ?: ""
            if (raw.contains("第29版回复")) break
            Thread.sleep(50)
        }
        assertTrue("镜像未落盘: $raw", raw.contains("第29版回复"))
        assertTrue(!raw.contains("第28版回复"))
    }

    @Test fun saveWorkPagesImmediateLoadAndLandsOnDisk() {
        val store = Store(ctx)
        val pages = listOf(WorkPage.create(
            42L, "工作页甲",
            listOf(Msg("user", "工作上下文", at = 1L)),
            nowMs = 1_700_000_000_000L))
        assertTrue(store.saveWorkPages(pages))
        assertEquals(pages, store.loadWorkPages())
        val sp = ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)
        val deadline = System.currentTimeMillis() + 5_000
        var raw = ""
        while (System.currentTimeMillis() < deadline) {
            raw = sp.getString("work_pages", "") ?: ""
            if (raw.contains("工作页甲")) break
            Thread.sleep(50)
        }
        assertTrue("工作页镜像未落盘: $raw", raw.contains("工作页甲"))
        assertTrue(raw.contains("工作上下文"))
    }
}
