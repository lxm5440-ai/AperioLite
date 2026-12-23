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
// 扫描条目总数（含目录/跳过的）：只数收下的条目时，
// 几十万条目/超大跳过条目能把解压 CPU 和时间吃光
private const val MAX_SCANNED_ENTRIES = 2000
// 解压扫描总量（含跳过的字节）：跳过的也要解压才能到下一条，
// 不封顶就是压缩炸弹的 CPU 入口
private const val MAX_SCANNED_BYTES = 64L * 1024 * 1024
private const val MAX_TOTAL_BYTES = 32L * 1024 * 1024

data class Result(val text: String, val truncated: Boolean = false)

// 正则全部预编译成常量：以前每行/每单元格/每段落现编译一遍，
// 大表格几万单元格就是几万次 Regex 编译，提取慢一大截。
private val HIDDEN_SLIDE_RE = Regex("<p:sld\\b[^>]*\\bshow=\"0\"")
private val RELATIONSHIP_RE = Regex("<Relationship\\b[^>]*>")
private val REL_ID_RE = Regex("\\bId=\"([^\"]+)\"")
private val REL_TARGET_RE = Regex("\\bTarget=\"([^\"]+)\"")
private val SHEET_TAG_RE = Regex("<sheet\\b[^>]*>")
private val SHEET_HIDDEN_RE = Regex("\\bstate=\"(hidden|veryHidden)\"")
private val SHEET_RID_RE = Regex("\\br:id=\"([^\"]+)\"")
private val SLIDE_NO_RE = Regex("slide(\\d+)\\.xml$")
private val WORD_RUN_RE = Regex("<w:r\\b[^>]*>(.*?)</w:r>",
    RegexOption.DOT_MATCHES_ALL)
private val WORD_HIDDEN_RE = Regex(
    "<w:(vanish|hidden)\\b|<w:color[^>]*w:val=\"(FFFFFF|ffffff)\"" +
        "|<w:sz[^>]*w:val=\"0\"")
private val WORD_TEXT_RE = Regex("<w:t(?:\\s[^>]*)?>(.*?)</w:t>",
    RegexOption.DOT_MATCHES_ALL)
private val WORD_TAB_RE = Regex("<w:tab[^>]*/>")
private val WORD_BR_RE = Regex("<w:br[^>]*/>")
private val ANY_TAG_RE = Regex("<[^>]+>")
private val SHARED_ITEM_RE = Regex("<si>(.*?)</si>",
    RegexOption.DOT_MATCHES_ALL)
private val TEXT_NODE_RE = Regex("<t(?:\\s[^>]*)?>(.*?)</t>",
    RegexOption.DOT_MATCHES_ALL)
private val SHEET_ROW_RE = Regex("<row\\b[^>]*>(.*?)</row>",
    RegexOption.DOT_MATCHES_ALL)
private val SHEET_CELL_RE = Regex("<c\\b([^>]*)>(.*?)</c>",
    RegexOption.DOT_MATCHES_ALL)
private val CELL_TYPE_RE = Regex("t=\"([^\"]+)\"")
private val CELL_VALUE_RE = Regex("<v>(.*?)</v>",
    RegexOption.DOT_MATCHES_ALL)
private val ROW_ATTRS_RE = Regex("^<row\\b([^>]*)>")
private val ROW_HIDDEN_RE = Regex("\\bhidden=\"(1|true)\"")
private val PPT_PARA_RE = Regex("<a:p>(.*?)</a:p>",
    RegexOption.DOT_MATCHES_ALL)
private val HIDDEN_ELEM_RE = Regex(
    "(?is)<(\\w+)\\b[^>]*(?:style=\"[^\"]*(?:display\\s*:\\s*none" +
        "|visibility\\s*:\\s*hidden|font-size\\s*:\\s*0" +
        "|color\\s*:\\s*(?:transparent|#fff(?:fff)?\\b))[^\"]*\"" +
        "|\\bhidden(?:\\s|=|>))[^>]*>(.*?)</\\1>")
private val WHITESPACE_RE = Regex("\\s+")
private val SCRIPT_RE = Regex("(?is)<script.*?</script>")
private val STYLE_RE = Regex("(?is)<style.*?</style>")
private val BR_RE = Regex("(?i)<br[^>]*>")
private val BLOCK_END_RE =
    Regex("(?i)</(p|div|li|tr|h[1-6]|text:p|table:table-row)>")
private val CELL_END_RE = Regex("(?i)</(td|th|table:table-cell)>")
private val BLANK_LINES_RE = Regex("\n{3,}")
private val HEX_ENTITY_RE = Regex("&#x([0-9a-fA-F]+);")
private val DEC_ENTITY_RE = Regex("&#(\\d+);")

/** 按标签名取文字节点正则，有界缓存（标签种类就那么几种）。 */
private val tagTextRes = object :
    LinkedHashMap<String, Regex>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, Regex>
    ): Boolean = size > 16
}
private fun tagTextRe(tag: String): Regex = synchronized(tagTextRes) {
    tagTextRes.getOrPut(tag) {
        Regex("<$tag(?:\\s[^>]*)?>(.*?)</$tag>",
            RegexOption.DOT_MATCHES_ALL)
    }
}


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
?.let { raw ->
// 纯 HTML 文件也走通用标注：隐藏元素包标记、去脚本样式，
// 不把源码原样喂模型（隐藏指令无标注混入正文）
val isHtml = ext in setOf("html", "htm", "xhtml") ||
lowerMime.contains("text/html")
return cap(if (isHtml) genericXmlText(raw) else raw)
}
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
} catch (apErr: Exception) { AppLog.swallowed("FileTextExtractor", apErr);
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
val seen = mutableSetOf<String>()
var totalBytes = 0L
var scannedBytes = 0L
var scannedEntries = 0
return try {
ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
while (true) {
val e = zip.nextEntry ?: break
// 条目总数/扫描总量封顶（含跳过的）：超了就停，用已读到的
if (++scannedEntries > MAX_SCANNED_ENTRIES) break
if (scannedBytes > MAX_SCANNED_BYTES) break
if (!e.isDirectory && out.size < MAX_ZIP_ENTRIES) {
val path = e.name.replace('\\', '/').removePrefix("./")
// 重名条目只认第一份：后面同名的可能是藏的假正文，
// associateBy 取最后一份会把真文档换掉
if (seen.add(path.lowercase())) {
val (data, scanned) = readLimitedCounted(zip, MAX_ENTRY_BYTES)
scannedBytes += scanned
if (data != null) {
totalBytes += data.size
if (totalBytes > MAX_TOTAL_BYTES) return out.ifEmpty { null }
out += Entry(path, data)
}
} else {
scannedBytes += drainCounted(zip, MAX_SCANNED_BYTES)
}
} else if (!e.isDirectory) {
scannedBytes += drainCounted(zip, MAX_SCANNED_BYTES)
}
zip.closeEntry()
}
}
out.ifEmpty { null }
} catch (_: Exception) {
null
}
}

/** 读条目（超限丢弃但继续数扫描字节，封顶后不再读）。 */
private fun readLimitedCounted(
zip: ZipInputStream, limit: Int
): Pair<ByteArray?, Long> {
val out = java.io.ByteArrayOutputStream()
val buf = ByteArray(32 * 1024)
var scanned = 0L
var over = false
while (true) {
val n = zip.read(buf)
if (n < 0) break
scanned += n
if (scanned > MAX_SCANNED_BYTES) break
if (!over) {
if (out.size() + n > limit) over = true
else out.write(buf, 0, n)
}
}
return (if (over) null else out.toByteArray()) to scanned
}

private fun drainCounted(zip: ZipInputStream, cap: Long): Long {
val buf = ByteArray(32 * 1024)
var scanned = 0L
while (scanned <= cap) {
val n = zip.read(buf)
if (n < 0) break
scanned += n
}
return scanned
}

private fun extractZipContainer(
name: String, ext: String, bytes: ByteArray
): String? {
val entries = readEntries(bytes)?: return null
val byPath = entries.associateBy { it.path.lowercase()}
fun xml(path: String): String? =
byPath[path]?.let { decodeText(it.bytes, force = true)}

// Word：正文 + 页眉页脚/脚注/批注，按段落还原换行。
// 非正文部分带标注：批注/页眉里的话不许冒充正文喂模型。
// 边拼边截断：拼到上限就停，不把全部部件都解完再砍。
xml("word/document.xml")?.let { main ->
val sb = StringBuilder()
fun addPart(label: String?, text: String) {
if (text.isBlank() || sb.length >= MAX_TEXT_CHARS) return
if (sb.isNotEmpty()) sb.append("\n\n")
if (label != null) sb.append("【").append(label).append("】\n")
val room = MAX_TEXT_CHARS - sb.length
sb.append(if (text.length <= room) text else text.take(room))
}
addPart(null, wordText(main))
entries.filter {
val p = it.path.lowercase()
p.startsWith("word/header") || p.startsWith("word/footer") ||
p == "word/footnotes.xml" || p == "word/comments.xml"
}.sortedBy { it.path }.forEach { e ->
if (sb.length >= MAX_TEXT_CHARS) return@forEach
val label = when {
e.path.lowercase().startsWith("word/header") -> "页眉（非正文）"
e.path.lowercase().startsWith("word/footer") -> "页脚（非正文）"
e.path.lowercase() == "word/footnotes.xml" -> "脚注（非正文）"
else -> "批注（非正文，他人或作者的备注）"
}
decodeText(e.bytes, force = true)?.let { addPart(label, wordText(it)) }
}
return sb.toString().ifBlank { null }
}
// Excel：共享字符串 + 每张表按行拼单元格（数字也带上）
if (byPath.keys.any { it.startsWith("xl/worksheets/")}) {
val shared = xml("xl/sharedstrings.xml")?.let { sharedStrings(it)}
?: emptyList()
val sheets = entries.filter {
val p = it.path.lowercase()
p.startsWith("xl/worksheets/") && p.endsWith(".xml")
}.sortedBy { it.path }
// 隐藏工作表标注：workbook.xml 里 state=hidden/veryHidden
val hiddenSheets = hiddenSheetPaths(entries, byPath)
val sb = StringBuilder()
for (e in sheets) {
if (sb.length >= MAX_TEXT_CHARS) break
val t = decodeText(e.bytes, force = true)
?.let { sheetText(it, shared) } ?: continue
if (t.isBlank()) continue
if (sb.isNotEmpty()) sb.append("\n\n")
if (e.path.lowercase() in hiddenSheets)
sb.append("【隐藏工作表：").append(e.path).append("】\n")
val room = MAX_TEXT_CHARS - sb.length
sb.append(if (t.length <= room) t else t.take(room))
}
return sb.toString().ifBlank { null }
}
// PowerPoint：按幻灯片顺序取文字
val slides = entries.filter {
val p = it.path.lowercase()
p.startsWith("ppt/slides/slide") && p.endsWith(".xml")
}.sortedBy { slideNo(it.path)}
if (slides.isNotEmpty()) {
val sb = StringBuilder()
slides.forEachIndexed { i, e ->
if (sb.length >= MAX_TEXT_CHARS) return@forEachIndexed
val raw = decodeText(e.bytes, force = true) ?: return@forEachIndexed
val t = xmlTextNodes(raw, "a:t")
if (t.isBlank()) return@forEachIndexed
if (sb.isNotEmpty()) sb.append("\n\n")
// 隐藏幻灯片标注（show="0"）：放映时看不见的话不冒充正文
val hidden = HIDDEN_SLIDE_RE
.containsMatchIn(raw)
sb.append("第 ").append(i + 1).append(" 页")
if (hidden) sb.append("（隐藏幻灯片，放映时不显示）")
sb.append("：\n")
val room = MAX_TEXT_CHARS - sb.length
sb.append(if (t.length <= room) t else t.take(room))
}
return sb.toString().ifBlank { null }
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
// 边提取边截断：只取还差的字数，不整份拼完再砍
val room = MAX_TEXT_CHARS - chars
val piece = if (t.length <= room) t else t.take(room)
val hiddenFile = e.path.substringAfterLast('/')
.startsWith(".")
texts += "\n" + (if (hiddenFile)
"【隐藏文件：" + e.path + "】\n" else "") + piece
chars += piece.length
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

/** workbook.xml + rels 解析隐藏工作表对应的部件路径。 */
private fun hiddenSheetPaths(
entries: List<Entry>, byPath: Map<String, Entry>
): Set<String> {
val wb = byPath["xl/workbook.xml"]
?.let { decodeText(it.bytes, force = true) } ?: return emptySet()
val rels = byPath["xl/_rels/workbook.xml.rels"]
?.let { decodeText(it.bytes, force = true) }.orEmpty()
val relMap = RELATIONSHIP_RE.findAll(rels)
.mapNotNull { m ->
val id = REL_ID_RE.find(m.value)
?.groupValues?.get(1) ?: return@mapNotNull null
val target = REL_TARGET_RE.find(m.value)
?.groupValues?.get(1) ?: return@mapNotNull null
id to target
}.toMap()
return SHEET_TAG_RE.findAll(wb).mapNotNull { m ->
val tag = m.value
if (!SHEET_HIDDEN_RE
.containsMatchIn(tag)) return@mapNotNull null
val rid = SHEET_RID_RE.find(tag)
?.groupValues?.get(1) ?: return@mapNotNull null
val target = relMap[rid] ?: return@mapNotNull null
(if (target.startsWith("/")) target.removePrefix("/")
else "xl/" + target).lowercase()
}.toSet()
}

private fun slideNo(path: String): Int =
SLIDE_NO_RE.find(path.lowercase())
?.groupValues?.get(1)?.toIntOrNull()?: Int.MAX_VALUE

/** Word XML：段落/表格行换行，制表符保留，文字节点拼接。 */
private fun wordText(xml: String): String {
// 隐藏文字标注：vanish/hidden/白字/字号0 的 run 包上标记，
// 文档里看不见的话不许无标注喂给模型（藏指令入口）
var s = WORD_RUN_RE.replace(xml) { m ->
val run = m.groupValues[1]
val hidden = WORD_HIDDEN_RE.containsMatchIn(run)
if (!hidden) m.value
else {
val texts = WORD_TEXT_RE.findAll(run)
.joinToString("") { it.groupValues[1] }
if (texts.isBlank()) m.value
else "<w:t>【隐藏文字（文档中不显示）：" + texts + "】</w:t>"
}
}
s = s
.replace(WORD_TAB_RE, "\t")
.replace(WORD_BR_RE, "\n")
.replace("</w:p>", "\n")
.replace("</w:tr>", "\n")
.replace("</w:tc>", "\t")
s = WORD_TEXT_RE
.replace(s) { unescapeXml(it.groupValues[1])}
// 还剩的标签（书签/属性等）清掉，只留文字和已还原的换行
s = s.replace(ANY_TAG_RE, "")
return tidyLines(s)
}

private fun sharedStrings(xml: String): List<String> =
SHARED_ITEM_RE
.findAll(xml).map { si ->
TEXT_NODE_RE
.findAll(si.groupValues[1])
.joinToString("") { unescapeXml(it.groupValues[1])}
}.toList()

private fun sheetText(xml: String, shared: List<String>): String {
val rows = mutableListOf<String>()
SHEET_ROW_RE
.findAll(xml).forEach { row ->
val cells = mutableListOf<String>()
SHEET_CELL_RE
.findAll(row.groupValues[1]).forEach { cell ->
val attrs = cell.groupValues[1]
val inner = cell.groupValues[2]
val type = CELL_TYPE_RE
.find(attrs)?.groupValues?.get(1)
val v = CELL_VALUE_RE
.find(inner)?.groupValues?.get(1)
val value = when (type) {
"s" -> v?.toIntOrNull()?.let { shared.getOrNull(it)}
"inlineStr", "str" ->
TEXT_NODE_RE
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
if (cells.isNotEmpty()) {
val rowAttrs = ROW_ATTRS_RE.find(
row.value)?.groupValues?.get(1).orEmpty()
val hiddenRow = ROW_HIDDEN_RE
.containsMatchIn(rowAttrs)
rows += (if (hiddenRow) "【隐藏行】" else "") +
cells.joinToString("\t")
}
}
return rows.joinToString("\n")
}

private fun xmlTextNodes(xml: String, tag: String): String {
val paragraphs = PPT_PARA_RE
.findAll(xml).map { p ->
tagTextRe(tag)
.findAll(p.groupValues[1])
.joinToString("") { unescapeXml(it.groupValues[1])}
}.filter { it.isNotBlank()}.toList()
if (paragraphs.isNotEmpty()) return paragraphs.joinToString("\n")
return tagTextRe(tag)
.findAll(xml)
.joinToString("\n") { unescapeXml(it.groupValues[1])}
}

/** 通用 XML/HTML：块级标签换行、去脚本样式、去标签、解实体。 */
private fun genericXmlText(xml: String): String {
var s = xml
// 隐藏元素标注：display:none/visibility:hidden/hidden 属性/
// 字号0/透明色的内容包标记，不无标注喂模型（藏指令入口）
s = HIDDEN_ELEM_RE.replace(s) { m ->
val inner = m.groupValues[2].replace(ANY_TAG_RE, " ")
.replace(WHITESPACE_RE, " ").trim()
if (inner.isBlank()) " "
else " 【隐藏内容（页面中不显示）：" +
inner.take(500) + "】 "
}
s = s
.replace(SCRIPT_RE, " ")
.replace(STYLE_RE, " ")
.replace(BR_RE, "\n")
.replace(BLOCK_END_RE, "\n")
.replace(CELL_END_RE, "\t")
s = s.replace(ANY_TAG_RE, "")
return tidyLines(unescapeXml(s))
}

private fun tidyLines(s: String): String =
s.lines().map { it.trimEnd()}
.joinToString("\n")
.replace(BLANK_LINES_RE, "\n\n").trim()

fun unescapeXml(s: String): String {
var out = s
.replace("&lt;", "<").replace("&gt;", ">")
.replace("&quot;", "\"").replace("&apos;", "'")
.replace("&nbsp;", " ")
out = HEX_ENTITY_RE.replace(out) {
it.groupValues[1].toIntOrNull(16)?.let { n ->
runCatching { String(Character.toChars(n))}.getOrNull()
}?: it.value
}
out = DEC_ENTITY_RE.replace(out) {
it.groupValues[1].toIntOrNull()?.let { n ->
runCatching { String(Character.toChars(n))}.getOrNull()
}?: it.value
}
return out.replace("&amp;", "&")
}
}
