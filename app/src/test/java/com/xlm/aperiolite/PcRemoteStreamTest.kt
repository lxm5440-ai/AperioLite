package com.xlm.aperiolite

import com.xlm.aperiolite.core.PcRelay
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * 手机端复用 PC 端实时远程桌面协议（/screen/meta、/screen/stream、/input）回归测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PcRemoteStreamTest {

    @Test
    fun parseMjpegFramesExtractsAllParts() {
        val f1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        val f2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 8, 7, 6, 5, 0xFF.toByte(), 0xD9.toByte())
        val out = java.io.ByteArrayOutputStream()
        fun writeFrame(bytes: ByteArray) {
            out.write("--ap2frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\n\r\n"
                .toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        writeFrame(f1)
        writeFrame(f2)
        out.write("--ap2frame--\r\n".toByteArray(Charsets.US_ASCII))

        val frames = mutableListOf<ByteArray>()
        val count = PcRelay.parseMjpegFrames(ByteArrayInputStream(out.toByteArray())) {
            frames += it
        }
        assertEquals(2, count)
        assertArrayEquals(f1, frames[0])
        assertArrayEquals(f2, frames[1])
    }

    @Test
    fun buildClickInputClampsNormalizedCoordinates() {
        val ev = PcRelay.buildClickInput(-0.2, 1.4, button = "right", doubleClick = true)
        assertEquals("click", ev.getString("type"))
        assertEquals(0.0, ev.getDouble("x"), 0.0001)
        assertEquals(1.0, ev.getDouble("y"), 0.0001)
        assertEquals("right", ev.getString("button"))
        assertEquals(true, ev.getBoolean("double"))
    }
}
