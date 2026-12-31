# Optional local test integration for the source desktop app; installed
# DropBridge Setup automatically registers its own normal Explorer entries.
param([switch]$Remove)
$ErrorActionPreference = 'Stop'
$link = Join-Path ([Environment]::GetFolderPath('SendTo')) 'DropBridge (local test).lnk'
if ($Remove) {
    if (Test-Path -LiteralPath $link) { Remove-Item -LiteralPath $link }
    Write-Host 'Removed the local-test Send To shortcut. The installed app is unchanged.'
    exit 0
}
$root = (Resolve-Path $PSScriptRoot).Path
$python = Join-Path $root '.desktop-venv\Scripts\pythonw.exe'
if (!(Test-Path -LiteralPath $python)) { throw 'First run START-DESKTOP-WINDOWS.bat once to set up its private Python environment.' }
$shortcut = (New-Object -ComObject WScript.Shell).CreateShortcut($link)
$shortcut.TargetPath = $python
$shortcut.Arguments = '-m desktop.main --share --'
$shortcut.WorkingDirectory = $root
$shortcut.IconLocation = (Join-Path $root 'web\dropbridge.ico') + ',0'
$shortcut.Description = 'Review selected files in the local-test DropBridge'
$shortcut.Save()
Write-Host 'Ready. Explorer -> right click one or more files -> Show more options -> Send to -> DropBridge (local test).'
Write-Host 'Remove this only-test shortcut with -Remove. Installed app shortcuts are unchanged.'
