@echo off
chcp 65001 >nul
set "LNK=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\AP2电脑端.lnk"
if exist "%LNK%" (
  del "%LNK%"
  echo 已取消开机自启。
) else (
  echo 本来就没有开机自启快捷方式，不用取消。
)
pause
