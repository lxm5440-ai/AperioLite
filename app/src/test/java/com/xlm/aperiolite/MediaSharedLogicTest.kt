package com.xlm.aperiolite

import com.xlm.aperiolite.tools.AttachedImageHolder
import com.xlm.aperiolite.tools.AttachedVideoHolder
import com.xlm.aperiolite.tools.FreshAttachmentHolder
import com.xlm.aperiolite.tools.MediaFileKeyword
import com.xlm.aperiolite.tools.VideoWatermarkLogic
import com.xlm.aperiolite.tools.WatermarkLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 修图/视频共用纯逻辑抽取（2026-12-23 瘦身攒批）等价性：
 * 文件名拆解两边差异（扩展名/前缀词表）不抹平，附件暂存
 * 一次性/过期/兜底名与原两份实现一致。
 */
class MediaSharedLogicTest {

    @Test fun fileKeywordKeepsPerToolDifferences() {
        // 图片入口认图片扩展名、剥「这张/照片」；视频入口不认 jpg
        assertEquals("海边.jpg",
            WatermarkLogic.fileKeyword("去掉这张海边.jpg的水印"))
        assertEquals("",
            VideoWatermarkLogic.fileKeyword("去掉这张海边.jpg的水印"))
        // 视频入口认视频扩展名、剥「这条/视频」；图片入口不认 mp4
        assertEquals("海边.mp4",
            VideoWatermarkLogic.fileKeyword("去掉这条海边.mp4的水印"))
        assertEquals("",
            WatermarkLogic.fileKeyword("去掉这条海边.mp4的水印"))
        // 无扩展名不猜
        assertEquals("", WatermarkLogic.fileKeyword("去掉海边那张的水印"))
        assertEquals("", VideoWatermarkLogic.fileKeyword("视频去水印"))
    }

    @Test fun extractStripsRepeatedPrefixesButNotShortNames() {
        val regex = Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.jpg")
        // 反复剥：帮我把→去掉→这张 逐层剥完只留文件名
        assertEquals("海边日落.jpg", MediaFileKeyword.extract(
            "帮我把去掉这张海边日落.jpg处理一下", regex,
            listOf("帮我把", "去掉", "这张")))
        // 剥完剩太短就不剥，短文件名不剥坏
        assertEquals("把.jpg", MediaFileKeyword.extract(
            "把.jpg", regex, listOf("把")))
    }

    @Test fun freshHolderConsumeOnceExpiryAndFallback() {
        val h = FreshAttachmentHolder("兜底名")
        assertFalse(h.hasFresh(1_000L))
        assertNull(h.consume(1_000L))
        h.set("content://x/1", "", now = 1_000L)
        assertTrue(h.hasFresh(1_000L + 5 * 60_000L))
        assertFalse(h.hasFresh(1_000L + 5 * 60_000L + 1))
        // 名字空白用兜底名；取走即清，第二次为 null
        assertEquals("content://x/1" to "兜底名",
            h.consume(1_000L + 5 * 60_000L))
        assertNull(h.consume(1_000L))
        // 过期消费返回 null 且已清空
        h.set("content://x/2", "b.mp4", now = 1_000L)
        assertNull(h.consume(1_000L + 5 * 60_000L + 1))
        assertFalse(h.hasFresh(1_000L))
        // clear 后无新鲜附件
        h.set("content://x/3", "c.mp4", now = 1_000L)
        h.clear()
        assertFalse(h.hasFresh(1_000L))
    }

    @Test fun imageAndVideoHoldersStayIndependent() {
        AttachedImageHolder.set("data:image/jpeg;base64,AAAA", "")
        AttachedVideoHolder.set("content://media/video/9", "")
        assertEquals("刚发的照片",
            AttachedImageHolder.consume()?.second)
        // 图片取走不影响视频暂存，兜底名各用各的
        assertTrue(AttachedVideoHolder.hasFresh())
        assertEquals("刚附的视频",
            AttachedVideoHolder.consume()?.second)
        assertNull(AttachedImageHolder.consume())
        assertNull(AttachedVideoHolder.consume())
    }
}
