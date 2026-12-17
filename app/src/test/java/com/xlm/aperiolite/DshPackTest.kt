package com.xlm.aperiolite

import com.xlm.aperiolite.tools.DshLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DshPackTest {
    @Test fun archiveInspectCountsAndReflection() {
        val f = File.createTempFile("dsh", ".jar")
        try {
            ZipOutputStream(f.outputStream()).use { zip ->
                fun add(name: String, body: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(body.toByteArray(Charsets.ISO_8859_1))
                    zip.closeEntry()
                }
                add("META-INF/MANIFEST.MF", "Main-Class: com.example.Main\n")
                add("com/example/Main.class", "hello")
                add("com/example/Loader.class", "java/lang/reflect/Method")
                add("lib/arm64-v8a/libx.so", "so")
                add("classes.dex", "dex")
            }
            val i = DshLogic.inspectArchive(f)
            assertEquals(5, i.entries)
            assertEquals(2, i.classes)
            assertEquals(1, i.dex)
            assertEquals(1, i.nativeLibs)
            assertEquals("com.example.Main", i.mainClass)
            assertEquals(listOf("com.example.Loader"), i.reflectionClasses)
        } finally { f.delete() }
    }

    @Test fun encryptedShareRoundTripAndExpiry() {
        val now = 1_000_000L
        val json = DshLogic.encryptShare("你好分享", "abc123", now + 1000)
        assertEquals("你好分享", DshLogic.decryptShare(json, "abc123", now))
        try {
            DshLogic.decryptShare(json, "wrong", now); fail("错口令应失败")
        } catch (_: Exception) { }
        try {
            DshLogic.decryptShare(json, "abc123", now + 2000)
            fail("过期应失败")
        } catch (e: Exception) {
            assertTrue(e.message.orEmpty().contains("过期"))
        }
        assertEquals(0L, DshLogic.expireDays("永久有效"))
        assertEquals(30L, DshLogic.expireDays("有效期30天"))
        assertEquals(7L, DshLogic.expireDays("随便"))
    }

    @Test fun sshParseAndQuote() {
        val p = DshLogic.sshTarget("user@192.168.1.10:2222 uname -a")
        assertEquals("user@192.168.1.10:2222", p?.first)
        assertEquals("uname -a", p?.second)
        assertEquals("'a'\\''b'", DshLogic.shellQuote("a'b"))
    }
}
