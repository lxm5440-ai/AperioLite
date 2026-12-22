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
            "手机清理", "腾点空间清理垃圾"))
            assertEquals(s, StorageIntent.CLEAN, storageIntent(s))
    }

    @Test fun scanPhrases() {
        for (s in listOf("扫描手机文件", "扫描存储", "存储概览",
            "看看手机里有什么大文件", "查询垃圾文件有多少",
            "检查一下缓存占多少", "大文件排行"))
            assertEquals(s, StorageIntent.SCAN, storageIntent(s))
    }

    @Test fun notStoragePhrases() {
        for (s in listOf("删除文件 报告.pdf", "找文件 报告",
            "不要清理垃圾", "清除手机垃圾吗", "怎么清理垃圾",
            "删除下载目录全部apk", "今天天气怎么样"))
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
        assertEquals(4, b.cacheTemp.size)
        assertEquals(1, b.empty.size)
        assertEquals(1, b.large.size)
        assertTrue(b.recent.any { it.name == "new.jpg" })
        assertFalse(isSafeJunk(files[5], now))
        assertTrue(isSafeJunk(files[6], now))
        assertFalse(isSafeJunk(files[3], now))
    }
}
