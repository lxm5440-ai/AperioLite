package com.xlm.aperiolite

import com.xlm.aperiolite.plugin.MarketEntry
import com.xlm.aperiolite.plugin.MarketInstallDecision
import com.xlm.aperiolite.plugin.PluginMarketCatalog
import com.xlm.aperiolite.plugin.PluginMarketGuard
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 插件市场：验签、路径穿越、不静默装。 */
class PluginMarketTest {

    private fun zipOf(vararg names: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            names.forEach { n ->
                zip.putNextEntry(ZipEntry(n))
                zip.write("x".toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun catalogSearchAndBuiltin() {
        assertTrue(PluginMarketCatalog.search("改图")
            .any { it.builtinPackId == "imageedit" })
        val e = PluginMarketCatalog.entries
            .first { it.builtinPackId == "videostudio" }
        val d = PluginMarketGuard.verifyDownload(e, ByteArray(0))
        assertTrue(d is MarketInstallDecision.EnableBuiltin)
    }

    @Test
    fun shaMismatchRejected() {
        val bytes = zipOf("main.js")
        val e = MarketEntry("x", "x", "", "1.0.0",
            downloadUrl = "https://example.com/x.toolpkg",
            sha256 = "0".repeat(64))
        val d = PluginMarketGuard.checkPackage(e, bytes)
        assertTrue(d is MarketInstallDecision.Rejected)
    }

    @Test
    fun noChecksumRejected() {
        val e = MarketEntry("x", "x", "", "1.0.0",
            downloadUrl = "https://example.com/x.toolpkg")
        val d = PluginMarketGuard.checkPackage(e, zipOf("main.js"))
        assertTrue(d is MarketInstallDecision.Rejected)
    }

    @Test
    fun zipSlipBlocked() {
        val bytes = zipOf("../evil.js")
        val e = MarketEntry("x", "x", "", "1.0.0",
            sha256 = PluginMarketGuard.sha256Hex(bytes))
        val d = PluginMarketGuard.checkPackage(e, bytes)
        assertTrue(d is MarketInstallDecision.Rejected)
        assertEquals("../evil.js",
            PluginMarketGuard.firstUnsafeZipEntry(bytes))
        assertTrue(PluginMarketGuard
            .isUnsafeEntryName("/abs/path.js"))
        assertTrue(PluginMarketGuard
            .isUnsafeEntryName("C:\\evil.js"))
        assertTrue(!PluginMarketGuard
            .isUnsafeEntryName("packages/main.js"))
    }

    @Test
    fun goodPackageNeedsConfirmNotSilent() {
        val bytes = zipOf("manifest.json", "main.js")
        val e = MarketEntry("x", "x", "", "1.0.0",
            sha256 = PluginMarketGuard.sha256Hex(bytes))
        val d = PluginMarketGuard.checkPackage(e, bytes)
        assertTrue(d is MarketInstallDecision.NeedsConfirm)
    }
}
