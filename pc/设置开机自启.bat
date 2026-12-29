@echo off
chcp 65001 >nul
cd /d "%~dp0"
set "STARTUP=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup"
powershell -NoProfile -Command "$s=(New-Object -ComObject WScript.Shell).CreateShortcut('%STARTUP%\AP2电脑端.lnk');$s.TargetPath=(Join-Path $env:WINDIR 'System32\wscript.exe');$s.Arguments='//B //Nologo "' + '%~dp0启动电脑端.vbs' + '"';$s.WorkingDirectory='%~dp0';$s.Description='AP2 电脑端（无控制台）';$s.Save()"
if exist "%STARTUP%\AP2电脑端.lnk" (
  echo 已设置无控制台开机自启：登录 Windows 后只显示 AP 电脑端界面。
  echo 不想自启了，双击同目录的 取消开机自启.bat
) else (
  echo 设置失败，手动办法：按 Win+R 输入 shell:startup 回车，
  echo 把 启动电脑端.vbs 的快捷方式拖进打开的文件夹。
)
pause
