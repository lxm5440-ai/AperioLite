package com.xlm.aperiolite

import com.xlm.aperiolite.voice.OfflineWake
import com.xlm.aperiolite.voice.WakeVad
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OfflineWakeTest {

    @Test
    fun thresholdFollowsSensitivity() {
        // 低档最难触发、高档最容易，中档在官方默认附近
        assertTrue(OfflineWake.thresholdFor(0) >
            OfflineWake.thresholdFor(1))
        assertTrue(OfflineWake.thresholdFor(1) >
            OfflineWake.thresholdFor(2))
        assertTrue(OfflineWake.thresholdFor(1) in 0.2f..0.4f)
        // 认不出的档位按中档，不乱给极端阈值
        assertTrue(OfflineWake.thresholdFor(99) ==
            OfflineWake.thresholdFor(1))
        // 单个「小欧」短词恒比长形难触发，每档都成立
        for (sens in listOf(0, 1, 2, 99)) {
            assertTrue(OfflineWake.singleThresholdFor(sens) >
                OfflineWake.thresholdFor(sens))
        }
        // 三档关键词文件互不相同，改档真换文件
        assertTrue(OfflineWake.keywordsFileFor(0) !=
            OfflineWake.keywordsFileFor(1))
        assertTrue(OfflineWake.keywordsFileFor(1) !=
            OfflineWake.keywordsFileFor(2))
        assertTrue(OfflineWake.keywordsFileFor(99) ==
            OfflineWake.keywordsFileFor(1))
    }

    @Test
    fun refractorySuppressesDoubleFire() {
        val r = OfflineWake.Refractory(1200L)
        assertTrue(r.tryHit(10_000L))
        // 1.2 秒内再次命中压掉（回声/快速取消不连环弹窗）
        assertTrue(!r.tryHit(10_500L))
        assertTrue(!r.tryHit(11_199L))
        // 窗口过后正常唤醒，答完马上再喊不受影响
        assertTrue(r.tryHit(11_200L))
        r.reset()
        assertTrue(r.tryHit(11_300L))
    }

    @Test
    fun vadGateOpensFlushesAndCloses() {
        val g = WakeVad.Gate()
        // 静默不喂模型
        assertTrue(g.feed(0.0, 30.0, 0L) ==
            WakeVad.Gate.Decision.SKIP)
        // 稳态噪声概率低/不够响不开门
        assertTrue(g.feed(0.20, 300.0, 20L) ==
            WakeVad.Gate.Decision.SKIP)
        assertTrue(g.feed(0.80, 60.0, 40L) ==
            WakeVad.Gate.Decision.SKIP)
        // 有人声开门，调用方补喂前置缓冲
        assertTrue(g.feed(0.60, 300.0, 60L) ==
            WakeVad.Gate.Decision.OPEN_FLUSH)
        assertTrue(g.feed(0.60, 300.0, 80L) ==
            WakeVad.Gate.Decision.FEED)
        // 人声停后 900ms 尾巴继续喂（词后空白确认）
        assertTrue(g.feed(0.0, 30.0, 500L) ==
            WakeVad.Gate.Decision.FEED)
        // 尾巴过完关门清流，远隔声音不拼词
        assertTrue(g.feed(0.0, 30.0, 1000L) ==
            WakeVad.Gate.Decision.CLOSE_RESET)
        assertTrue(!g.isOpen)
    }

    @Test
    fun vadGateSensitivityAndFailOpen() {
        // 高灵敏度：小声（rms 70、概率 0.30）也开门，
        // 中档同条件不开——灵敏度对把关门真生效
        val high = WakeVad.Gate()
        assertTrue(high.feed(0.30, 70.0, 0L, sensitivity = 2) ==
            WakeVad.Gate.Decision.OPEN_FLUSH)
        val mid = WakeVad.Gate()
        assertTrue(mid.feed(0.30, 70.0, 0L, sensitivity = 1) ==
            WakeVad.Gate.Decision.SKIP)
        // fail-open：概率没过线但持续够响 5 帧（100ms），
        // 第 5 帧开门给模型判，不让手写特征一票否决真喊
        val g = WakeVad.Gate()
        var decision = WakeVad.Gate.Decision.SKIP
        for (i in 0 until 5) {
            decision = g.feed(0.20, 300.0, i * 20L,
                sensitivity = 1, gateThreshold = 160.0)
            if (i < 4) assertTrue(decision ==
                WakeVad.Gate.Decision.SKIP)
        }
        assertTrue(decision == WakeVad.Gate.Decision.OPEN_FLUSH)
        // 单帧敲击（够响但只一帧）撑不满，不开门
        val knock = WakeVad.Gate()
        assertTrue(knock.feed(0.20, 900.0, 0L,
            sensitivity = 1, gateThreshold = 160.0) ==
            WakeVad.Gate.Decision.SKIP)
        assertTrue(knock.feed(0.0, 30.0, 20L) ==
            WakeVad.Gate.Decision.SKIP)
    }

    @Test
    fun overlappingKeywordsUseOfficialTrailingBlanks() {
        // 「小欧」是长形前缀，三词互相重叠：词后空白取 3
        // 折中（官方建议加大如 8，真机嫌慢；单字阈值更高
        // +指令剥前缀兜底），别改回 2 抢先触发
        assertTrue(OfflineWake.NUM_TRAILING_BLANKS == 3)
    }

    @Test
    fun preRollRingKeepsNewestInOrder() {
        val ring = WakeVad.PreRollRing(3)
        for (i in 1..5) ring.push(shortArrayOf(i.toShort()), 1)
        assertTrue(ring.frameCount == 3)
        val out = ring.drain().map { it[0].toInt() }
        assertTrue(out == listOf(3, 4, 5))
        assertTrue(ring.frameCount == 0)
        assertTrue(ring.drain().isEmpty())
    }

    @Test
    fun fallbackBackoffEscalatesAndCaps() {
        // 连续失败 10→20→40→60 分钟封顶，不死循环重试
        assertTrue(OfflineWake.retryDelayMs(1) == 10 * 60_000L)
        assertTrue(OfflineWake.retryDelayMs(2) == 20 * 60_000L)
        assertTrue(OfflineWake.retryDelayMs(3) == 40 * 60_000L)
        assertTrue(OfflineWake.retryDelayMs(4) == 60 * 60_000L)
        assertTrue(OfflineWake.retryDelayMs(99) == 60 * 60_000L)
    }

    @Test
    fun keywordTokensExistInModelVocab() {
        // 关键词文件里的 ppinyin token 必须全在模型 tokens.txt
        // 里，写错一个原生层建引擎就失败、离线唤醒白装
        val dir = listOf(
            File("src/main/assets/wake-kws"),
            File("app/src/main/assets/wake-kws"),
        ).firstOrNull { it.isDirectory }
            ?: error("wake-kws assets not found from ${File(".").absolutePath}")
        val vocab = File(dir, "tokens.txt").readLines()
            .mapNotNull { it.substringBeforeLast(' ').trim()
                .takeIf { t -> t.isNotEmpty() } }
            .toSet()
        assertTrue("tokens.txt empty", vocab.isNotEmpty())
        // 三档文件都查：token 在词表、每词阈值与代码映射一致
        val tierFiles = listOf(
            0 to "keywords-low.txt",
            1 to "keywords-mid.txt",
            2 to "keywords-high.txt",
            1 to "keywords.txt",
        )
        for ((sens, name) in tierFiles) {
        val lines = File(dir, name).readLines()
            .filter { it.isNotBlank() }
        assertTrue("$name empty", lines.isNotEmpty())
        for (line in lines) {
            val tokens = line.split(' ')
                .takeWhile { !it.startsWith(':') && !it.startsWith('#') &&
                    !it.startsWith('@') }
            assertTrue("no tokens in: $line", tokens.isNotEmpty())
            for (token in tokens) {
                assertTrue("token $token not in vocab ($line)",
                    token in vocab)
            }
            assertTrue("keyword label missing: $line",
                line.contains('@'))
            // 每词阈值必须写且与代码映射对上，文件和代码
            // 一处改了另一处没改，灵敏度就名不副实
            val thr = line.split(' ')
                .firstOrNull { it.startsWith('#') }
                ?.drop(1)?.toFloatOrNull()
            assertTrue("threshold missing: $line", thr != null)
            val expected = if (line.endsWith("@小欧"))
                OfflineWake.singleThresholdFor(sens)
            else OfflineWake.thresholdFor(sens)
            assertTrue("threshold $thr != $expected ($name: $line)",
                kotlin.math.abs(thr!! - expected) < 0.001f)
        }
        }
        // tokens/keywords 在 assets；模型三件套在仓里存 base64
        // 文本（app/wake-kws-model），构建时解码进 assets。
        // 解码后 SHA-256 必须与官方模型一致，错一位引擎就起不来
        for (name in listOf("tokens.txt", "keywords.txt",
            "keywords-low.txt", "keywords-mid.txt",
            "keywords-high.txt")) {
            val f = File(dir, name)
            assertTrue("$name missing/empty", f.isFile && f.length() > 0)
        }
        val modelDir = listOf(
            File("wake-kws-model"), File("app/wake-kws-model"),
        ).firstOrNull { it.isDirectory }
            ?: error("wake-kws-model not found")
        val expectedSha = mapOf(
            "encoder.int8.onnx" to
                "408bbd740838c42d5bf6d1c5b80b3c88b616c7860b92d980328b5b068c76ae48",
            "decoder.onnx" to
                "63a22dd60f40fff082ac3e09afa507f6787da36df76ded2fbe145fa233e22c21",
            "joiner.int8.onnx" to
                "190d4067b4cc20b72a42a1916e69d92052000fb7051a427ebb1bc72a69207dc1",
        )
        for ((name, sha) in expectedSha) {
            val f = File(modelDir, "$name.gz.b64")
            assertTrue("$name.gz.b64 missing/empty",
                f.isFile && f.length() > 0)
            val gz = java.util.Base64.getDecoder().decode(
                f.readText().replace("\\s".toRegex(), ""))
            val bytes = java.util.zip.GZIPInputStream(
                gz.inputStream()).readBytes()
            val actual = java.security.MessageDigest
                .getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            assertTrue("$name sha mismatch: $actual", actual == sha)
        }
    }

    @Test
    fun gateThresholdCapsSoNormalSpeechGetsIn() {
        // 底噪学到顶（电视/音乐）门限也封顶，正常说话
        // rms 约 300 不被挡在离线模型外
        assertTrue(WakeVad.gateThresholdFor(500.0, 1) <= 420.0)
        assertTrue(WakeVad.gateThresholdFor(500.0, 1) * 0.55 < 300.0)
        assertTrue(WakeVad.gateThresholdFor(40.0, 1) >= 140.0)
        assertTrue(WakeVad.gateThresholdFor(200.0, 2) <
            WakeVad.gateThresholdFor(200.0, 1))
        // 概率被零分线压成 0、持续够响 5 帧也 fail-open
        val g = WakeVad.Gate()
        var decision = WakeVad.Gate.Decision.SKIP
        for (i in 0 until 5) {
            decision = g.feed(0.0, 380.0, i * 20L,
                sensitivity = 1, gateThreshold = 420.0)
        }
        assertTrue(decision == WakeVad.Gate.Decision.OPEN_FLUSH)
    }
}
