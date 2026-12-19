# Muse 中转：配对（粘贴文字为主、扫码为辅）+ 备份/恢复协议

给 Muse 侧实现用。目标：用户粘贴配对码文字一次完成（同手机不能扫自己屏幕上的图，扫码只作另一台设备时的备选）；完整码带令牌时不填 GitHub 令牌，码只有仓库+密钥时手机须已填令牌，界面明说；
已填令牌保留作 GitHub 兜底（直连备份/电脑远程），扫码不覆盖它。

## 连接码（文字 JSON，粘贴为主）

Muse 生成配对码文字（tools/make_pairing_code.py 输出到文件，用户复制整串），用户在 Aperio 设备空间→Muse 接入粘贴连接；也认 base64 编码和夹在说明文字里的 JSON。另一台设备时可扫同一内容的二维码：

```json
{"app":"AP2","kind":"muse-connect","secret":"<队列加密密钥,≥12位>",
 "endpoint":"https://…/relay","queue":"<队列名,可空>"}
```

或走 GitHub 私有仓库中转（凭据由连接码带回、加密存本机）：

```json
{"app":"AP2","kind":"muse-connect","secret":"…",
 "repo":"owner/repo","user":"owner","token":"<仓库读写凭据>"}
```

- `secret` 是队列 AES-GCM 加密密钥，只在手机和 Muse 手里，不随请求发出。
- 旧码 `kind=muse-relay` 只有 `repo+secret` 时，只有手机已填令牌才配得上；
  没填会提示重新发连接码，不会赶用户去填令牌。
- 配对成功后手机立即同步一次确认，备份/恢复默认切到 Muse 中转。

## 中转文件通道

- endpoint 形式：`GET {endpoint}?file=<文件名>` 取文件（404/空 = 还没有），
  `PUT {endpoint}?file=<文件名>` 写文件覆盖；有队列名时带请求头
  `X-AP2-Queue: <队列名>`。endpoint 本身是访问凭据，不要公开。
- 仓库形式：GitHub Contents 接口读写仓库里的同名文件（大文件用 raw 接口取）。

文件：

- `ap2-muse-queue.enc`：任务队列，AES-GCM 加密 JSON 数组（信封
  `{v,app,salt,iv,data}`，PBKDF2-HMAC-SHA256 120000 次派生密钥）。
  两边轮询：拉取、按 id 合并（有 result/resultFile/终局 status 的版本优先）、写回。
- `ap2-backup.json`：加密备份包（备份密码 PBKDF2+AES-GCM 信封），
  Muse 只原样保存/回传，不要改内容，也解不开。
- `ap2-backup-return-<时间>.json`：恢复时 Muse 写回的备份包副本，名字由任务指定。

## 备份任务 backup-store

手机先上传 `ap2-backup.json`，再在队列发：

```json
{"id":"backup-<ms>","type":"backup-store","status":"待 Muse 处理","at":<ms>,
 "text":"保存说明…","file":{"name":"ap2-backup.json","sha256":"…","size":123}}
```

Muse 保存好（覆盖旧备份）后把该任务 `status` 改为 `已回传`、
`result` 写明已保存；失败改 `执行失败` 并在 `result` 写原因。
手机等确认 90 秒：等到才报备份成功，超时明说已发队列、旧备份还在。

## 恢复任务 backup-restore

手机在队列发：

```json
{"id":"restore-<ms>","type":"backup-restore","status":"待 Muse 处理","at":<ms>,
 "text":"回传说明…","file":{"name":"ap2-backup-return-<ms>.json"}}
```

Muse 把最近的备份包原样写到 `file.name` 那个中转文件，再把任务
`status` 改为 `已回传`、`result` 写明已回传（可选
`resultFile:{"name":"…","sha256":"…"}`，手机会校验 sha256）。
也可以直接内联回传 `resultFile:{"content":"<备份包全文>"}`。
没有备份就改 `执行失败`，`result` 写明还没有备份。
手机等回传 5 分钟，取回后本地用备份密码解密恢复。

## 备份三选一（手机侧）

备份页分别选「备份到 / 恢复自」：Muse 中转（默认）/ GitHub（已填令牌兜底，
私有仓库直连）/ 本地文件（系统文件选择器）。三条路线用同一备份密码加密包，
互通：任一路线备份的包，另两条都能恢复。自动备份只对中转/GitHub 生效。

## 对话附件（图片/视频/文件）

对话页顶部 Muse 胶囊一键切入/切回 Muse 对话（没配对点它扫码，
配对同步成功自动切入，不用去设备空间）。Muse 对话可带一个附件：
照片走压缩图，视频/文件走原文件，上限 20MB，超了手机明说不发。

附件不进队列本体：手机先把附件字节 base64 后用队列密钥加密
（与队列同一 AES-GCM 信封格式）上传为中转文件
`ap2-attach-<任务id>.enc`，上传失败不入队、明说未发送。
队列任务带引用：

```json
{"id":"<ms>","type":"muse","status":"待 Muse 处理","at":<ms>,
 "text":"[附件说明…]\n用户的话…",
 "attachment":{"name":"原文件名","mime":"video/mp4","size":123,
   "file":"ap2-attach-<ms>.enc","sha256":"<密文文件 sha256>"}}
```

Muse 侧取 `attachment.file` 中转文件，先校验 sha256，再用队列
密钥解密信封得到 base64，解码还原原文件查看（图片直接看，视频
抽帧/转写，文件按类型读），回复照常写 `result` + `已回传`。
Muse 侧 relay 脚本应在打印队列前把附件落盘并把引用换成本地
路径，避免 base64 塞爆处理上下文。
