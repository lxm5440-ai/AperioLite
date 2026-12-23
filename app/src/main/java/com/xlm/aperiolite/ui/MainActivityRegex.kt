package com.xlm.aperiolite.ui

// 从 MainActivity.kt 顶部拆出（AP 瘦身本地攒批）：仅顶层缓存正则。
// 同包；原为文件 private，跨文件改 internal，调用处不改名、表达式原文未动。
// MainActivity 类内部（Compose 槽位/状态）不硬拆，见攒批报告的剩余耦合说明。

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
internal val cachedRegexMainActivity1 by lazy { Regex("[\\t\\r\\n]+") }
internal val cachedRegexMainActivity2 by lazy { Regex("Bearer\\s+\\S+") }
internal val cachedRegexMainActivity3 by lazy { Regex("sk-[A-Za-z0-9_-]{8,}") }
internal val cachedRegexMainActivity4 by lazy { Regex("AQ\\.[A-Za-z0-9_-]{8,}") }
internal val cachedRegexMainActivity5 by lazy { Regex("(?i)(api[_-]?key|token|password|密码)\\s*[:=]\\s*\\S+") }
internal val cachedRegexMainActivity6 by lazy { Regex("\\s+") }
internal val cachedRegexMainActivity7 by lazy { Regex("[\\s，。！？、,.!?]") }
internal val cachedRegexMainActivity8 by lazy { Regex("[\\\\/:*?\"<>|\\s]+") }
internal val cachedRegexMainActivity9 by lazy { Regex("[^A-Za-z0-9._-]") }
internal val cachedRegexMainActivity10 by lazy { Regex("[A-Za-z0-9-]+") }
