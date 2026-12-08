; Inno Setup script for ClipSync Windows
; Generates ClipSyncSetup.exe (Next-Next-Install) with shortcuts, optional autostart, and Windows Firewall rules.

#define MyAppName "ClipSync"
#ifndef MyAppVersion
#define MyAppVersion "2.0.0"
#endif
#define MyAppPublisher "ClipSync Local"
#define MyAppExeName "ClipSync.exe"
#define HttpPort "45455"
#define UdpPort "45454"

[Setup]
AppId={{8F2A6B5C-1C94-4A7D-9B2E-4D1C8C9A1001}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
OutputDir=Output
OutputBaseFilename=ClipSyncSetup
SetupIconFile=..\assets\clipsync.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=admin
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
CloseApplications=yes

[Languages]
Name: "spanish"; MessagesFile: "compiler:Languages\Spanish.isl"
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "autostart"; Description: "Iniciar ClipSync automáticamente con Windows"; GroupDescription: "Opciones de inicio:"; Flags: checkedonce

[Files]
Source: "..\dist\ClipSync\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{group}\Desinstalar {#MyAppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "{#MyAppName}"; ValueData: """{app}\{#MyAppExeName}"""; Flags: uninsdeletevalue; Tasks: autostart

[Run]
; Remove old rules if upgrading so rules never duplicate
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""ClipSync Server (TCP {#HttpPort})"""; Flags: runhidden; StatusMsg: "Configurando Firewall de Windows..."
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""ClipSync Discovery (UDP {#UdpPort})"""; Flags: runhidden; StatusMsg: "Configurando Firewall de Windows..."

; Add transparent inbound rules for local LAN/Wi-Fi traffic
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""ClipSync Server (TCP {#HttpPort})"" dir=in action=allow protocol=TCP localport={#HttpPort} profile=private,domain enable=yes"; Flags: runhidden; StatusMsg: "Abriendo puerto TCP {#HttpPort} en red local..."
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""ClipSync Discovery (UDP {#UdpPort})"" dir=in action=allow protocol=UDP localport={#UdpPort} profile=private,domain enable=yes"; Flags: runhidden; StatusMsg: "Abriendo puerto UDP {#UdpPort} en red local..."

; Launch ClipSync minimized to tray after setup completes
Filename: "{app}\{#MyAppExeName}"; Description: "Iniciar {#MyAppName} en la bandeja del sistema"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""ClipSync Server (TCP {#HttpPort})"""; Flags: runhidden; RunOnceId: "DelClipSyncTcpRule"
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""ClipSync Discovery (UDP {#UdpPort})"""; Flags: runhidden; RunOnceId: "DelClipSyncUdpRule"

[Code]
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  ResultCode: Integer;
begin
  // Gracefully stop any running ClipSync tray instance before upgrading files
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /IM {#MyAppExeName}', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Result := '';
end;
