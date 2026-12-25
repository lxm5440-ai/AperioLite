package com.xlm.aperiolite

import com.xlm.aperiolite.data.AutoMemory
import com.xlm.aperiolite.data.MemoryItem
import com.xlm.aperiolite.data.Qualifier
import com.xlm.aperiolite.data.QualifierExpiry
import com.xlm.aperiolite.data.QualifierImportance
import com.xlm.aperiolite.data.QualifierScope
import com.xlm.aperiolite.data.QualifierSource
import com.xlm.aperiolite.data.Qualifiers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QualifiersTest {

private fun q(
text: String,
scope: QualifierScope = QualifierScope.ALL,
imp: QualifierImportance = QualifierImportance.PREFER,
enabled: Boolean = true,
createdAt: Long = 1_000L,
expiry: QualifierExpiry = QualifierExpiry.LONG,
source: QualifierSource = QualifierSource.USER,
presetKey: String = ""
) = Qualifier(
id = "id-" + text.hashCode(), text = text, scope = scope,
importance = imp, expiry = expiry, enabled = enabled,
source = source, presetKey = presetKey,
createdAt = createdAt, updatedAt = createdAt)

@Test fun presetsClearedUserKept() {
// 升级清零：来源=预置/带 presetKey 的清掉，自己加的保留
val mine = q("回复先给结论", createdAt = 9_000L)
val imported = q("导入的规矩", createdAt = 9_500L,
source = QualifierSource.IMPORTED)
val old = listOf(
q("旧预置一", source = QualifierSource.PRESET,
presetKey = "full-answer"),
q("改过文案的旧预置", source = QualifierSource.USER,
presetKey = "chinese-gloss"),
mine, imported)
val kept = Qualifiers.withoutPresets(old)
assertEquals(listOf(mine.id, imported.id), kept.map { it.id })
// 新装默认空：空清单不注入
assertEquals("", Qualifiers.hintForModel(
emptyList(), QualifierScope.CHAT, "你好"))
}

@Test fun scopeFilterMustFirstAndBuildInChat() {
val list = listOf(
q("聊天尽量短", QualifierScope.CHAT,
QualifierImportance.PREFER, createdAt = 1),
q("全部必须中文", QualifierScope.ALL,
QualifierImportance.MUST, createdAt = 2),
q("办事必须验真", QualifierScope.WORK,
QualifierImportance.MUST, createdAt = 3),
q("关着的不带", QualifierScope.ALL,
QualifierImportance.MUST, enabled = false,
createdAt = 4),
q("构建先补后建", QualifierScope.BUILD,
QualifierImportance.MUST, createdAt = 5),
q("语音说短句", QualifierScope.VOICE,
QualifierImportance.PREFER, createdAt = 6)
)
val chat = Qualifiers.applicable(
list, QualifierScope.CHAT, "你好")
assertEquals(listOf("全部必须中文", "聊天尽量短"),
chat.map { it.text})
val work = Qualifiers.applicable(
list, QualifierScope.WORK, "删文件")
assertEquals(listOf("全部必须中文", "办事必须验真"),
work.map { it.text})
// 聊天里聊到构建，构建类也带上；闲聊不带
val buildChat = Qualifiers.applicable(
list, QualifierScope.CHAT, "这次构建前先检查")
assertTrue(buildChat.any { it.text == "构建先补后建"})
val voice = Qualifiers.applicable(
list, QualifierScope.VOICE, "现在几点")
assertEquals(listOf("全部必须中文", "语音说短句"),
voice.map { it.text})
}

@Test fun hintStatesPriorityAndHardRules() {
val hint = Qualifiers.hintForModel(
listOf(q("回复说完整", imp = QualifierImportance.MUST),
q("尽量用表格")),
QualifierScope.CHAT, "你好")
assertTrue(hint.contains("硬规矩"))
assertTrue(hint.contains("限定词"))
assertTrue(hint.contains("以限定词为准"))
assertTrue(hint.contains("临时覆盖标「尽量」"))
assertTrue(hint.contains("覆盖不了标「必须」"))
assertTrue(hint.contains("付款"))
assertTrue(hint.contains("模型可能偏离"))
assertTrue(hint.contains("程序执行"))
assertTrue(hint.indexOf("[必须]") >= 0 &&
hint.indexOf("[必须]") < hint.indexOf("[尽量]"))
// 没适用的就不注入，不占上下文
assertEquals("", Qualifiers.hintForModel(
emptyList(), QualifierScope.CHAT, "你好"))
assertEquals("", Qualifiers.hintForModel(
listOf(q("办事的", QualifierScope.WORK)),
QualifierScope.CHAT, "你好"))
}

@Test fun sessionExpiryStopsInjectingAfterRestart() {
val old = q("本次别用表格", expiry = QualifierExpiry.SESSION,
createdAt = Qualifiers.sessionStartedAt - 60_000L)
val fresh = q("本次先给结论", expiry = QualifierExpiry.SESSION,
createdAt = Qualifiers.sessionStartedAt + 1_000L)
val got = Qualifiers.applicable(
listOf(old, fresh), QualifierScope.CHAT, "你好")
assertEquals(listOf("本次先给结论"), got.map { it.text})
// 长期条目不受会话影响
val long = q("长期说中文", createdAt = 1L)
assertTrue(Qualifiers.applicable(
listOf(long), QualifierScope.CHAT, "你好").isNotEmpty())
}

@Test fun encodeDecodeRoundTripAndBadData() {
val list = listOf(q(
"我加的规矩", QualifierScope.VOICE,
QualifierImportance.MUST, enabled = false,
createdAt = 8_000L, expiry = QualifierExpiry.SESSION))
val back = Qualifiers.decode(Qualifiers.encode(list))
assertEquals(list.size, back.size)
list.zip(back).forEach { (a, b) ->
assertEquals(a.id, b.id)
assertEquals(a.text, b.text)
assertEquals(a.scope, b.scope)
assertEquals(a.importance, b.importance)
assertEquals(a.expiry, b.expiry)
assertEquals(a.enabled, b.enabled)
assertEquals(a.source, b.source)
assertEquals(a.presetKey, b.presetKey)
assertEquals(a.createdAt, b.createdAt)
}
// 坏数据不崩：整串坏、单条坏、未知枚举
assertTrue(Qualifiers.decode("不是JSON").isEmpty())
assertTrue(Qualifiers.decode("").isEmpty())
val mixed = Qualifiers.decode(
"""[{"id":"a","t":"好条目","scope":"ALL"},
{"id":"b"},
{"id":"c","t":"未知枚举条目","scope":"怪",
"imp":"怪","exp":"怪","src":"怪"}]""")
assertEquals(2, mixed.size)
assertEquals(QualifierScope.ALL, mixed[1].scope)
// 重复条目与重复 id 清理
val dup = Qualifiers.decode(Qualifiers.encode(
listOf(q("同一条规矩"), q("同一条规矩"))))
assertEquals(1, dup.size)
}

@Test fun backupImportDowngradeEquivalent() {
// 与 Data.importBackup 同一套变换：导入关着+标来源，
// 用户在记忆界面开启后才注入
val exported = Qualifiers.encode(listOf(
q("旧预置", source = QualifierSource.PRESET,
presetKey = "full-answer"),
q("我加的规矩")))
// 与 Data.importBackup 同变换：先清预置，再关着+标导入
val imported = Qualifiers.withoutPresets(
Qualifiers.decode(exported)).map {
it.copy(enabled = false, source = QualifierSource.IMPORTED)
}
assertEquals(1, imported.size)
assertEquals("我加的规矩", imported[0].text)
assertTrue(imported.all {!it.enabled &&
it.source == QualifierSource.IMPORTED})
assertEquals("", Qualifiers.hintForModel(
imported, QualifierScope.CHAT, "你好"))
val opened = imported.map { it.copy(enabled = true)}
assertTrue(Qualifiers.hintForModel(
opened, QualifierScope.CHAT, "你好").isNotEmpty())
}

@Test fun addEditValidation() {
val now = 20_000L
val added = Qualifiers.add(emptyList(), "回复先给结论",
QualifierScope.ALL, QualifierImportance.PREFER,
QualifierExpiry.LONG, now)
assertTrue(added.changed)
assertEquals(1, added.list.size)
assertEquals(QualifierSource.USER, added.list[0].source)
// 重复不重复加
val dup = Qualifiers.add(added.list, "回复先给结论",
QualifierScope.ALL, QualifierImportance.MUST,
QualifierExpiry.LONG, now)
assertFalse(dup.changed)
assertEquals(1, dup.list.size)
// 太短/密钥样拒绝
assertFalse(Qualifiers.add(emptyList(), "好",
QualifierScope.ALL, QualifierImportance.PREFER,
QualifierExpiry.LONG, now).changed)
assertFalse(Qualifiers.add(emptyList(),
"我的api key是sk-1234567890abcdef",
QualifierScope.ALL, QualifierImportance.PREFER,
QualifierExpiry.LONG, now).changed)
// 编辑改文本范围重要程度，来源保留
val edited = Qualifiers.edit(added.list,
added.list[0].id, "回复先给结论再说原因",
QualifierScope.CHAT, QualifierImportance.MUST,
QualifierExpiry.SESSION, now + 1)
assertTrue(edited.changed)
assertEquals(QualifierScope.CHAT, edited.list[0].scope)
assertEquals(QualifierImportance.MUST,
edited.list[0].importance)
assertEquals(QualifierExpiry.SESSION, edited.list[0].expiry)
// 满 60 条明说不加
val full = (1..Qualifiers.MAX_QUALIFIERS).map {
q("规矩第${it}条", createdAt = it.toLong())}
val over = Qualifiers.add(full, "再加一条规矩",
QualifierScope.ALL, QualifierImportance.PREFER,
QualifierExpiry.LONG, now)
assertFalse(over.changed)
assertTrue(over.message.contains("满"))
}

@Test fun spokenAddDeleteToggle() {
val now = 30_000L
var list = emptyList<Qualifier>()
val add = Qualifiers.parseCommand(
"记住这条限定：回复先给结论，再说原因")
assertTrue(add is Qualifiers.Command.Add)
var applied = Qualifiers.applyCommand(list, add!!, now)
assertTrue(applied.changed)
assertTrue(applied.message.contains("限定词已添加"))
list = applied.list
assertEquals(1, list.size)

val add2 = Qualifiers.parseCommand(
"加一条限定词 不要用表格")
applied = Qualifiers.applyCommand(list, add2!!, now)
assertTrue(applied.changed)
list = applied.list

// 按关键词删
val del = Qualifiers.parseCommand("删掉限定词不要用表格")
applied = Qualifiers.applyCommand(list, del!!, now)
assertTrue(applied.changed)
assertTrue(applied.list.none { it.text == "不要用表格"})
list = applied.list

// 关掉/打开
val off = Qualifiers.parseCommand("关掉限定词先给结论")
applied = Qualifiers.applyCommand(list, off!!, now)
assertTrue(applied.changed)
assertFalse(applied.list.first {
it.text.contains("先给结论")}.enabled)
list = applied.list
val on = Qualifiers.parseCommand("打开限定词先给结论")
applied = Qualifiers.applyCommand(list, on!!, now)
assertTrue(applied.changed)
assertTrue(applied.list.first {
it.text.contains("先给结论")}.enabled)
list = applied.list

// 列出；恢复默认明说无预置、不改动
val listed = Qualifiers.applyCommand(list,
Qualifiers.parseCommand("列出限定词")!!, now)
assertFalse(listed.changed)
assertTrue(listed.message.contains("限定词共"))
val restored = Qualifiers.applyCommand(
list,
Qualifiers.parseCommand("恢复默认限定词")!!, now)
assertFalse(restored.changed)
assertEquals(list.size, restored.list.size)
assertTrue(restored.message.contains("没有预置"))
}

@Test fun spokenAmbiguousAndNotFound() {
val now = 40_000L
val list = listOf(
q("回复不要用表格", createdAt = 1),
q("办事不要用表格", createdAt = 2),
q("回复先给结论", createdAt = 3))
// 多候选：列出、一条不动
val applied = Qualifiers.applyCommand(list,
Qualifiers.parseCommand("删掉限定词不要用表格")!!, now)
assertFalse(applied.changed)
assertEquals(3, applied.list.size)
assertTrue(applied.message.contains("不确定删哪条"))
assertTrue(applied.message.contains("回复不要用表格"))
assertTrue(applied.message.contains("办事不要用表格"))
// 按序号删得准
val byIndex = Qualifiers.applyCommand(list,
Qualifiers.parseCommand("删掉限定词第2条")!!, now)
assertTrue(byIndex.changed)
assertTrue(byIndex.list.none {
it.text == "办事不要用表格"})
// 没找到明说
val none = Qualifiers.applyCommand(list,
Qualifiers.parseCommand("删掉限定词不存在的规矩")!!, now)
assertFalse(none.changed)
assertTrue(none.message.contains("没找到"))
}

@Test fun spokenQuestionAndNegationNotTriggered() {
// 疑问句不误加不误删
assertNull(Qualifiers.parseCommand("怎么加限定词"))
assertNull(Qualifiers.parseCommand("限定词是什么"))
assertNull(Qualifiers.parseCommand("删掉限定词先给结论吗"))
assertNull(Qualifiers.parseCommand("能不能加一条限定词回复短点"))
// 否定句不反向执行
assertNull(Qualifiers.parseCommand("不要删掉限定词先给结论"))
assertNull(Qualifiers.parseCommand("别关掉限定词先给结论"))
assertNull(Qualifiers.parseCommand("取消删除限定词先给结论"))
// 普通聊天不误触
assertNull(Qualifiers.parseCommand("今天天气怎么样"))
assertNull(Qualifiers.parseCommand("记住我喜欢喝茶"))
// 正常命令仍解析
assertTrue(Qualifiers.parseCommand(
"添加限定词 回复短一点") is Qualifiers.Command.Add)
assertTrue(Qualifiers.parseCommand(
"有哪些限定词") is Qualifiers.Command.ListAll)
}

@Test fun memoryHintDefersToQualifiers() {
val hint = AutoMemory.hintForModel("回复风格",
listOf(
MemoryItem(1L, "以后回复尽量简短", 1_000L),
MemoryItem(2L, "我喜欢喝茶，回复时提一句", 1_000L)))
assertTrue(hint.contains("以限定词为准"))
assertFalse(hint.contains("必须严格遵守"))
}
}
