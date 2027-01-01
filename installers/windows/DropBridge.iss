; DropBridge Windows x64 per-user installer. Built by build-installer.ps1.
#ifndef AppVersion
  #error AppVersion is required
#endif
#ifndef AppVersionNumeric
  #error AppVersionNumeric is required
#endif
#define AppExe "DropBridge.exe"
#define RuntimeInstaller "MicrosoftEdgeWebview2Setup.exe"

[Setup]
; Keep this ID unchanged across releases so upgrades use the existing installation.
AppId={{AA6EC50E-9502-4E34-8B9B-CACB0A6C3C04}
AppName=DropBridge
AppVersion={#AppVersion}
AppPublisher=DropBridge
AppPublisherURL=https://github.com/Samandar962571/dropbridge
AppSupportURL=https://github.com/Samandar962571/dropbridge/issues
AppUpdatesURL=https://github.com/Samandar962571/dropbridge/releases
DefaultDirName={localappdata}\Programs\DropBridge
DefaultGroupName=DropBridge
PrivilegesRequired=lowest
ArchitecturesAllowed=x64os
ArchitecturesInstallIn64BitMode=x64os
MinVersion=10.0
DisableDirPage=no
DisableProgramGroupPage=yes
AllowNoIcons=no
UsePreviousAppDir=yes
UsePreviousTasks=yes
WizardStyle=modern
SetupIconFile=..\..\web\dropbridge.ico
UninstallDisplayIcon={app}\{#AppExe}
UninstallDisplayName=DropBridge
AppMutex=Local\DropBridgeDesktopV2
SetupMutex=Local\DropBridgeSetup
CloseApplications=yes
RestartApplications=no
Compression=lzma2/max
SolidCompression=yes
OutputDir=..\..\dist\release
OutputBaseFilename=DropBridge-Setup-x64
VersionInfoVersion={#AppVersionNumeric}
VersionInfoProductName=DropBridge
VersionInfoDescription=DropBridge Windows Setup

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Additional shortcuts:"; Flags: unchecked

[Files]
; Only extracted if the shared WebView2 Runtime is missing. Embedded bootstrapper
; is downloaded from Microsoft and Authenticode-verified on the build runner.
Source: "..\..\build\installer\{#RuntimeInstaller}"; Flags: dontcopy
Source: "..\..\dist\DropBridge\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\DropBridge"; Filename: "{app}\{#AppExe}"; WorkingDir: "{app}"
Name: "{group}\Uninstall DropBridge"; Filename: "{uninstallexe}"
Name: "{userdesktop}\DropBridge"; Filename: "{app}\{#AppExe}"; WorkingDir: "{app}"; Tasks: desktopicon
; Classic Windows Explorer multi-file Send To action, per-user and no elevation.
Name: "{usersendto}\DropBridge"; Filename: "{app}\{#AppExe}"; Parameters: "--share --"; WorkingDir: "{app}"

[Registry]
; Classic static Explorer verb (Windows 11: Show more options). Quoted executable
; and argument avoid shell expansion. Each invocation is queued to the same app.
Root: HKCU; Subkey: "Software\Classes\*\shell\DropBridge.Share"; ValueType: string; ValueName: ""; ValueData: "Share with DropBridge"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\*\shell\DropBridge.Share"; ValueType: string; ValueName: "Icon"; ValueData: "{app}\{#AppExe},0"
Root: HKCU; Subkey: "Software\Classes\*\shell\DropBridge.Share"; ValueType: string; ValueName: "MultiSelectModel"; ValueData: "Document"
Root: HKCU; Subkey: "Software\Classes\*\shell\DropBridge.Share\command"; ValueType: string; ValueName: ""; ValueData: """{app}\{#AppExe}"" --share -- ""%1"""


[Run]
Filename: "{app}\{#AppExe}"; Description: "Launch DropBridge"; WorkingDir: "{app}"; Flags: nowait postinstall skipifsilent unchecked; Check: not IsDropBridgeUpdate
Filename: "{app}\{#AppExe}"; WorkingDir: "{app}"; Flags: nowait; Check: IsDropBridgeUpdate

[Code]
const
  RuntimeKey = 'Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}';

function IsDropBridgeUpdate(): Boolean;
begin
  Result := ExpandConstant('{param:DROPBRIDGERESTART|0}') = '1';
end;


function RuntimeVersionPresent(RootKey: Integer): Boolean;
var
  Version: String;
begin
  Result := RegQueryStringValue(RootKey, RuntimeKey, 'pv', Version) and
    (Trim(Version) <> '') and (Version <> '0.0.0.0');
end;

function RuntimePresent(): Boolean;
begin
  { Microsoft documents the 32-bit HKLM registry view and the current user key. }
  Result := RuntimeVersionPresent(HKLM32) or RuntimeVersionPresent(HKCU);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  ExitCode: Integer;
  RuntimeStatus: String;
begin
  Result := '';
  if RuntimePresent() then begin
    Log('Microsoft Edge WebView2 Runtime is already installed.');
    Exit;
  end;

  RuntimeStatus := WizardForm.StatusLabel.Caption;
  WizardForm.StatusLabel.Caption := 'Installing Microsoft Edge WebView2 Runtime. Internet access is required only for this prerequisite.';
  try
    try
      Log('Microsoft Edge WebView2 Runtime missing; running the embedded Microsoft bootstrapper.');
      ExtractTemporaryFile('{#RuntimeInstaller}');
      if not Exec(ExpandConstant('{tmp}\{#RuntimeInstaller}'), '/silent /install', '',
        SW_HIDE, ewWaitUntilTerminated, ExitCode) then begin
        Result := 'Could not start Microsoft Edge WebView2 Runtime setup. ' +
          'Connect to the internet and retry. (' + SysErrorMessage(ExitCode) + ')';
      end else if not RuntimePresent() then begin
        Result := 'Microsoft Edge WebView2 Runtime could not be installed (code ' + IntToStr(ExitCode) + '). ' +
          'Connect to the internet, retry Setup, or install the Runtime from https://developer.microsoft.com/microsoft-edge/webview2/.';
      end else begin
        Log('Microsoft Edge WebView2 Runtime detected after installation; setup exit code ' + IntToStr(ExitCode));
      end;
    except
      Result := 'Unable to prepare Microsoft Edge WebView2 Runtime: ' + GetExceptionMessage +
        '. Retry DropBridge Setup after connecting to the internet.';
    end;
  finally
    WizardForm.StatusLabel.Caption := RuntimeStatus;
  end;
end;

{ The download folder is distinct from the application installation directory. }
var
  SaveModePage: TInputOptionWizardPage;
  SaveFolderPage: TInputDirWizardPage;

procedure InitializeWizard;
begin
  SaveModePage := CreateInputOptionPage(wpSelectDir, 'Received files',
    'Choose a default save location', 'You can change this later in Transfers.', True, False);
  SaveModePage.Add('Always ask where to save');
  SaveModePage.Add('Use a custom folder');
  SaveModePage.SelectedValueIndex := 0;
  SaveFolderPage := CreateInputDirPage(SaveModePage.ID, 'Download folder',
    'Choose where received files are saved', 'This is separate from the application folder.',
    False, '');
  SaveFolderPage.Add('Received files folder:');
  SaveFolderPage.Values[0] := ExpandConstant('{userdocs}\DropBridge');
end;

function ShouldSkipPage(PageID: Integer): Boolean;
begin
  Result := (PageID = SaveFolderPage.ID) and (SaveModePage.SelectedValueIndex = 0);
end;

procedure CurStepChanged(CurStep: TSetupStep);
var Folder: String;
begin
  if CurStep = ssPostInstall then begin
    Folder := '';
    if SaveModePage.SelectedValueIndex = 1 then begin
      Folder := Trim(SaveFolderPage.Values[0]);
      if (Folder = '') or not ForceDirectories(Folder) then
        RaiseException('Could not create the received-files folder. Change it in DropBridge Transfers.');
    end;
    { One-time handoff. The app consumes this value on next launch. }
    RegWriteStringValue(HKCU, 'Software\DropBridge', 'InitialSaveFolder', Folder);
  end;
end;
