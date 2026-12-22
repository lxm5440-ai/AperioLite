@echo off
chcp 65001 >nul
cd /d %~dp0
title AP2 电脑 Clash 设置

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

rem 首次设置：离线解包内置核心、填订阅链接（只存本机）、更新订阅、启动
%PY% ap2_pc.py --clash setup
echo.
echo 以后启动/停止：手机里说「启动电脑Clash」「停止电脑Clash」，
echo 或在本窗口运行 %PY% ap2_pc.py --clash start / stop / status / test
pause
