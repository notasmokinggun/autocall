Unicode true
!define APP "Autocall"
Name "${APP}"
OutFile "out\Autocall-Setup-1.0.0.exe"
InstallDir "$LOCALAPPDATA\Programs\Autocall"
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
  File /r "out\Autocall-win32-x64\*.*"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortCut "$SMPROGRAMS\Autocall.lnk" "$INSTDIR\Autocall.exe"
  CreateShortCut "$DESKTOP\Autocall.lnk" "$INSTDIR\Autocall.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Autocall" "DisplayName" "Autocall"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Autocall" "UninstallString" "$INSTDIR\Uninstall.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Autocall" "DisplayIcon" "$INSTDIR\Autocall.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Autocall" "Publisher" "Autocall"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Autocall" "DisplayVersion" "1.0.0"
  Exec '"$INSTDIR\Autocall.exe"'
SectionEnd
Section "Uninstall"
  Delete "$SMPROGRAMS\Autocall.lnk"
  Delete "$DESKTOP\Autocall.lnk"
  RMDir /r "$INSTDIR"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Autocall"
SectionEnd
