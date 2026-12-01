; 0050 加減碼 Windows 安裝程式（Inno Setup 6）
; 由 tools\build-installer.ps1 編譯（ISCC /DAppVersion=x.y.z …）。只編譯，安裝由使用者自己雙擊。
; 裝到 Program Files（系統管理員安裝）：程式只在裝在那裡時才自己下載並執行更新（update.rs 的 download_dir）。
; 程式以一般權限執行，寫不進 {app}：更新安裝檔下載到使用者的 下載\0050加減碼（docs\安裝程式.md）。
; 不建開機自動啟動、排程、右鍵選單、防火牆規則：程式開著時才排每日更新，不需要常駐。

#define AppName "0050 加減碼"
#define ExeName "ladder-gui.exe"
#define CliName "ladder.exe"
; 第一次發佈後不能再改：升級與解除安裝靠它找到舊的安裝（docs\安裝程式.md）
#define AppId "{{5A74CDC4-99F8-48A2-8356-FA51E84CF1D4}"

#ifndef AppVersion
  #error 請用 tools\build-installer.ps1 編譯（要傳 /DAppVersion=...）
#endif
#ifndef ReleaseDir
  #define ReleaseDir "..\desktop\target\release"
#endif
#ifndef OutputDir
  #define OutputDir "..\dist"
#endif

[Setup]
AppId={#AppId}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher=Ladder0050
VersionInfoVersion={#AppVersion}
VersionInfoProductName={#AppName}
VersionInfoDescription={#AppName} 安裝程式
DefaultDirName={autopf}\Ladder0050
PrivilegesRequired=admin
DisableDirPage=yes
DisableProgramGroupPage=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputDir={#OutputDir}
; ASCII 檔名：GitHub release 會換掉非 ASCII 的附件檔名，update.json 也照這個名字找
OutputBaseFilename=Ladder0050-Setup-{#AppVersion}
SetupIconFile=..\desktop\crates\ladder-gui\assets\icon.ico
UninstallDisplayIcon={app}\{#ExeName}
UninstallDisplayName={#AppName}
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
; 自動更新時程式叫起安裝程式後自己結束；萬一還開著，由 Restart Manager 關掉，裝完由 [Run] 開回來
CloseApplications=yes
RestartApplications=no

[Languages]
; 繁中語言檔 Inno 本體沒附，從淨機 Sweep 專案複製（GoneTone 的 6.5.0+ 翻譯）
Name: "cht"; MessagesFile: "compiler:Default.isl,ChineseTraditional.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
Source: "{#ReleaseDir}\{#ExeName}"; DestDir: "{app}"; Flags: ignoreversion
Source: "{#ReleaseDir}\{#CliName}"; DestDir: "{app}"; Flags: ignoreversion
#ifdef FirebaseJson
; 建置腳本從專案根的 google-services.json（projectId、apiKey）與 oauth.json（desktopClientId、desktopClientSecret）產生；原檔不打包
Source: "{#FirebaseJson}"; DestDir: "{app}"; DestName: "firebase.json"; Flags: ignoreversion
#endif

#ifndef FirebaseJson
[InstallDelete]
; 這一版沒帶 Firebase 預設值：舊版留下的不能繼續用
Type: files; Name: "{app}\firebase.json"
#endif

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#ExeName}"; WorkingDir: "{app}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#ExeName}"; WorkingDir: "{app}"; Tasks: desktopicon

[Run]
; 以按 UAC 前的一般權限開：設定寫在那個使用者的 %APPDATA%\ladder-0050
Filename: "{app}\{#ExeName}"; Description: "立即啟動 {#AppName}"; Flags: nowait postinstall skipifsilent runasoriginaluser
; 自動更新是靜默安裝（/SILENT），裝完把程式開回來
Filename: "{app}\{#ExeName}"; Flags: nowait runasoriginaluser; Check: WizardSilent

[UninstallDelete]
; 0.2.12 以前的下載位置：只有以系統管理員開過程式才寫得進去，有就清掉
Type: filesandordirs; Name: "{app}\updates"
