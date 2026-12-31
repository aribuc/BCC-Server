; BCC-Sync installer (built on the server with makensis). Silent update: setup.exe /S
Unicode true
!ifndef VERSION
  !define VERSION "1.0.0.0"
!endif

Name "BCC-Sync"
OutFile "out\bcc-sync-setup.exe"
InstallDir "$PROGRAMFILES64\BCC-Sync"
RequestExecutionLevel admin
SetCompressor /SOLID lzma
BrandingText "BCC Familie"

VIProductVersion "${VERSION}"
VIAddVersionKey "ProductName" "BCC-Sync"
VIAddVersionKey "FileDescription" "BCC-Sync Installation"
VIAddVersionKey "CompanyName" "BCC Familie"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "BCC Familie"

!include "MUI2.nsh"
!define MUI_ABORTWARNING
!define MUI_WELCOMEPAGE_TEXT "BCC-Sync lädt Ordner von diesem PC automatisch ins BCC-NAS hoch und läuft unten im Infobereich.$\r$\n$\r$\nDie Installation richtet außerdem das BCC-Zertifikat ein, damit Chrome, Edge und Firefox die BCC-Seiten (NAS, Verwaltung, Passwort-Manager) ohne Warnung öffnen."
!define MUI_FINISHPAGE_RUN
!define MUI_FINISHPAGE_RUN_FUNCTION StartUnelevated
!define MUI_FINISHPAGE_RUN_TEXT "BCC-Sync jetzt starten"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "German"

; start as the normal user (not as administrator) - explorer.exe starts it with the user's rights
Function StartUnelevated
  Exec '"$WINDIR\explorer.exe" "$INSTDIR\BCC-Sync.exe"'
FunctionEnd

Section "BCC-Sync"
  SetShellVarContext all
  ; a running BCC-Sync (also during an update) is closed first
  nsExec::Exec 'taskkill /F /IM BCC-Sync.exe'
  Sleep 1000

  SetOutPath "$INSTDIR"
  File "out\BCC-Sync.exe"
  File "bcc_root.crt"

  ; BCC root certificate: Windows store (Chrome, Edge, Bitwarden ...) + Firefox reads the Windows store via policy
  nsExec::ExecToLog 'certutil -f -addstore Root "$INSTDIR\bcc_root.crt"'
  WriteRegDWORD HKLM "Software\Policies\Mozilla\Firefox\Certificates" "ImportEnterpriseRoots" 1

  CreateShortCut "$SMPROGRAMS\BCC-Sync.lnk" "$INSTDIR\BCC-Sync.exe" "--show"
  WriteUninstaller "$INSTDIR\uninstall.exe"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "DisplayName" "BCC-Sync"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "DisplayVersion" "${VERSION}"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "Publisher" "BCC Familie"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "DisplayIcon" "$INSTDIR\BCC-Sync.exe"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "UninstallString" '"$INSTDIR\uninstall.exe"'
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "QuietUninstallString" '"$INSTDIR\uninstall.exe" /S'
  WriteRegDWORD HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "NoModify" 1
  WriteRegDWORD HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "NoRepair" 1
  WriteRegDWORD HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync" "EstimatedSize" 200

  ; clean up: the old copy from before the installer existed
  SetShellVarContext current
  RMDir /r "$LOCALAPPDATA\Programs\BCC-Sync"

  ; silent update: start the program again by itself
  IfSilent 0 +2
    Call StartUnelevated
SectionEnd

Section "Uninstall"
  nsExec::Exec 'taskkill /F /IM BCC-Sync.exe'
  Sleep 800
  SetShellVarContext all
  Delete "$SMPROGRAMS\BCC-Sync.lnk"
  Delete "$INSTDIR\BCC-Sync.exe"
  Delete "$INSTDIR\bcc_root.crt"
  Delete "$INSTDIR\uninstall.exe"
  RMDir "$INSTDIR"
  DeleteRegKey HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync"
  DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "BCC-Sync"
  ; the certificate stays installed: the BCC websites keep working in the browser
SectionEnd
