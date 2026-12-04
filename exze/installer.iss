; Inno Setup script. Build the exe first (build.bat), then: iscc installer.iss  ->  dist\EXZE-Setup.exe
[Setup]
AppName=EXZE
AppVersion=1.1.0
DefaultDirName={autopf}\EXZE
DefaultGroupName=EXZE
OutputDir=dist
OutputBaseFilename=EXZE-Setup
Compression=lzma2
SolidCompression=yes
SetupIconFile=assets\icon.ico
UninstallDisplayIcon={app}\EXZE.exe
[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"
[Files]
Source: "dist\EXZE.exe"; DestDir: "{app}"; Flags: ignoreversion
[Icons]
Name: "{group}\EXZE"; Filename: "{app}\EXZE.exe"
Name: "{autodesktop}\EXZE"; Filename: "{app}\EXZE.exe"; Tasks: desktopicon
[Run]
Filename: "{app}\EXZE.exe"; Description: "Launch EXZE"; Flags: nowait postinstall skipifsilent
