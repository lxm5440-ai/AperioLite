#define MyAppName "AP电脑端"
#define MyAppVersion "2.8"
#define MyAppPublisher "AperioLite"
#define MyAppExeName "AP2-PC.exe"

[Setup]
AppId={{8C6F6C9A-7D21-4D34-A8C5-AB2C22000000}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={localappdata}\Programs\AP电脑端
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=no
OutputDir=..\dist
OutputBaseFilename=AP-PC-Setup
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=lowest
UninstallDisplayName={#MyAppName}
Uninstallable=yes
ArchitecturesInstallIn64BitMode=x64
ArchitecturesAllowed=x64
CloseApplications=yes
RestartApplications=no

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加选项："; Flags: checkedonce
Name: "autostart"; Description: "登录 Windows 后自动启动 AP 电脑端"; GroupDescription: "附加选项："; Flags: unchecked

[Files]
Source: "..\dist\AP2-PC.exe"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{group}\AP电脑端"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\AP电脑端"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon
Name: "{userstartup}\AP电脑端"; Filename: "{app}\{#MyAppExeName}"; Tasks: autostart

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "启动 AP 电脑端"; Flags: postinstall nowait skipifsilent
