"""Regression checks for the Windows GUI-subsystem/no-console launch path."""
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
workflow = (ROOT / ".github/workflows/pc-build.yml").read_text(encoding="utf-8")
core = (Path(__file__).with_name("ap2_pc.py")).read_text(encoding="utf-8")
handlers = (Path(__file__).with_name("ap2_handlers.py")).read_text(encoding="utf-8")
installer = (Path(__file__).with_name("installer") / "AP电脑端.iss").read_text(encoding="utf-8")
source_launcher = Path(__file__).with_name("启动电脑端.vbs").read_text(encoding="utf-8")
batch_launcher = Path(__file__).with_name("启动电脑端.bat").read_text(encoding="utf-8")
autostart = Path(__file__).with_name("设置开机自启.bat").read_text(encoding="utf-8")

assert "pyinstaller --noconsole --onefile --name AP2-PC" in workflow
assert 'Filename: "{app}\\{#MyAppExeName}"' in installer
assert 'AppId={{8C6F6C9A-7D21-4D34-A8C5-AB2C22000000}' in installer
assert 'DefaultDirName={localappdata}\\Programs\\AP电脑端' in installer
assert 'PrivilegesRequired=lowest' in installer
assert 'OutputBaseFilename=AP-PC-Setup' in installer
assert '[UninstallDelete]' not in installer
assert 'DATA_DIR = Path(pc_core.DATA_DIR)' in (Path(__file__).with_name("ap2_gui.py")).read_text(encoding="utf-8")
assert '"ap_pc_device_chats.json"' in (Path(__file__).with_name("ap2_gui.py")).read_text(encoding="utf-8")
assert "AP-PC-Setup.exe" in workflow
assert 'Name: "{userstartup}\\AP电脑端"; Filename: "{app}\\{#MyAppExeName}"' in installer
assert 'getattr(subprocess, "CREATE_NO_WINDOW", 0)' in core
assert "SetThreadExecutionState" in core
assert "_ES_SYSTEM_REQUIRED" in core
assert "_ES_DISPLAY_REQUIRED" not in core
assert 'subprocess.CREATE_NO_WINDOW' in handlers
assert 'pythonw.exe' in source_launcher and 'pyw.exe' in source_launcher
assert 'wscript.exe //B //Nologo' in batch_launcher
assert '启动电脑端.vbs' in autostart
assert '启动电脑端.bat' not in autostart
updater = (Path(__file__).with_name("ap2_updater.py")).read_text(encoding="utf-8")
assert 'apply-update.ps1' in updater
assert 'Get-Process -Id $oldProcessId' in updater
assert '$newProcess = Start-Process -FilePath $exe -PassThru' in updater
assert 'Start-Sleep -Seconds 15' in updater
assert '$newProcess.HasExited' in updater
assert 'Move-Item -LiteralPath $backup -Destination $exe -Force' in updater
assert 'Stop-Process -Id $newProcess.Id' in updater
assert 'powershell.exe' in updater
assert 'tasklist /FI "IMAGENAME eq {image_name}"' not in updater
print("test_launcher ok")
