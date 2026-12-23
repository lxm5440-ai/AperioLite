@echo off
chcp 65001 >nul
cd /d %~dp0
title AP2 电脑端

rem ---- 找 Python：先 python，再 py 启动器 ----
set "PY="
where python >nul 2>nul && set "PY=python"
if not defined PY (
  where py >nul 2>nul && set "PY=py -3"
)
if not defined PY (
  echo 没装 Python 3。
  echo 直达下载：https://www.python.org/downloads/
  echo 安装时务必勾选 Add python.exe to PATH，再回来双击本文件。
  pause
  exit /b 1
)

%PY% -c "import sys; raise SystemExit(0 if sys.version_info>=(3,8) else 1)" 2>nul || (
  echo Python 版本太旧，要 3.8 以上：https://www.python.org/downloads/
  pause
  exit /b 1
)

rem ---- 必需库 cryptography，缺了自动装 ----
%PY% -c "import cryptography" 2>nul || (
  echo 正在安装必需库 cryptography（只装这一次）...
  %PY% -m pip install cryptography
)
%PY% -c "import cryptography" 2>nul || (
  echo cryptography 没装上，多半是网络问题。手动试国内源：
  echo   %PY% -m pip install -i https://pypi.tuna.tsinghua.edu.cn/simple cryptography
  pause
  exit /b 1
)

rem ---- 可选库：缺了只提示，不拦启动 ----
%PY% -c "import PIL" 2>nul || echo 提示：没装 Pillow，电脑截屏用不了。想用就运行 %PY% -m pip install Pillow
%PY% -c "import qrcode" 2>nul || echo 提示：没装 qrcode，首次配对生成不了二维码（粘贴配对信息一样能配）。想用就运行 %PY% -m pip install qrcode

rem ---- 整包文件预检：协议与拆分模块缺一不可，只拷单个 ap2_pc.py 起不来 ----
for %%F in (protocol.json ap2_protocol.py ap2_handlers.py ap2_transport.py) do (
  if not exist %%F (
    echo 缺文件 %%F：电脑端要整包更新，ap2_pc.py 和 protocol.json、ap2_protocol.py、ap2_handlers.py、ap2_transport.py 必须同目录。
    pause
    exit /b 1
  )
)

%PY% ap2_pc.py
echo.
echo 电脑端已停止。出错信息看同目录 ap2_pc.log
pause
