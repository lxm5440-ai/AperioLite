@echo off
setlocal
cd /d "%~dp0"
rem VBS launcher starts the GUI-subsystem EXE or pythonw without a console.
wscript.exe //B //Nologo "%~dp0启动电脑端.vbs"
exit /b 0
