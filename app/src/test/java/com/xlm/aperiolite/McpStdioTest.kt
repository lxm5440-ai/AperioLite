package com.xlm.aperiolite

import com.xlm.aperiolite.tools.McpJson
import com.xlm.aperiolite.tools.McpJsonException
import com.xlm.aperiolite.tools.McpLineFramer
import com.xlm.aperiolite.tools.McpMessage
import com.xlm.aperiolite.tools.McpStdioAction
import com.xlm.aperiolite.tools.McpStdioChannel
import com.xlm.aperiolite.tools.McpStdioException
import com.xlm.aperiolite.tools.McpStdioManager
import com.xlm.aperiolite.tools.McpStdioProcess
import com.xlm.aperiolite.tools.McpStdioServer
import com.xlm.aperiolite.tools.McpStdioSession
import com.xlm.aperiolite.tools.classifyMcpStdioAction
import com.xlm.aperiolite.tools.mcpNotificationLine
import com.xlm.aperiolite.tools.mcpRequestLine
import com.xlm.aperiolite.tools.mcpStdioServerNameIn
import com.xlm.aperiolite.tools.mcpStdioServersFromJson
import com.xlm.aperiolite.tools.mcpStdioServersToJson
import com.xlm.aperiolite.tools.parseMcpMessage
import com.xlm.aperiolite.tools.parseMcpStdioAdd
import com.xlm.aperiolite.tools.parseMcpStdioCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class McpStdioTest {

    /* ---------- JSON 编解码 ---------- */

    @Test
    fun jsonRoundTripKeepsTypes() {
        val value = linkedMapOf<String, Any?>(
            "name" to "文件\"服务\"\n第二行",
            "count" to 42L,
            "ratio" to 1.5,
            "ok" to true,
            "none" to null,
            "list" to listOf(1L, "二", false),
            "nested" to mapOf("emoji" to "😀", "tab" to "a\tb"))
        val text = McpJson.stringify(value)
        assertFalse("出站必须单行", '\n' in text)
        assertEquals(value, McpJson.parse(text))
    }

    @Test
    fun jsonEscapesAndUnicode() {
        assertEquals("A😀", McpJson.parse("\"\\u0041\\ud83d\\ude00\""))
        assertEquals("\"a\\nb\"", McpJson.stringify("a\nb"))
        assertEquals(1000.0, McpJson.parse("1e3"))
        assertEquals(-7L, McpJson.parse("-7"))
        // 整数值小数写回整数，server 不会收到 1.0
        assertEquals("1", McpJson.stringify(1.0))
    }

    @Test
    fun jsonErrorsAreClear() {
        listOf("", "{", "{\"a\":}", "[1,]", "\"未闭合",
            "{\"a\":1}多余", "{'a':1}", "tru", "01x")
            .forEach { bad ->
                try {
                    McpJson.parse(bad)
                    fail("坏 JSON 应抛错：$bad")
                } catch (_: McpJsonException) { }
            }
        // 深度封顶防爆栈
        val deep = "[".repeat(200) + "]".repeat(200)
        try {
            McpJson.parse(deep)
            fail("过深嵌套应抛错")
        } catch (_: McpJsonException) { }
    }

    /* ---------- 分帧 ---------- */

    @Test
    fun framerHandlesPartialAndMultipleLines() {
        val f = McpLineFramer()
        assertEquals(emptyList<String>(),
            f.feed("{\"a\":".toByteArray()))
        assertEquals(listOf("{\"a\":1}", "{\"b\":2}"),
            f.feed("1}\n{\"b\":2}\r\n".toByteArray()))
        // 空行原样出，会话层跳过
        assertEquals(listOf("", "{\"c\":3}"),
            f.feed("\n{\"c\":3}\n".toByteArray()))
        assertEquals(0, f.pendingBytes())
        f.feed("半行没完".toByteArray())
        assertEquals("半行没完", f.finish())
    }

    @Test
    fun framerRejectsOverlongLine() {
        val f = McpLineFramer(maxLineBytes = 16)
        try {
            f.feed("x".repeat(17).toByteArray())
            fail("超长行应抛错")
        } catch (_: McpStdioException) { }
    }

    /* ---------- JSON-RPC 消息 ---------- */

    @Test
    fun messageKindsParsed() {
        val resp = parseMcpMessage(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"ok\":true}}")
        assertTrue(resp is McpMessage.Response)
        assertEquals(2L, (resp as McpMessage.Response).id)

        val notif = parseMcpMessage(
            "{\"jsonrpc\":\"2.0\",\"method\":" +
                "\"notifications/message\",\"params\":{\"data\":\"hi\"}}")
        assertTrue(notif is McpMessage.Notification)

        val serverReq = parseMcpMessage(
            "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}")
        assertTrue(serverReq is McpMessage.ServerRequest)

        val err = parseMcpMessage(
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"error\":" +
                "{\"code\":-32602,\"message\":\"参数不对\"}}")
        assertTrue(err is McpMessage.Response)
        assertTrue((err as McpMessage.Response).error!!
            .describe().contains("参数不对"))
    }

    @Test
    fun invalidMessagesNotCrashing() {
        listOf("not json", "[{\"jsonrpc\":\"2.0\"}]", "42",
            "{\"jsonrpc\":\"1.0\",\"id\":1,\"result\":{}}",
            "{\"jsonrpc\":\"2.0\",\"result\":{}}",
            "{\"jsonrpc\":\"2.0\",\"id\":1}")
            .forEach {
                assertTrue(it, parseMcpMessage(it)
                    is McpMessage.Invalid)
            }
        // id 为 null 的协议错误响应把说明带出来
        val e = parseMcpMessage(
            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":" +
                "{\"code\":-32700,\"message\":\"Parse error\"}}")
        assertTrue(e is McpMessage.Invalid)
        assertTrue((e as McpMessage.Invalid).reason
            .contains("Parse error"))
    }

    @Test
    fun requestLineIsSingleLine() {
        val line = mcpRequestLine(1, "tools/call",
            mapOf("name" to "echo",
                "arguments" to mapOf("text" to "第一行\n第二行")))
        assertFalse('\n' in line)
        val back = McpJson.parse(line) as Map<*, *>
        assertEquals("tools/call", back["method"])
        assertFalse('\n' in mcpNotificationLine(
            "notifications/initialized", null))
    }

    /* ---------- 配置解析 ---------- */

    @Test
    fun addParsing() {
        val a = parseMcpStdioAdd(
            "添加本地MCP 文件服务 命令：sh /sdcard/Download/s.sh")
        assertNull(a.error)
        assertEquals("文件服务", a.server!!.name)
        assertEquals("sh /sdcard/Download/s.sh", a.server.command)
        assertEquals(McpStdioChannel.AUTO, a.server.channel)

        val b = parseMcpStdioAdd(
            "添加本地MCP 我的服务 通道：根 目录：/sdcard/Download " +
                "命令：python3 -u server.py")
        assertNull(b.error)
        assertEquals(McpStdioChannel.ROOT, b.server!!.channel)
        assertEquals("/sdcard/Download", b.server.cwd)

        // 没「命令：」标记不猜，模型自创命令无处可塞
        assertTrue(parseMcpStdioAdd(
            "添加本地MCP 文件服务 sh /sdcard/s.sh").error != null)
        // Termux 通道明说做不了并给根通道例子
        val t = parseMcpStdioAdd(
            "添加本地MCP x 通道：termux 命令：python3 s.py")
        assertTrue(t.error!!.contains("根"))
        // 相对目录拒绝
        assertTrue(parseMcpStdioAdd(
            "添加本地MCP x 目录：Download 命令：sh s.sh")
            .error != null)
    }

    @Test
    fun actionClassifyOrder() {
        assertEquals(McpStdioAction.ADD,
            classifyMcpStdioAction("添加本地MCP a 命令：sh s.sh"))
        assertEquals(McpStdioAction.DELETE,
            classifyMcpStdioAction("删除本地MCP a"))
        assertEquals(McpStdioAction.STOP,
            classifyMcpStdioAction("停止本地MCP a"))
        assertEquals(McpStdioAction.DISABLE,
            classifyMcpStdioAction("停用本地MCP a"))
        assertEquals(McpStdioAction.CALL,
            classifyMcpStdioAction("调用本地MCP a echo {}"))
        assertEquals(McpStdioAction.TOOLS,
            classifyMcpStdioAction("本地MCP工具 a"))
        assertEquals(McpStdioAction.LIST,
            classifyMcpStdioAction("列出本地MCP"))
        assertEquals(McpStdioAction.TEST,
            classifyMcpStdioAction("测试本地MCP a"))
        assertEquals(McpStdioAction.HELP,
            classifyMcpStdioAction("本地MCP怎么用"))
    }

    @Test
    fun callParsing() {
        val c = parseMcpStdioCall(
            "调用本地MCP 文件服务 read_file {\"path\":\"/sdcard/a.txt\"}",
            "文件服务")
        assertNull(c.error)
        assertEquals("read_file", c.toolName)
        assertEquals("/sdcard/a.txt", c.args["path"])

        val noArgs = parseMcpStdioCall(
            "调用本地MCP 文件服务 list_roots", "文件服务")
        assertNull(noArgs.error)
        assertTrue(noArgs.args.isEmpty())

        val timed = parseMcpStdioCall(
            "调用本地MCP 文件服务 slow {} 超时：30秒", "文件服务")
        assertEquals(30, timed.timeoutSec)

        // 省略服务名（只有一个服务时）也能解析
        val omitted = parseMcpStdioCall(
            "调用本地MCP echo {\"text\":\"hi\"}", "文件服务")
        assertNull(omitted.error)
        assertEquals("echo", omitted.toolName)
        assertEquals("hi", omitted.args["text"])

        assertTrue(parseMcpStdioCall(
            "调用本地MCP 文件服务 read_file {path}",
            "文件服务").error != null)
        // 参数散字不猜
        assertTrue(parseMcpStdioCall(
            "调用本地MCP 文件服务 read_file /sdcard/a.txt",
            "文件服务").error != null)
    }

    @Test
    fun serverNameLongestMatch() {
        assertEquals("文件服务",
            mcpStdioServerNameIn("本地MCP工具 文件服务",
                listOf("文件", "文件服务")))
        assertNull(mcpStdioServerNameIn("本地MCP工具 别家",
            listOf("文件服务")))
    }

    @Test
    fun configStorageRoundTripAndCorrupt() {
        val list = listOf(
            McpStdioServer("a", "sh s.sh", McpStdioChannel.ROOT,
                "/sdcard", true),
            McpStdioServer("b", "python3 x.py"))
        assertEquals(list,
            mcpStdioServersFromJson(mcpStdioServersToJson(list)))
        assertEquals(emptyList<McpStdioServer>(),
            mcpStdioServersFromJson(""))
        try {
            mcpStdioServersFromJson("{坏了")
            fail("损坏配置应抛错不许静默当空")
        } catch (_: McpJsonException) { }
    }

    /* ---------- 会话（假进程跑真协议） ---------- */

    /** 脚本化假 server：读一行回一行，行为由 handler 决定。 */
    private class FakeProcess(
        private val handler: (String, FakeProcess) -> String?
    ) : McpStdioProcess {
        private val toServer = PipedOutputStream()
        private val serverIn = PipedInputStream(toServer, 65536)
        private val toClient = PipedOutputStream()
        private val clientIn = PipedInputStream(toClient, 65536)
        private val errOut = PipedOutputStream()
        private val errIn = PipedInputStream(errOut, 65536)
        val aliveFlag = AtomicBoolean(true)
        @Volatile var exitCode: Int? = null
        val received = mutableListOf<String>()

        override val stdin: OutputStream get() = toServer
        override val stdout: InputStream get() = clientIn
        override val stderr: InputStream get() = errIn
        override fun isAlive() = aliveFlag.get()
        override fun exitCodeOrNull() = exitCode

        fun writeToClient(line: String) {
            toClient.write((line + "\n").toByteArray(Charsets.UTF_8))
            toClient.flush()
        }

        fun writeStderr(text: String) {
            errOut.write(text.toByteArray(Charsets.UTF_8))
            errOut.flush()
        }

        fun die(code: Int) {
            exitCode = code
            aliveFlag.set(false)
            runCatching { toClient.close() }
            runCatching { errOut.close() }
        }

        override fun destroyGraceful() = die(143)
        override fun destroyTree() = die(137)

        fun serve() {
            Thread {
                val reader = BufferedReader(
                    InputStreamReader(serverIn, Charsets.UTF_8))
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        synchronized(received) { received += line }
                        val reply = handler(line, this)
                        if (reply != null) writeToClient(reply)
                    }
                } catch (_: Exception) {
                } finally {
                    if (aliveFlag.get()) die(0)
                }
            }.apply { isDaemon = true; start() }
        }
    }

    private fun idOf(line: String): Long =
        ((McpJson.parse(line) as Map<*, *>)["id"] as Number).toLong()

    private fun methodOf(line: String): String =
        (McpJson.parse(line) as Map<*, *>)["method"] as String

    private fun echoServer(): FakeProcess {
        val fake = FakeProcess { line, self ->
            when (methodOf(line)) {
                "initialize" -> McpJson.stringify(mapOf(
                    "jsonrpc" to "2.0", "id" to idOf(line),
                    "result" to mapOf(
                        "protocolVersion" to "2024-11-05",
                        "capabilities" to mapOf(
                            "tools" to emptyMap<String, Any?>()),
                        "serverInfo" to mapOf(
                            "name" to "echo-server",
                            "version" to "1.2"))))
                "notifications/initialized" -> null
                "tools/list" -> McpJson.stringify(mapOf(
                    "jsonrpc" to "2.0", "id" to idOf(line),
                    "result" to mapOf("tools" to listOf(
                        mapOf("name" to "echo",
                            "description" to "回声",
                            "inputSchema" to mapOf(
                                "type" to "object",
                                "properties" to mapOf(
                                    "text" to mapOf(
                                        "type" to "string")),
                                "required" to listOf("text"))),
                        mapOf("name" to "boom",
                            "description" to "报错工具")))))
                "tools/call" -> {
                    val parsedLine = McpJson.parse(line) as Map<*, *>
                    val params = parsedLine["params"] as Map<*, *>
                    if (params["name"] == "boom")
                        McpJson.stringify(mapOf(
                            "jsonrpc" to "2.0", "id" to idOf(line),
                            "result" to mapOf(
                                "isError" to true,
                                "content" to listOf(mapOf(
                                    "type" to "text",
                                    "text" to "炸了")))))
                    else {
                        // 先发一条通知，再回响应：通知不能串号
                        self.writeToClient(mcpNotificationLine(
                            "notifications/message",
                            mapOf("level" to "info",
                                "data" to "处理中")))
                        val args = params["arguments"] as Map<*, *>
                        McpJson.stringify(mapOf(
                            "jsonrpc" to "2.0", "id" to idOf(line),
                            "result" to mapOf(
                                "content" to listOf(mapOf(
                                    "type" to "text",
                                    "text" to "回声：" +
                                        args["text"])))))
                    }
                }
                else -> McpJson.stringify(mapOf(
                    "jsonrpc" to "2.0", "id" to idOf(line),
                    "error" to mapOf("code" to -32601L,
                        "message" to "没有这个方法")))
            }
        }
        fake.serve()
        return fake
    }

    @Test
    fun sessionHandshakeListCall() {
        val fake = echoServer()
        val session = McpStdioSession(
            McpStdioServer("echo", "fake"), fake, "本机")
        session.start()
        session.initialize(5_000)
        assertEquals("2024-11-05", session.protocolVersion)
        assertEquals("echo-server 1.2", session.serverInfo)
        // 握手顺序：initialize 在前，initialized 通知紧随
        // （假 server 线程异步读，等它记到两条再断言）
        val deadline = System.currentTimeMillis() + 5_000
        while (synchronized(fake.received) { fake.received.size } < 2 &&
            System.currentTimeMillis() < deadline)
            Thread.sleep(20)
        synchronized(fake.received) {
            assertEquals("initialize", methodOf(fake.received[0]))
            assertEquals("notifications/initialized",
                methodOf(fake.received[1]))
        }
        val tools = session.listTools(5_000)
        assertEquals(listOf("echo", "boom"), tools.map { it.name })
        assertEquals(listOf("text"), tools[0].requiredParams)

        val ok = session.callTool(
            "echo", mapOf("text" to "你好"), 5_000)
        assertFalse(ok.isError)
        assertEquals("回声：你好", ok.text)
        assertTrue(session.drainNotes()
            .any { "处理中" in it })

        val bad = session.callTool("boom", emptyMap(), 5_000)
        assertTrue(bad.isError)
        assertEquals("炸了", bad.text)

        // 未知方法 server 报 error，明说不假成功
        try {
            session.request("resources/list", null, 5_000)
            fail("server 报错应抛错")
        } catch (e: McpStdioException) {
            assertTrue(e.message!!.contains("没有这个方法"))
        }
        assertTrue(session.close("测试结束", gracefulMs = 1_000))
        assertFalse(fake.isAlive())
    }

    @Test
    fun sessionTimeoutKillsAndSaysUnknown() {
        val fake = FakeProcess { line, _ ->
            if (methodOf(line) == "initialize")
                McpJson.stringify(mapOf(
                    "jsonrpc" to "2.0", "id" to idOf(line),
                    "result" to mapOf(
                        "protocolVersion" to "2024-11-05")))
            else null // 之后装死
        }
        fake.serve()
        val session = McpStdioSession(
            McpStdioServer("slow", "fake"), fake, "本机")
        session.start()
        session.initialize(5_000)
        try {
            session.callTool("echo", emptyMap(), 600)
            fail("超时应抛错")
        } catch (e: McpStdioException) {
            assertTrue(e.message!!.contains("结果未知"))
        }
        assertFalse("超时后会话进程应被停", fake.isAlive())
        // 取消通知发过
        synchronized(fake.received) {
            assertTrue(fake.received.any {
                "notifications/cancelled" in it
            })
        }
    }

    @Test
    fun sessionProcessDeathMidRequest() {
        val fake = FakeProcess { line, self ->
            when (methodOf(line)) {
                "initialize" -> McpJson.stringify(mapOf(
                    "jsonrpc" to "2.0", "id" to idOf(line),
                    "result" to mapOf(
                        "protocolVersion" to "2024-11-05")))
                "tools/call" -> {
                    self.writeStderr("Traceback: 炸了\n")
                    Thread.sleep(100)
                    self.die(1)
                    null
                }
                else -> null
            }
        }
        fake.serve()
        val session = McpStdioSession(
            McpStdioServer("crash", "fake"), fake, "本机")
        session.start()
        session.initialize(5_000)
        try {
            session.callTool("echo", emptyMap(), 5_000)
            fail("进程死掉应抛错")
        } catch (e: McpStdioException) {
            assertTrue(e.message!!.contains("退出码 1"))
            assertTrue(e.message.orEmpty().contains("Traceback"))
        }
    }

    @Test
    fun managerReusesRestartsAndReaps() {
        var launches = 0
        var now = 1_000_000L
        val manager = McpStdioManager(
            launcher = {
                launches++
                McpStdioManager.LaunchedMcp(echoServer(), "本机")
            },
            idleTimeoutMs = 60_000,
            nowMs = { now })
        val server = McpStdioServer("echo", "fake")
        val (s1, fresh1) = manager.sessionFor(server, 5_000)
        assertTrue(fresh1)
        val (s2, fresh2) = manager.sessionFor(server, 5_000)
        assertFalse(fresh2)
        assertTrue(s1 === s2)
        assertEquals(1, launches)

        // 配置变了重启，不拿旧进程冒充
        val changed = server.copy(command = "fake2")
        val (_, fresh3) = manager.sessionFor(changed, 5_000)
        assertTrue(fresh3)
        assertEquals(2, launches)

        // 空闲回收
        now += 61_000
        assertEquals(listOf("echo"), manager.reapIdle())
        assertFalse(manager.isRunning("echo"))

        // 停不存在的会话返回 null，不假报
        assertNull(manager.stop("echo"))
    }
}
