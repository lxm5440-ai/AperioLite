package com.xlm.aperiolite.core

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/**
* 聊天添加文件时在本机提取可读文字。
*
* 以前普通聊天点「文件」只认少数文本扩展名，选完立刻分析；
* docx/xlsx/pptx、没扩展名的文本、国产 GBK 文本很容易被一句
* 「不是文本文件」挡回去，看起来就是无法添加文件。
* 这里不依赖扩展名硬判：先按内容识别文本，再解 Office/EPUB/zip
* 这类 zip 容器里的 XML 文字。提取不到就返回 null，宿主把原文件
* 作为待发附件保留并明说去向，不假装模型已经读过。
*/
object FileTextExtractor {
/** 与大文件分段上限对齐：40 段 × 30000 字，超出明说截断。 */
const val MAX_TEXT_CHARS = 1_200_000
private const val MAX_ZIP_ENTRIES = 500
private const val MAX_ENTRY_BYTES = 8 * 1024 * 1024

data class Result(val text: String, val truncated: Boolean = false)

fun extract(name: String, mime: String?, bytes: ByteArray): Result? {
if (bytes.isEmpty()) return Result("")
val ext = name.substringAfterLast('.', "").lowercase()
val lowerMime = mime.orEmpty().lowercase()
val zipped = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() &&
bytes[1] == 'K'.code.toByte()
if (zipped || ext in zipExts ||
lowerMime.contains("officedocument") ||
lowerMime.contains("opendocument") ||
lowerMime.contains("epub") || lowerMime.contains("zip")) {
extractZipContainer(name, ext, bytes)?.let { return cap(it)}
// 扩展名像 zip 容器但解不出文字：不当文本硬塞给模型
if (zipped) return null
}
decodeText(bytes, force = LargeFileSegmenter.looksLikeText(name, mime))
?.let { return cap(it)}
return null
}

private val zipExts = setOf(
"docx", "xlsx", "pptx", "odt", "ods", "odp", "epub", "zip")

private fun cap(text: String): Result =
if (text.length <= MAX_TEXT_CHARS) Result(text)
else Result(
text.take(MAX_TEXT_CHARS) +
"\n\n（文件文字太长，以上只取前 $MAX_TEXT_CHARS 字）",
truncated = true)

/**
* 解码文本。force 时（扩展名/MIME 已像文本）容忍少量坏字节；
* 不 force 时靠内容嗅探：UTF-8 严格解得开、或 GB18030 解开后
* 控制字符占比低，才算文本，二进制不会误判进来。
*/
fun decodeText(bytes: ByteArray, force: Boolean = false): String? {
if (bytes.isEmpty()) return ""
// UTF-16 BOM（Windows 记事本另存常见）
if (bytes.size >= 2 &&
((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
(bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))) {
val text = String(bytes, Charsets.UTF_16)
return if (looksReadable(text)) text else null
}
val body = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
bytes.copyOfRange(3, bytes.size) else bytes
val utf8 = try {
Charsets.UTF_8.newDecoder()
.onMalformedInput(CodingErrorAction.REPORT)
.onUnmappableCharacter(CodingErrorAction.REPORT)
.decode(ByteBuffer.wrap(body)).toString()
} catch (_: Exception) {
null
}
if (utf8!= null && (force || looksReadable(utf8))) return utf8
val gb = try {
String(body, charset("GB18030"))
} catch (_: Exception) {
return null
}
return if (looksReadable(gb)) gb else null
}

private fun looksReadable(text: String): Boolean {
if (text.isEmpty()) return true
val sample = text.take(8192)
var bad = 0
for (c in sample) {
if (c == '\u0000' || c == '\uFFFD' ||
(c.code < 0x20 && c!in "\n\r\t") ||
c.code in 0x7F..0x9F) bad++
}
// 二进制硬解 GB18030 会冒出大量替换/控制字符；正常文本几乎没有
return bad * 50 < sample.length
}

private data class Entry(val path: String, val bytes: ByteArray)

private fun readEntries(bytes: ByteArray): List<Entry>? {
val out = mutableListOf<Entry>()
var totalBytes = 0L
return try {
ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
while (true) {
val e = zip.nextEntry?: break
if (out.size >= MAX_ZIP_ENTRIES) break
if (!e.isDirectory) {
val data = readLimited(zip, MAX_ENTRY_BYTES)
// 总量封顶：500 条目×8MB 以前能攒到数 GB 直接 OOM
if (data!= null) {
totalBytes += data.size
if (totalBytes > 32L * 1024 * 1024) return out.ifEmpty { null }
out += Entry(
e.name.replace('\\', '/').removePrefix("./"), data)
}
}
zip.closeEntry()
}
}
out.ifEmpty { null}
} catch (_: Exception) {
null
}
}

private fun readLimited(zip: ZipInputStream, limit: Int): ByteArray? {
val out = java.io.ByteArrayOutputStream()
val buf = ByteArray(32 * 1024)
while (true) {
val n = zip.read(buf)
if (n < 0) break
if (out.size() + n > limit) return null
out.write(buf, 0, n)
}
return out.toByteArray()
}

private fun extractZipContainer(
name: String, ext: String, bytes: ByteArray
): String? {
val entries = readEntries(bytes)?: return null
val byPath = entries.associateBy { it.path.lowercase()}
fun xml(path: String): String? =
byPath[path]?.let { decodeText(it.bytes, force = true)}

// Word：正文 + 页眉页脚/脚注/批注，按段落还原换行
xml("word/document.xml")?.let { main ->
val parts = mutableListOf(wordText(main))
entries.filter {
val p = it.path.lowercase()
p.startsWith("word/header") || p.startsWith("word/footer") ||
p == "word/footnotes.xml" || p == "word/comments.xml"
}.sortedBy { it.path}.forEach { e ->
decodeText(e.bytes, force = true)?.let { parts += wordText(it)}
}
return parts.filter { it.isNotBlank()}.joinToString("\n\n")
.ifBlank { null}
}
// Excel：共享字符串 + 每张表按行拼单元格（数字也带上）
if (byPath.keys.any { it.startsWith("xl/worksheets/")}) {
val shared = xml("xl/sharedstrings.xml")?.let { sharedStrings(it)}
?: emptyList()
val sheets = entries.filter {
val p = it.path.lowercase()
p.startsWith("xl/worksheets/") && p.endsWith(".xml")
}.sortedBy { it.path}
val text = sheets.mapNotNull { e ->
decodeText(e.bytes, force = true)?.let { sheetText(it, shared)}
}.filter { it.isNotBlank()}.joinToString("\n\n")
return text.ifBlank { null}
}
// PowerPoint：按幻灯片顺序取文字
val slides = entries.filter {
val p = it.path.lowercase()
p.startsWith("ppt/slides/slide") && p.endsWith(".xml")
}.sortedBy { slideNo(it.path)}
if (slides.isNotEmpty()) {
val text = slides.mapIndexedNotNull { i, e ->
decodeText(e.bytes, force = true)?.let {
val t = xmlTextNodes(it, "a:t")
if (t.isBlank()) null else "第 ${i + 1} 页：\n$t"
}
}.joinToString("\n\n")
return text.ifBlank { null}
}
// OpenDocument（odt/ods/odp）：content.xml 去标签保段落/行
xml("content.xml")?.let { return genericXmlText(it).ifBlank { null}}
// EPUB / 普通 zip：先列目录，再抽里面的文本文件
val listing = entries.take(200).joinToString("\n") { "· " + it.path}
val texts = mutableListOf<String>()
var chars = 0
for (e in entries.sortedBy { it.path}) {
if (chars >= MAX_TEXT_CHARS) break
val p = e.path.lowercase()
val entryExt = p.substringAfterLast('.', "")
val isMarkup = entryExt in setOf("xhtml", "html", "htm", "xml")
if (!isMarkup &&
!LargeFileSegmenter.looksLikeText(e.path, null)) continue
val raw = decodeText(e.bytes, force = isMarkup)?: continue
val t = if (isMarkup) genericXmlText(raw) else raw
if (t.isBlank()) continue
texts += "\n" + t
chars += t.length
}
if (texts.isEmpty()) {
// zip 里全是二进制：把目录给模型也比直接拒绝强，
// 但要明说没读到正文，不冒充读过
return if (ext == "zip")
"压缩包「$name」里没有可读文本文件，目录如下：\n$listing"
else null
}
return "压缩包「$name」目录：\n$listing\n\n" +
texts.joinToString("\n\n")
}

private fun slideNo(path: String): Int =
Regex("slide(\\d+)\\.xml$").find(path.lowercase())
?.groupValues?.get(1)?.toIntOrNull()?: Int.MAX_VALUE

/** Word XML：段落/表格行换行，制表符保留，文字节点拼接。 */
private fun wordText(xml: String): String {
var s = xml
.replace(Regex("<w:tab[^>]*/>"), "\t")
.replace(Regex("<w:br[^>]*/>"), "\n")
.replace("</w:p>", "\n")
.replace("</w:tr>", "\n")
.replace("</w:tc>", "\t")
s = Regex("<w:t(?:\\s[^>]*)?>(.*?)</w:t>", RegexOption.DOT_MATCHES_ALL)
.replace(s) { unescapeXml(it.groupValues[1])}
// 还剩的标签（书签/属性等）清掉，只留文字和已还原的换行
s = s.replace(Regex("<[^>]+>"), "")
return tidyLines(s)
}

private fun sharedStrings(xml: String): List<String> =
Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL)
.findAll(xml).map { si ->
Regex("<t(?:\\s[^>]*)?>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
.findAll(si.groupValues[1])
.joinToString("") { unescapeXml(it.groupValues[1])}
}.toList()

private fun sheetText(xml: String, shared: List<String>): String {
val rows = mutableListOf<String>()
Regex("<row\\b[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
.findAll(xml).forEach { row ->
val cells = mutableListOf<String>()
Regex("<c\\b([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
.findAll(row.groupValues[1]).forEach { cell ->
val attrs = cell.groupValues[1]
val inner = cell.groupValues[2]
val type = Regex("t=\"([^\"]+)\"")
.find(attrs)?.groupValues?.get(1)
val v = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL)
.find(inner)?.groupValues?.get(1)
val value = when (type) {
"s" -> v?.toIntOrNull()?.let { shared.getOrNull(it)}
"inlineStr", "str" ->
Regex("<t(?:\\s[^>]*)?>(.*?)</t>",
RegexOption.DOT_MATCHES_ALL)
.findAll(inner)
.joinToString("") {
unescapeXml(it.groupValues[1])
}.ifBlank { v}
else -> v
}
if (!value.isNullOrBlank()) {
cells += unescapeXml(value).trim()
}
}
if (cells.isNotEmpty()) rows += cells.joinToString("\t")
}
return rows.joinToString("\n")
}

private fun xmlTextNodes(xml: String, tag: String): String {
val paragraphs = Regex(
"<a:p>(.*?)</a:p>", RegexOption.DOT_MATCHES_ALL)
.findAll(xml).map { p ->
Regex("<$tag(?:\\s[^>]*)?>(.*?)</$tag>",
RegexOption.DOT_MATCHES_ALL)
.findAll(p.groupValues[1])
.joinToString("") { unescapeXml(it.groupValues[1])}
}.filter { it.isNotBlank()}.toList()
if (paragraphs.isNotEmpty()) return paragraphs.joinToString("\n")
return Regex("<$tag(?:\\s[^>]*)?>(.*?)</$tag>",
RegexOption.DOT_MATCHES_ALL)
.findAll(xml)
.joinToString("\n") { unescapeXml(it.groupValues[1])}
}

/** 通用 XML/HTML：块级标签换行、去脚本样式、去标签、解实体。 */
private fun genericXmlText(xml: String): String {
var s = xml
.replace(Regex("(?is)<script.*?</script>"), " ")
.replace(Regex("(?is)<style.*?</style>"), " ")
.replace(Regex("(?i)<br[^>]*>"), "\n")
.replace(Regex("(?i)</(p|div|li|tr|h[1-6]|text:p|table:table-row)>"), "\n")
.replace(Regex("(?i)</(td|th|table:table-cell)>"), "\t")
s = s.replace(Regex("<[^>]+>"), "")
return tidyLines(unescapeXml(s))
}

private fun tidyLines(s: String): String =
s.lines().map { it.trimEnd()}
.joinToString("\n")
.replace(Regex("\n{3,}"), "\n\n").trim()

fun unescapeXml(s: String): String {
var out = s
.replace("&lt;", "<").replace("&gt;", ">")
.replace("&quot;", "\"").replace("&apos;", "'")
.replace("&nbsp;", " ")
out = Regex("&#x([0-9a-fA-F]+);").replace(out) {
it.groupValues[1].toIntOrNull(16)?.let { n ->
runCatching { String(Character.toChars(n))}.getOrNull()
}?: it.value
}
out = Regex("&#(\\d+);").replace(out) {
it.groupValues[1].toIntOrNull()?.let { n ->
runCatching { String(Character.toChars(n))}.getOrNull()
}?: it.value
}
return out.replace("&amp;", "&")
}
}
