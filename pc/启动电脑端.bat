@echo off
chcp 65001 >nul
cd /d %~dp0
title AP 电脑端 v2.1
where python >nul 2>nul && (python ap2_pc.py & goto :eof)
where py >nul 2>nul && (py -3 ap2_pc.py & goto :eof)
echo 没装 Python 3，下载：https://www.python.org/downloads/
echo 安装时勾选 Add python.exe to PATH
pause
