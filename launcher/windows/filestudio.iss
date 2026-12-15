; Inno Setup script for FileStudio. Built by `java Build.java installer` on Windows (needs Inno Setup 6.3 or newer).
; Defines passed in: AppVersion (digits), DisplayVersion, SourceDir (jpackage app image), OutputDir, OutputName, Arch.
;
; Installs for the current user only (no administrator rights), because FileStudio writes module updates into its own
; data folder and the updater must be able to replace files. Installing again over an existing copy upgrades it.
; Not code-signed: Windows SmartScreen may warn that the publisher is unknown.

#ifndef AppVersion
  #define AppVersion "0.0.0"
#endif
#ifndef DisplayVersion
  #define DisplayVersion AppVersion
#endif
#ifndef SourceDir
  #error SourceDir is required
#endif
#ifndef OutputDir
  #define OutputDir "."
#endif
#ifndef OutputName
  #define OutputName "FileStudio-setup"
#endif
#ifndef Arch
  #define Arch "x64compatible"
#endif

[Setup]
; Never change this id: it is how an upgrade finds the copy it replaces.
AppId={{5355D8A5-97BE-4664-81EF-9CE08F064DC1}
AppName=FileStudio
AppVersion={#DisplayVersion}
VersionInfoVersion={#AppVersion}
AppPublisher=Vitalsoft
DefaultDirName={autopf}\FileStudio
DefaultGroupName=FileStudio
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=
ArchitecturesAllowed={#Arch}
ArchitecturesInstallIn64BitMode={#Arch}
OutputDir={#OutputDir}
OutputBaseFilename={#OutputName}
SetupIconFile=filestudio.ico
UninstallDisplayIcon={app}\FileStudio.exe
LicenseFile=..\..\LICENSE
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
; Close a running FileStudio during an upgrade instead of failing on locked files, and do not reboot.
CloseApplications=yes
RestartApplications=no
CloseApplicationsFilter=FileStudio.exe,*.dll,*.exe

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a &desktop shortcut"; GroupDescription: "Shortcuts:"; Flags: unchecked

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
Name: "{autoprograms}\FileStudio"; Filename: "{app}\FileStudio.exe"
Name: "{autodesktop}\FileStudio"; Filename: "{app}\FileStudio.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\FileStudio.exe"; Description: "Start FileStudio"; Flags: nowait postinstall skipifsilent
; An update started from inside FileStudio runs silently: start the new version again afterwards.
Filename: "{app}\FileStudio.exe"; Flags: nowait skipifnotsilent

[Code]
// Settings, history and module updates live in %APPDATA%\FileStudio, not in the program folder. An uninstall keeps them
// unless the person says otherwise, and a silent uninstall always keeps them.
procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  DataDir: String;
begin
  if CurUninstallStep = usPostUninstall then
  begin
    DataDir := ExpandConstant('{userappdata}\FileStudio');
    if DirExists(DataDir) and not UninstallSilent then
    begin
      if MsgBox('Also delete your FileStudio settings, history and downloaded module updates?' + #13#10 + DataDir,
                mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES then
        DelTree(DataDir, True, True, True);
    end;
  end;
end;
