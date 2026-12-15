# AP2 构建报错记录（防重犯）

## 2026-12-15 v0.12.0 Build #12 失败
- 运行：https://github.com/lxm5440-ai/AperioLite/actions/runs/49427998809 （commit 00ac947，1m2s，assembleDebug 失败）
- 报错（父级转述）：`BackupManager.kt:97,109 Unresolved reference toString`
- 本地核对：仓库无 `BackupManager.kt`；对应文件是 `backup/Backup.kt`，97/109 行正是 httpFail/netFail 两处字符串模板 return。全仓 `.toString()` 逐处核对接收者类型（JSONObject/JSONArray/StringBuilder/CharBuffer 等）均应可解析，本地无 Kotlin 工具链未能复现原文。
- 修复（v0.12.1+14）：97/109 改显式字符串拼接；Backup.kt 内其余字符串模板一并改拼接；恢复信封 `out.toString(charsetName)` 改 `String(out.toByteArray(), Charsets.UTF_8)`；加密信封与 Data.exportBackup 的链式 `.toString()` 改先赋显式变量再 toString。全仓同类排查：其余 toString 接收者均为非空具体类型，保留。
- 教训：备份相关代码不用字符串模板拼错误文案、不用链式 put 直接 toString，先赋变量；推送前按本地检查清单逐项过。

## 本地检查清单（推送/构建前逐项）
- [ ] 全仓 grep `.toString()`，逐处确认接收者是非空具体类型（JSONObject/JSONArray/StringBuilder 等），不是 Unit/nullable/链式 put 结果；备份代码先赋变量再 toString。
- [ ] 备份错误文案用显式拼接，不用字符串模板。
- [ ] 括号平衡为 0；版本号 versionCode 递增、versionName 同步。
- [ ] Gradle 固定 8.9；不加 org.json 依赖（系统自带）。
- [ ] 先快速检查/小构建验证，再交付；失败先全仓排查同类再修，不只改报错处。
- [ ] 固定签名 CN=Operit2 Fork，apksigner verify 通过再交付，覆盖安装不卸载。
