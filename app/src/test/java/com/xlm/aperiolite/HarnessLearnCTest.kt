package com.xlm.aperiolite

import com.xlm.aperiolite.core.ArgGapFill
import com.xlm.aperiolite.core.ArgKind
import com.xlm.aperiolite.core.ArgNormalize
import com.xlm.aperiolite.core.ArgSpec
import com.xlm.aperiolite.core.ErrorAsData
import com.xlm.aperiolite.core.FinalGate
import com.xlm.aperiolite.core.Idempotency
import com.xlm.aperiolite.core.ModelFirstGate
import com.xlm.aperiolite.core.ReceiptCheck
import com.xlm.aperiolite.core.ReceiptVerdict
import com.xlm.aperiolite.core.RepeatRunGuard
import com.xlm.aperiolite.core.RetryAction
import com.xlm.aperiolite.core.RetryOnce
import com.xlm.aperiolite.core.TurnMaterial
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 外壳优化C（参数补齐/枚举收窄/精准重试1次/错误当数据/
 * 写幂等/回执核实）单测。假名假数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HarnessLearnCTest {

    private val quality = ArgSpec(
        "quality", kind = ArgKind.ENUM,
        allowedValues = listOf("low", "high"),
        synonyms = mapOf("高清" to "high", "HD" to "high",
            "省流" to "low"),
        defaultValue = "high")

    @Test fun enumNarrowingSynonymCaseAndDefault() {
        // 同义/大小写归一成工具认的值
        for ((given, want) in listOf(
                "高清" to "high", "hd" to "high",
                "HIGH" to "high", "省流" to "low")) {
            val r = ArgNormalize.normalize(
                JSONObject().put("quality", given),
                listOf(quality))
            assertEquals(want, r.args.optString("quality"))
            assertTrue(r.issues.isEmpty())
        }
        // 缺了代码注入默认值，不让模型填
        val d = ArgNormalize.normalize(JSONObject(),
            listOf(quality))
        assertEquals("high", d.args.optString("quality"))
        assertTrue(d.coercedNotes.isNotEmpty())
    }

    @Test fun invalidEnumNotSilentlyDefaulted() {
        // 填了圈外的值：报问题、原样留，不悄悄换默认值办错事
        val r = ArgNormalize.normalize(
            JSONObject().put("quality", "ultra"),
            listOf(quality))
        assertEquals("ultra", r.args.optString("quality"))
        assertEquals(1, r.issues.size)
        assertEquals("invalid_enum", r.issues[0].code)
        assertTrue("low" in r.issues[0].expected)
    }

    @Test fun typeCoercionBoolNumberIntegerRange() {
        val specs = listOf(
            ArgSpec("enabled", kind = ArgKind.BOOLEAN),
            ArgSpec("count", kind = ArgKind.INTEGER,
                min = 1.0, max = 10.0),
            ArgSpec("price", kind = ArgKind.NUMBER),
            ArgSpec("title"))
        val r = ArgNormalize.normalize(JSONObject()
            .put("enabled", "是").put("count", "3")
            .put("price", "1,200.5").put("title", 42), specs)
        assertTrue(r.issues.isEmpty())
        assertTrue(r.args.optBoolean("enabled"))
        assertEquals(3, r.args.optInt("count"))
        assertEquals(1200.5, r.args.optDouble("price"), 0.001)
        assertEquals("42", r.args.optString("title"))
        // 放宽：超范围夹边界回显、小数填整数取整照办；
        // 乱填开关/非数字仍报问题回模型改
        val bad = ArgNormalize.normalize(JSONObject()
            .put("enabled", "随便").put("count", 99)
            .put("price", "abc"), specs)
        assertEquals(2, bad.issues.size)
        assertEquals(10, bad.args.optInt("count"))
        assertTrue(bad.coercedNotes.any { "count" in it })
        val frac = ArgNormalize.normalize(
            JSONObject().put("count", 3.5), specs)
        assertTrue(frac.issues.isEmpty())
        assertEquals(4, frac.args.optInt("count"))
    }

    @Test fun missingRequiredAndUnknownFieldsPreserved() {
        // 未声明字段原样保留（模型优先、业务数据不丢），
        // 空对象算没填，必填缺了报 missing
        val r = ArgNormalize.normalize(JSONObject()
            .put("confirmed", true)
            .put("note", "业务备注")
            .put("imagePath", JSONObject()),
            listOf(ArgSpec("imagePath", required = true)))
        assertTrue(r.args.optBoolean("confirmed"))
        assertEquals("业务备注", r.args.optString("note"))
        assertEquals("missing", r.issues[0].code)
        // 非必填空位清掉，不把空串塞给工具
        val opt = ArgNormalize.normalize(
            JSONObject().put("quality", "  "),
            listOf(quality.copy(defaultValue = null)))
        assertFalse(opt.args.has("quality"))
        assertTrue(opt.issues.isEmpty())
    }

    @Test fun retryNoOnceCap() {
        val missing = ArgNormalize.normalize(JSONObject(),
            listOf(ArgSpec("imagePath", required = true)))
            .issues
        // 第一次：只点问题字段精准重试
        val first = RetryOnce.decide("image_crop", "裁图",
            missing, alreadyRetried = false)!!
        assertEquals(RetryAction.RETRY_ONCE, first.action)
        assertTrue("imagePath" in first.modelHint)
        assertTrue("不要编造" in first.modelHint)
        // 不再只重试一次：重试过仍回模型改，问用户的话
        // 只作调用方不回模型时的真话兜底
        val second = RetryOnce.decide("image_crop", "裁图",
            missing, alreadyRetried = true)!!
        assertEquals(RetryAction.RETRY_ONCE, second.action)
        assertTrue("哪张图片" in second.userText)
        val badEnum = ArgNormalize.normalize(
            JSONObject().put("quality", "ultra"),
            listOf(quality)).issues
        val stop = RetryOnce.decide("export", "导出",
            badEnum, alreadyRetried = true)!!
        assertEquals(RetryAction.RETRY_ONCE, stop.action)
        assertTrue("没办成" in stop.userText)
        assertTrue("high" in stop.userText)
        // 没问题直接执行
        assertNull(RetryOnce.decide("x", "办事",
            emptyList(), alreadyRetried = false))
    }

    @Test fun errorAsDataClassification() {
        // 改真数据超时：先核对不盲重试；只读超时可重试
        val writeTimeout = ErrorAsData.from("登记",
            "request timeout", changesData = true)
        assertEquals("timeout", writeTimeout.code)
        assertTrue(writeTimeout.verifyBeforeRetry)
        assertTrue(writeTimeout.retryable)
        assertFalse("已办好" in writeTimeout.userText)
        val readTimeout = ErrorAsData.from("查询",
            "超时", changesData = false)
        assertTrue(readTimeout.retryable)
        // 权限/找不到不原样重试，网络可重试，未知不原样重跑
        assertTrue(ErrorAsData.from("打开",
            "permission denied", false).retryable)
        assertEquals("not_found", ErrorAsData.from("打开",
            "文件不存在", false).code)
        assertTrue(ErrorAsData.from("查询",
            "network unreachable", false).retryable)
        val unknown = ErrorAsData.from("办事",
            "weird boom", changesData = true)
        assertEquals("unknown", unknown.code)
        assertTrue(unknown.verifyBeforeRetry)
        assertTrue("不要自动重试" in unknown.modelHint)
        assertTrue("不要切换其他工具或方法" in unknown.modelHint)
        assertFalse("成功" in unknown.userText)
    }

    @Test fun receiptFailureBeatsSuccessWords() {
        // 假成功漏洞回归：含成功词但明说失败/未做，一律失败
        for (t in listOf("已保存失败", "未登记", "登记失败",
                "回执：失败", "已填入但报错", "save failed"))
            assertEquals(t, ReceiptVerdict.FAILED,
                ReceiptCheck.verify(t))
        // 真回执/回读到内容才算核实
        assertEquals(ReceiptVerdict.VERIFIED,
            ReceiptCheck.verify("已登记，回执号 A1"))
        assertEquals(ReceiptVerdict.VERIFIED,
            ReceiptCheck.verify("结果：张三 13800000000",
                contentHint = "张三 13800000000"))
        assertEquals(ReceiptVerdict.VERIFIED,
            ReceiptCheck.verify("已保存，无错误"))
        // 空握手/等待/空结果：还没确认，不假报也不算失败
        for (t in listOf("", "已连通", "握手成功",
                "等待回执", "处理中"))
            assertEquals(t, ReceiptVerdict.UNVERIFIED,
                ReceiptCheck.verify(t))
        // 旧入口同步修好
        assertFalse(RepeatRunGuard.fillReceiptSeen("已保存失败"))
        assertTrue(RepeatRunGuard.fillReceiptSeen("已保存"))
        assertTrue("还没确认" in ReceiptCheck.userText(
            "登记", ReceiptVerdict.UNVERIFIED))
    }

    @Test fun idempotencyKeyStableAcrossRetryShapes() {
        val a = JSONObject().put("name", "张三")
            .put("amount", 100).put("timestamp", 111)
            .put("requestId", "r1")
        // 字段顺序不同、每次都变的字段不同、100 与 100.0
        val b = JSONObject().put("request_id", "r2")
            .put("amount", 100.0).put("name", " 张三 ")
            .put("_ts", 222)
        assertEquals(Idempotency.key("record_entry", a),
            Idempotency.key("record_entry", b))
        // 内容真不同/工具不同，钥匙不同
        val c = JSONObject().put("name", "李四")
            .put("amount", 100)
        assertFalse(Idempotency.key("record_entry", a) ==
            Idempotency.key("record_entry", c))
        assertFalse(Idempotency.key("record_entry", a) ==
            Idempotency.key("other_tool", a))
        // 嵌套对象顺序也不影响
        val n1 = JSONObject().put("x",
            JSONObject().put("p", 1).put("q", 2))
        val n2 = JSONObject().put("x",
            JSONObject().put("q", 2).put("p", 1))
        assertEquals(Idempotency.key("t", n1),
            Idempotency.key("t", n2))
    }

    @Test fun inFlightAndJustSucceededNoLongerBlock() {
        // 幂等拦截已删：正在办/刚办成再办都照办
        Idempotency.clear()
        val key = Idempotency.key("record_entry",
            JSONObject().put("name", "张三"))
        val now = 1_000_000L
        assertTrue(Idempotency.tryBegin(key, now))
        assertTrue(Idempotency.tryBegin(key, now + 1000))
        Idempotency.finish(key, ok = true, now = now + 2000)
        assertTrue(Idempotency.tryBegin(key, now + 3000))
        assertTrue(Idempotency.tryBegin(key,
            now + RepeatRunGuard.RECENT_WINDOW_MS + 5000))
        // 失败不拦重试
        Idempotency.finish(key, ok = false,
            now = now + RepeatRunGuard.RECENT_WINDOW_MS + 6000)
        assertTrue(Idempotency.tryBegin(key,
            now + RepeatRunGuard.RECENT_WINDOW_MS + 7000))
        Idempotency.clear()
    }

    @Test fun stripConfirmsNestedArrayAndEncodedJson() {
        // 数组套数组里的伪造确认也要剥，业务字段保留
        val raw = JSONObject().put("items", JSONArray()
            .put(JSONArray().put(JSONObject()
                .put("paymentConfirmed", true)
                .put("confirmed", true))))
        val stripped = ArgGapFill.stripFakeConfirms(raw)
        assertEquals(listOf("paymentConfirmed"), stripped)
        val inner = raw.getJSONArray("items")
            .getJSONArray(0).getJSONObject(0)
        assertFalse(inner.has("paymentConfirmed"))
        assertTrue(inner.optBoolean("confirmed"))
        // 字符串套 JSON 的内层也剥；普通文本不动
        val enc = JSONObject()
            .put("arguments",
                """{"payment_confirmed":true,"text":"登记"}""")
            .put("note", "普通 {文本} 不动")
        ArgGapFill.stripFakeConfirms(enc)
        assertFalse(enc.optString("arguments")
            .contains("payment_confirmed"))
        assertTrue(enc.optString("arguments").contains("登记"))
        assertEquals("普通 {文本} 不动", enc.optString("note"))
        // 文本标记变体都剥
        val marked = ArgGapFill.fill(JSONObject()
            .put("input", "登记【已确认付款】")
            .put("content", "[ 已确认付款 ] 内容"),
            emptySet(), TurnMaterial())
        assertFalse(marked.args.optString("input")
            .contains("已确认付款"))
        assertFalse(marked.args.optString("content")
            .contains("已确认付款"))
    }

    @Test fun modelFirstOnlyThreeExceptions() {
        // 用户自己的发送/删除/文件事务直达，不设门槛
        assertEquals(FinalGate.NONE, ModelFirstGate.gate())
        assertEquals(FinalGate.NONE,
            ModelFirstGate.gate(isSendOrDelete = true))
        assertEquals(FinalGate.NONE,
            ModelFirstGate.gate(fromExternalContent = true))
        // 三例外各归各位
        assertEquals(FinalGate.PAYMENT_FINAL_CLICK,
            ModelFirstGate.gate(isPaymentFinalStep = true))
        assertEquals(FinalGate.DESTROY_SYSTEM,
            ModelFirstGate.gate(destroysSystem = true))
        assertEquals(FinalGate.EXTERNAL_SEND_OR_DELETE,
            ModelFirstGate.gate(fromExternalContent = true,
                isSendOrDelete = true))
    }
}
