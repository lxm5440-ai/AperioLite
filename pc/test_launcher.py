"""Regression checks for the Windows GUI-subsystem/no-console launch path."""
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
workflow = (ROOT / ".github/workflows/pc-build.yml").read_text(encoding="utf-8")
core = (Path(__file__).with_name("ap2_pc.py")).read_text(encoding="utf-8")
handlers = (Path(__file__).with_name("ap2_handlers.py")).read_text(encoding="utf-8")
installer = (Path(__file__).with_name("installer") / "AP电脑端.iss").read_text(encoding="utf-8")

assert "pyinstaller --noconsole --onefile --name AP2-PC" in workflow
assert 'Filename: "{app}\\{#MyAppExeName}"' in installer
assert 'Name: "{userstartup}\\AP电脑端"; Filename: "{app}\\{#MyAppExeName}"' in installer
assert 'getattr(subprocess, "CREATE_NO_WINDOW", 0)' in core
assert 'subprocess.CREATE_NO_WINDOW' in handlers
print("test_launcher ok")
