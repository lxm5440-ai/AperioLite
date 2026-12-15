@echo off
chcp 65001 >nul
cd /d %~dp0
where python >nul 2>nul || (
  echo 没装 Python，先到 python.org 装 Python 3，安装时勾选 Add to PATH
  pause
  exit /b
)
python -c "import cryptography" 2>nul || pip install cryptography qrcode
python ap2_pc.py
pause
