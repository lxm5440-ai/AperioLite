# GitHub 云电脑测 AP 电脑端

1. 仓库页点绿色 Code → Codespaces → Create codespace on main（最小 2 核）
2. 等建好，云桌面自动打开；没开点 Ports 页签 6080 地球图标。密码运行 `cat ~/.vnc/password.txt` 查看
3. 电脑端会**自动启动并保活**（监督进程），不用手动点；桌面双击「AP电脑端」
   是看界面/配对码，「AP状态检查」看各项到底起没起来
4. 手机配对：AP 里填云电脑 8765 地址 + 电脑端界面「连接」页的 16 位配对码
5. 配置更新后旧云电脑不自动生效：删掉旧的再新建，或 Full Rebuild

## 端口为什么会跳 GitHub 登录页（已修）

Codespaces 重启/端口重新转发后，会把端口可见性重置为 Private（私有），
`devcontainer.json` 里写的 `"visibility": "public"` 只在端口首次转发时
生效，挡不住重置。手机连私有端口会被 GitHub 拦去登录页，看起来像配对失败。

现在每次启动 `post-start.sh` 会自动用 gh 把 6080/8765 重新设为 Public，
监督进程每 10 分钟复核一次。自动设失败时手动：Ports 页签右键端口 →
Port Visibility → Public；或终端跑：

```text
gh codespace ports visibility 6080:public -c $CODESPACE_NAME
gh codespace ports visibility 8765:public -c $CODESPACE_NAME
```

注意：Public = 任何人拿到地址都能连。8765 有 16 位配对码+HMAC 签名挡着；
6080 云桌面使用首次启动生成的随机 VNC 密码（传统 VNC 认证取前 8 位），密码只保存在当前用户的 `~/.vnc/password.txt`，权限为 600。不要把密码文件或端口地址发给别人，测完 Stop/Delete。

## 电脑端为什么以前点了没服务（已修）

旧启动脚本先跑 `ap2_gui.py`，它只是界面模块、没有 `__main__` 入口，
单独运行立刻以 0 退出，后面的服务启动根本轮不到。现在入口统一
`ap2_pc.py`，且有监督进程保活：进程死了自动重启（退避 5→60 秒），
活着但 8765 不监听也会重启。日志在 `~/.ap-pc/`（supervisor.log /
ap2_pc.supervisor.log / ports.log）。

停自动保活：`touch ~/.ap-pc/stop-supervisor` 后 `pkill -f supervise-ap-pc.sh`；
恢复：删掉该标记文件，重启云电脑或手动跑
`bash .devcontainer/post-start.sh`。

## 手机显示离线但实际能用

电脑端侧已保证：8765 监听即真在线，状态检查如实报。手机端若仍显示
离线，多半是手机拿云端心跳（需配中转仓库/令牌、60 秒一次）或无签名
探活当在线标准，与直连可用不一致——转 GPT 清单见
`phone-status-gpt.md`，手机端改完才算彻底一致。

说明：桌面由 `.devcontainer/Dockerfile` 从纯 Debian 官方源安装，不用
desktop-lite feature，也没有 yarn 等第三方源，不会因源签名失效进恢复模式。
fluxbox 本身不显示桌面图标，已加 pcmanfm 做图标管理器。

验证命令（终端）：`bash .devcontainer/check-desktop.sh`

免费额度有限，测完 Stop，长期不用 Delete。Linux 桌面测界面，真 Windows
exe 待 Windows 验。
