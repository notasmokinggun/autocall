Unicode true
!define APP "Riya Desk"
Name "${APP}"
OutFile "out\RiyaDesk-Setup-1.0.0.exe"
InstallDir "$LOCALAPPDATA\Programs\RiyaDesk"
RequestExecutionLevel user
Icon "icon.ico"
UninstallIcon "icon.ico"
SetCompressor /SOLID lzma
Page directory
Page instfiles
UninstPage uninstConfirm
UninstPage instfiles
Section "Install"
  SetOutPath "$INSTDIR"
  File /r "out\Riya Desk-win32-x64\*.*"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortCut "$SMPROGRAMS\Riya Desk.lnk" "$INSTDIR\RiyaDesk.exe"
  CreateShortCut "$DESKTOP\Riya Desk.lnk" "$INSTDIR\RiyaDesk.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\RiyaDesk" "DisplayName" "Riya Desk"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\RiyaDesk" "UninstallString" "$INSTDIR\Uninstall.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\RiyaDesk" "DisplayIcon" "$INSTDIR\RiyaDesk.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\RiyaDesk" "Publisher" "Riya Desk"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\RiyaDesk" "DisplayVersion" "1.0.0"
  Exec '"$INSTDIR\RiyaDesk.exe"'
SectionEnd
Section "Uninstall"
  Delete "$SMPROGRAMS\Riya Desk.lnk"
  Delete "$DESKTOP\Riya Desk.lnk"
  RMDir /r "$INSTDIR"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\RiyaDesk"
SectionEnd
