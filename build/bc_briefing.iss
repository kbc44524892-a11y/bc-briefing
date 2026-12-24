; BC 브리핑 Windows 설치 프로그램 스크립트 (Inno Setup 6)
#define MyAppName "BC 브리핑"
#define MyAppVersion "2.7.2"
#define MyAppPublisher "김병철"
#define MyAppExeName "BC_Briefing.exe"

[Setup]
AppId={{B7C2D9F1-8A41-4E53-9C2A-BC0210BRIEFING}}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={localappdata}\Programs\BC_Briefing
DefaultGroupName={#MyAppName}
OutputDir=..\dist_installer
OutputBaseFilename=BC_Briefing_Setup_{#MyAppVersion}
Compression=lzma2
SolidCompression=yes
PrivilegesRequired=lowest
WizardStyle=modern
SetupIconFile=bc_icon.ico
CloseApplications=yes

[Languages]
Name: "korean"; MessagesFile: "compiler:Languages\Korean.isl"

[Tasks]
Name: "desktopicon"; Description: "바탕화면에 바로가기 만들기"; GroupDescription: "추가 작업:"
Name: "startupicon"; Description: "Windows 시작 시 자동 실행"; GroupDescription: "추가 작업:"; Flags: unchecked

[Files]
Source: "..\dist\BC_Briefing\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon
Name: "{userstartup}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: startupicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "{#MyAppName} 바로 실행"; Flags: nowait postinstall skipifsilent
; 자동 업데이트(무음 설치)일 때는 설치가 끝난 뒤 바로 다시 실행
Filename: "{app}\{#MyAppExeName}"; Flags: nowait; Check: WizardSilent
