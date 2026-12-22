package com.xlm.aperiolite

import com.xlm.aperiolite.tools.CodePluginStore
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 自核查好用批：旧版高级包子包兼容、导入不看后缀。 */
class AuditUsabilityTest {
    private fun zipOf(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun advancedSubpackageImportsAsPlugin() {
        val bytes = zipOf(mapOf(
            "manifest.json" to """{"toolpkg_id":"com.example.old",""" +
                """"display_name":{"zh":"旧版插件"},"version":"1.0.0",""" +
                """"main":"main.js","subpackages":[{"entry":"packages/sub.js","id":"sub"}]}""",
            "main.js" to "exports.registerToolPkg = function () { return true; };",
            "packages/sub.js" to
                "async function do_thing(params) { return { ok: true, message: '办好了' }; }\n" +
                "exports.do_thing = do_thing;"
        ))
        val (plugin, err) = CodePluginStore.parseImported("old.bin", bytes)
        assertNotNull("子包应能导入: $err", plugin)
        assertTrue(plugin!!.code.contains("exports.run"))
        assertTrue(plugin.code.contains("do_thing"))
    }

    @Test
    fun renamedScriptStillImports() {
        val code = "// @name 测试脚本\n" +
            "exports.run = function (params, host) { return '好'; };"
        val (plugin, err) = CodePluginStore.parseImported(
            "download.bin", code.toByteArray(Charsets.UTF_8))
        assertNotNull("改后缀脚本应能导入: $err", plugin)
        // 没声明且无敏感调用：自动补 none，不让用户改代码头
        assertTrue(plugin!!.code.startsWith("// @permissions none"))
    }

    @Test
    fun undeclaredSensitiveCallStillRejected() {
        val code = "// @name 联网脚本\n" +
            "exports.run = function (params, host) { return host.httpGet('https://example.com'); };"
        val (plugin, err) = CodePluginStore.parseImported(
            "net.js", code.toByteArray(Charsets.UTF_8))
        assertTrue("敏感调用没声明应拦: $plugin", plugin == null)
        assertTrue(err.contains("要紧能力"))
    }

    @Test
    fun undeclaredLogOnlyAutoDeclared() {
        val code = "// @name 日志脚本\n" +
            "exports.run = function (params, host) { host.log('hi'); return '好'; };"
        val (plugin, err) = CodePluginStore.parseImported(
            "log.js", code.toByteArray(Charsets.UTF_8))
        assertNotNull("只写日志应自动补声明导入: $err", plugin)
        assertTrue(plugin!!.code.startsWith("// @permissions log"))
    }
}
