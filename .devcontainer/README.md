# AP 电脑端云测试（GitHub Codespaces）

在浏览器里开一台 Linux 云桌面，点着测 AP 电脑端界面，不用绑卡。

## 怎么用
1. 打开仓库页，点绿色 **Code** 按钮 → **Codespaces** 页签 → **Create codespace on main**。
2. 等它建好（第一次几分钟，装桌面和中文字体）。
3. 建好后会自动打开 6080 端口的云桌面（没自动开就点底部 **Ports/端口** 页签，点 6080 那行的地球图标）。
4. 云桌面里双击 **AP电脑端** 图标启动；或在终端运行 `bash .devcontainer/start-ap-pc.sh`。

## 免费额度提醒
- Codespaces 个人免费额度每月有限（核心小时数），开着就耗额度。
- 测完记得停掉：仓库页 Code → Codespaces → 对应机器右侧 … → **Stop codespace**；长期不用直接 **Delete**。
- 选最小机器规格（2 核）就够测界面，越大耗额度越快。

## 说明
- 这是 Linux 桌面，测的是电脑端界面和功能；真 Windows exe 仍需在 Windows 上验。
- 配置里没有密钥；模型密钥在界面里自己填，只存这台云机器，删机器即消失。
