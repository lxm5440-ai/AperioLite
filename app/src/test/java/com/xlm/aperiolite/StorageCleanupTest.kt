package com.xlm.aperiolite

import com.xlm.aperiolite.tools.FileMeta
import com.xlm.aperiolite.tools.StorageIntent
import com.xlm.aperiolite.tools.bucketize
import com.xlm.aperiolite.tools.isSafeJunk
import com.xlm.aperiolite.tools.looksLikeSentenceKeyword
import com.xlm.aperiolite.tools.storageIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageCleanupTest {
    @Test fun cleanPhrases() {
        for (s in listOf("清除手机垃圾", "清理手机垃圾", "清理垃圾",
            "帮我清一下缓存", "查询一下最近产生的垃圾文件然后删除",
            "看看最近的垃圾文件然后删掉", "清理临时文件",
            "手机清理", "腾点空间清理垃圾",
            // 穷尽补：短句/口语/顺序说法都真清理
            "清除垃圾", "帮我清除手机垃圾", "请清理一下手机垃圾",
            "把手机垃圾清掉", "手机垃圾清理一下", "清理一下垃圾",
            "清一下垃圾", "删掉垃圾文件", "删除垃圾文件",
            "把垃圾删掉", "把垃圾文件都删了", "垃圾文件删掉",
            "删掉临时文件", "清理空间", "腾点空间", "腾空间",
            "清理手机", "存储清理", "帮我清理手机",
            "查询最近垃圾然后删除", "查一下最近的垃圾然后删掉",
            "先扫描垃圾再删除", "扫描垃圾然后清理",
            "清缓存", "清理缓存", "清除缓存", "帮我清缓存",
            "清一下缓存", "把缓存清掉", "缓存清理一下",
            "删掉缓存", "删除缓存文件", "清清缓存",
            "清理一下缓存吧", "清除手机垃圾。", "清除手机垃圾！",
            "现在清理垃圾", "马上清缓存", "我想清理垃圾",
            "别忘了清理垃圾", "能不能帮我清理垃圾",
            "清空缓存", "把垃圾全删了", "特别清理一下垃圾"))
            assertEquals(s, StorageIntent.CLEAN, storageIntent(s))
    }

    @Test fun scanPhrases() {
        for (s in listOf("扫描手机文件", "扫描存储", "存储概览",
            "看看手机里有什么大文件", "查询垃圾文件有多少",
            "检查一下缓存占多少", "大文件排行",
            // 穷尽补：只扫描不删
            "手机文件概览", "哪些文件占空间", "看看垃圾有多少",
            "查一下存储", "分析一下存储空间", "统计一下大文件",
            "扫描一下手机", "扫描手机", "看看手机文件",
            "检查手机存储", "最近垃圾有多少", "缓存占多少",
            "查询最近的垃圾文件", "扫描垃圾文件",
            "看看缓存占多少", "大文件有哪些"))
            assertEquals(s, StorageIntent.SCAN, storageIntent(s))
    }

    @Test fun notStoragePhrases() {
        for (s in listOf("删除文件 报告.pdf", "找文件 报告",
            "不要清理垃圾", "清除手机垃圾吗", "怎么清理垃圾",
            "删除下载目录全部apk", "今天天气怎么样",
            // 否定不触发（扫描也算）
            "别清理垃圾", "别清缓存", "别扫描手机文件",
            "不用清理垃圾", "不用扫描手机文件", "不用清缓存",
            "取消清理垃圾", "先不清理垃圾", "不清理垃圾",
            "不扫描手机文件", "不想清理垃圾", "禁止清理垃圾",
            "没让你清理垃圾", "谁让你清理垃圾", "不要扫描",
            "别删垃圾",
            // 疑问/讨论不触发，不许真删
            "清理垃圾吗？", "扫描手机文件吗", "清缓存吗",
            "如何清理缓存", "为什么要清理垃圾", "清理垃圾教程",
            "清理垃圾的原理", "清理缓存会不会删照片",
            "是否要清理垃圾", "是不是该清理缓存",
            "能不能清理垃圾", "清理垃圾有什么用",
            "清理缓存安全吗", "扫描手机文件会删东西吗",
            "清理垃圾的方法", "垃圾清理软件哪个好",
            // 打开/下载清理软件、已清理陈述、先备份顺序
            "打开手机清理大师", "打开清理垃圾软件",
            "下载清理垃圾应用", "删除清理垃圾软件",
            "我刚清理了垃圾", "昨天清理了缓存",
            "已经清理过垃圾了", "清理垃圾前先备份",
            "先备份再清理垃圾",
            // 点名具体东西/别的清理对象不顶替
            "删除缓存的照片", "清理垃圾短信", "清理桌面",
            "清除聊天记录", "清理相册", "扫描二维码",
            "扫描文件发给张三", "检查一下手机电量",
            "看看最近的照片", "清单里的垃圾"))
            assertEquals(s, StorageIntent.NONE, storageIntent(s))
    }

    @Test fun sentenceKeywordGuard() {
        assertTrue(looksLikeSentenceKeyword("查询一下最近产生的垃圾然后"))
        assertTrue(looksLikeSentenceKeyword("扫描手机文件"))
        assertFalse(looksLikeSentenceKeyword("报告"))
        assertFalse(looksLikeSentenceKeyword("找一下报告"))
    }

    @Test fun bucketsAndSafeJunk() {
        val now = 1_800_000_000_000L
        val files = listOf(
            FileMeta("a.tmp", "/sdcard/Download/a.tmp", 100, now - 1000),
            FileMeta("b.bin", "/sdcard/Android/cache/b.bin", 200, now),
            FileMeta("empty.txt", "/sdcard/Download/empty.txt", 0, now),
            FileMeta("big.mp4", "/sdcard/Movies/big.mp4",
                200L * 1024 * 1024, now - 30L * 24 * 3600 * 1000),
            FileMeta("new.jpg", "/sdcard/DCIM/new.jpg", 500, now),
            FileMeta("down.part", "/sdcard/Download/down.part", 300, now),
            FileMeta("old.part", "/sdcard/Download/old.part", 300,
                now - 2 * 3600_000L))
        val b = bucketize(files, now)
        // 期望是 3 不是 4：安全项只有 a.tmp、cache 里的 b.bin、
        // 旧 .part；刚下的 down.part 明说不碰（下面 assertFalse
        // 锁着），原期望把不碰的也算进去是算术错，代码没错。
        assertEquals(3, b.cacheTemp.size)
        assertEquals(setOf("a.tmp", "b.bin", "old.part"),
            b.cacheTemp.map { it.name }.toSet())
        assertEquals(1, b.empty.size)
        assertEquals(1, b.large.size)
        assertTrue(b.recent.any { it.name == "new.jpg" })
        assertFalse(isSafeJunk(files[5], now))
        assertTrue(isSafeJunk(files[6], now))
        assertFalse(isSafeJunk(files[3], now))
    }

    @Test fun bucketBoundaries() {
        val now = 1_800_000_000_000L
        val hour = 3600_000L
        val day = 24 * hour
        // 未完成下载恰好 1 小时：不再算「正在下」，可清；
        // 差 1 毫秒仍不碰
        assertTrue(isSafeJunk(FileMeta("x.part",
            "/sdcard/Download/x.part", 1, now - hour), now))
        assertFalse(isSafeJunk(FileMeta("x.part",
            "/sdcard/Download/x.part", 1, now - hour + 1), now))
        assertFalse(isSafeJunk(FileMeta("x.crdownload",
            "/sdcard/Download/x.crdownload", 1, now), now))
        assertTrue(isSafeJunk(FileMeta("x.crdownload",
            "/sdcard/Download/x.crdownload", 1, now - 2 * hour), now))
        // .download 后缀本身不算临时：旧的也不自动删
        assertFalse(isSafeJunk(FileMeta("x.download",
            "/sdcard/Download/x.download", 1, now - 30 * day), now))
        // 缓存目录里的普通文件算；普通目录普通文件不算；
        // 路径里有 cache 字样但不是目录段不算
        assertTrue(isSafeJunk(FileMeta("a.jpg",
            "/sdcard/app/cache/a.jpg", 1, now), now))
        assertTrue(isSafeJunk(FileMeta("a.jpg",
            "/sdcard/app/code_cache/a.jpg", 1, now), now))
        assertFalse(isSafeJunk(FileMeta("cache.jpg",
            "/sdcard/DCIM/cache.jpg", 1, now), now))
        assertFalse(isSafeJunk(FileMeta("a.jpg",
            "/sdcard/cachebackup/a.jpg", 1, now), now))
        // 空文件进空桶不进缓存桶（清理时两桶都删，不重不漏）；
        // 大文件恰好 100MB 进大桶；最近恰好 7 天进、超 1 毫秒不进；
        // 未来时间不算最近
        val files = listOf(
            FileMeta("e.tmp", "/sdcard/cache/e.tmp", 0, now),
            FileMeta("big.bin", "/sdcard/Download/big.bin",
                100L * 1024 * 1024, now - 7 * day),
            FileMeta("old.jpg", "/sdcard/DCIM/old.jpg", 10,
                now - 7 * day - 1),
            FileMeta("future.jpg", "/sdcard/DCIM/future.jpg", 10,
                now + day))
        val b = bucketize(files, now)
        assertEquals(listOf("e.tmp"), b.empty.map { it.name })
        assertTrue(b.cacheTemp.isEmpty())
        assertEquals(listOf("big.bin"), b.large.map { it.name })
        assertEquals(setOf("e.tmp", "big.bin"),
            b.recent.map { it.name }.toSet())
        assertEquals(4, b.totalCount)
        assertEquals(100L * 1024 * 1024 + 20, b.totalBytes)
    }
}
