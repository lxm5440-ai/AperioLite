# GitHub 云电脑测 AP 电脑端

1. 仓库页点绿色 Code → Codespaces → Create codespace on main（最小 2 核）
2. 等建好，云桌面自动打开；没开点 Ports 页签 6080 地球图标，密码 vscode
3. 桌面双击「AP电脑端」；或终端运行 bash .devcontainer/start-ap-pc.sh
4. 配置更新后旧云电脑不自动生效：删掉旧的再新建，或 Full Rebuild

说明：桌面由 .devcontainer/Dockerfile 从纯 Debian 官方源安装，
不用 desktop-lite feature，也没有 yarn 等第三方源，不会再因源签名失效进恢复模式。

验证命令（终端）：bash .devcontainer/check-desktop.sh
免费额度有限，测完 Stop，长期不用 Delete。Linux 桌面测界面，真 Windows exe 待 Windows 验。
