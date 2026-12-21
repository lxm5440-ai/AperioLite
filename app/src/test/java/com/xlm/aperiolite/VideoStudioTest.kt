package com.xlm.aperiolite

import com.xlm.aperiolite.tools.VideoStudioLogic
import com.xlm.aperiolite.tools.VideoStudioTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 视频工坊纯逻辑：剧本/偏移/路径解析与工具注册形状。 */
class VideoStudioTest {

    @Test
    fun parseScriptSegments() {
        val segs = VideoStudioLogic.parseScript(
            "制作视频\n画面：城墙少女望远方 | 青槐：李扶摇！\n" +
                "白知寒：剑胚啊！\n远处剑光飞来")
        assertEquals(3, segs.size)
        assertEquals("城墙少女望远方", segs[0].scene)
        assertEquals("青槐", segs[0].speaker)
        assertEquals("李扶摇！", segs[0].line)
        assertEquals("剑胚啊！", segs[1].line)
        assertEquals("剑胚啊！", segs[1].scene)
        assertEquals("远处剑光飞来", segs[2].scene)
        assertEquals("", segs[2].line)
    }

    @Test
    fun parseOffset() {
        assertEquals(-300L,
            VideoStudioLogic.parseOffsetMs("声音提前300毫秒"))
        assertEquals(500L,
            VideoStudioLogic.parseOffsetMs("延后0.5秒"))
        assertEquals(-200L,
            VideoStudioLogic.parseOffsetMs("偏移-200ms"))
        assertEquals(0L, VideoStudioLogic.parseOffsetMs("对齐一下"))
    }

    @Test
    fun parsePathsAndTools() {
        val paths = VideoStudioLogic.parsePaths(
            "拼接视频 /storage/emulated/0/a.mp4 /storage/emulated/0/b.mp4")
        assertEquals(2, paths.size)
        val names = VideoStudioTools.tools().map { it.nameEn }
        assertEquals(
            listOf("video_make", "video_dub", "video_align",
                "video_concat", "video_lipsync"), names)
        assertTrue(VideoStudioTools.packs()[0].first.id == "videostudio")
        assertTrue(VideoStudioLogic.estimateSeconds("李扶摇！") >= 2)
    }
}
