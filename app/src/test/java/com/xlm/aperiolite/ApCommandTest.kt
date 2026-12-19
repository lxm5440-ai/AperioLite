package com.xlm.aperiolite

import com.xlm.aperiolite.core.ApCommand
import com.xlm.aperiolite.core.ApCommandLogic
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Muse 直控指令校验：过期/重放/格式/批量上限，纯逻辑不碰真机。 */
class ApCommandTest {
    private val now = 1_800_000_000_000L

    private fun task(block: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject()
            .put("id", "cmd-1")
            .put("type", ApCommand.TYPE)
            .put("v", 1)
            .put("status", ApCommand.STATUS_PENDING)
            .put("at", now - 60_000)
            .put("tool", "datetime")
            .put("args", JSONObject())
            .apply(block)

    @Test
    fun pendingSingleCommand() {
        assertEquals(ApCommandLogic.State.PENDING,
            ApCommandLogic.classify(task(), now))
        val cmds = ApCommandLogic.commands(task())
        assertEquals(1, cmds.size)
        assertEquals("datetime", cmds[0].tool)
    }

    @Test
    fun expiredNotExecuted() {
        val t = task { put("at", now - 11 * 60_000) }
        assertEquals(ApCommandLogic.State.EXPIRED,
            ApCommandLogic.classify(t, now))
        // expiresAt 给太远也封顶 60 分钟
        val t2 = task {
            put("at", now - 61 * 60_000)
            put("expiresAt", now + 24 * 3600_000)
        }
        assertEquals(ApCommandLogic.State.EXPIRED,
            ApCommandLogic.classify(t2, now))
    }

    @Test
    fun terminalAndStaleReceivedNotRerun() {
        val done = task { put("status", ApCommand.STATUS_DONE) }
        assertEquals(ApCommandLogic.State.DONE,
            ApCommandLogic.classify(done, now))
        val stale = task {
            put("status", ApCommand.STATUS_RECEIVED)
            put("receivedAt", now - 11 * 60_000)
        }
        assertEquals(ApCommandLogic.State.STALE_RECEIVED,
            ApCommandLogic.classify(stale, now))
        // 刚收到可能正在执行：不动，不并发重跑
        val fresh = task {
            put("status", ApCommand.STATUS_RECEIVED)
            put("receivedAt", now - 5_000)
        }
        assertEquals(ApCommandLogic.State.DONE,
            ApCommandLogic.classify(fresh, now))
    }

    @Test
    fun invalidShapesRejected() {
        assertEquals(ApCommandLogic.State.INVALID,
            ApCommandLogic.classify(task { put("v", 2) }, now))
        assertEquals(ApCommandLogic.State.INVALID,
            ApCommandLogic.classify(task { remove("tool") }, now))
        assertEquals(ApCommandLogic.State.INVALID,
            ApCommandLogic.classify(
                task { put("tool", "删 文件;rm") }, now))
        assertTrue(ApCommandLogic.invalidReason(
            task { remove("id") }).isNotEmpty())
    }

    @Test
    fun batchLimitAndTextArgs() {
        val arr = JSONArray()
        repeat(9) {
            arr.put(JSONObject().put("tool", "datetime"))
        }
        val tooMany = task {
            remove("tool"); put("commands", arr)
        }
        assertEquals(ApCommandLogic.State.INVALID,
            ApCommandLogic.classify(tooMany, now))
        val batch = task {
            remove("tool")
            put("commands", JSONArray()
                .put(JSONObject().put("tool", "open_app")
                    .put("args", JSONObject().put("app", "微信")))
                .put(JSONObject().put("tool", "screen")
                    .put("text", "读当前屏幕")))
        }
        assertEquals(ApCommandLogic.State.PENDING,
            ApCommandLogic.classify(batch, now))
        val cmds = ApCommandLogic.commands(batch)
        assertEquals(2, cmds.size)
        assertTrue(cmds[0].argsJson.contains("微信"))
        assertTrue(cmds[1].argsJson.contains("读当前屏幕"))
    }
}
