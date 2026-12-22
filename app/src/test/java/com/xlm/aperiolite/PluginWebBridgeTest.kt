package com.xlm.aperiolite

import com.xlm.aperiolite.plugin.PluginMarketCatalog
import com.xlm.aperiolite.plugin.PluginWebBridge
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 界面插件桥白名单/路径穿越 + 市场索引解析。 */
class PluginWebBridgeTest {

    @Test
    fun whitelistOnly() {
        assertTrue(PluginWebBridge.isToolAllowed(
            "search", setOf("search")))
        assertFalse(PluginWebBridge.isToolAllowed(
            "delete_files", setOf("search")))
        assertFalse(PluginWebBridge.isToolAllowed(
            " search ", setOf("other")))
    }

    @Test
    fun entryTraversalBlocked() {
        val dir = java.nio.file.Files.createTempDirectory("pluginbridge").toFile()
        try {
            File(dir, "index.html").writeText("<html></html>")
            assertTrue(PluginWebBridge
                .isEntryInside(dir, "index.html"))
            assertFalse(PluginWebBridge
                .isEntryInside(dir, "../secret.html"))
            assertFalse(PluginWebBridge
                .isEntryInside(dir, "missing.html"))
            assertFalse(PluginWebBridge
                .isEntryInside(dir, ""))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun marketIndexParseFiltersBad() {
        val json = """{"plugins":[
          {"id":"ok","name":"好插件","version":"1.0",
           "downloadUrl":"https://example.com/ok.zip",
           "sha256":"${"a".repeat(64)}","description":"s"},
          {"id":"http",
           "downloadUrl":"http://example.com/x.zip",
           "sha256":"${"b".repeat(64)}"},
          {"id":"bad sha",
           "downloadUrl":"https://example.com/x.zip",
           "sha256":"xyz"},
          {"id":"nosha",
           "downloadUrl":"https://example.com/x.zip"}
        ]}"""
        val list = PluginMarketCatalog.parseIndex(json)
        assertEquals(1, list.size)
        assertEquals("ok", list.first().id)
        assertTrue(PluginMarketCatalog.parseIndex("坏")
            .isEmpty())
    }
}
