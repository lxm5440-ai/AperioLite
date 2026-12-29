Option Explicit
Dim sh, fso, baseDir, exePath, scriptPath, q
Set sh = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
baseDir = fso.GetParentFolderName(WScript.ScriptFullName)
sh.CurrentDirectory = baseDir
exePath = fso.BuildPath(baseDir, "dist\AP2-PC.exe")
scriptPath = fso.BuildPath(baseDir, "ap2_pc.py")
q = Chr(34)

' Prefer the packaged Windows GUI-subsystem executable.
If fso.FileExists(exePath) Then
    sh.Run q & exePath & q, 0, False
Else
    ' Source/developer fallback: pythonw/pyw do not attach a console window.
    On Error Resume Next
    sh.Run "pythonw.exe " & q & scriptPath & q, 0, False
    If Err.Number <> 0 Then
        Err.Clear
        sh.Run "pyw.exe -3 " & q & scriptPath & q, 0, False
    End If
    If Err.Number <> 0 Then
        Err.Clear
        MsgBox "没有找到 AP2-PC.exe 或 Python 的 pythonw/pyw。", 48, "AP 电脑端启动失败"
    End If
    On Error GoTo 0
End If
