# Hosted runner smoke test: install to a custom path, run the installed EXE,
# reinstall, verify identity/settings remain untouched, and remove app/shortcuts.
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$expectedVersion = (Get-Content (Join-Path $root 'package.json') -Raw | ConvertFrom-Json).version
$setup = Join-Path $root 'dist\release\DropBridge-Setup-x64.exe'
$destination = Join-Path $env:RUNNER_TEMP 'DropBridge installer smoke test'
$installArgs = @('/VERYSILENT', '/SUPPRESSMSGBOXES','/SP-', '/NORESTART', '/CURRENTUSER', '/TASKS=desktopicon', ('/DIR="' + $destination + '"'))
$desktopLink = Join-Path ([Environment]::GetFolderPath('DesktopDirectory')) 'DropBridge.lnk'
$menuLink = Join-Path ([Environment]::GetFolderPath('Programs')) 'DropBridge\DropBridge.lnk'
$sendToLink = Join-Path ([Environment]::GetFolderPath('SendTo')) 'DropBridge.lnk'
$shareVerb = 'Registry::HKEY_CURRENT_USER\Software\Classes\*\shell\DropBridge.Share'
$app = Join-Path $destination 'DropBridge.exe'
$uninstaller = Join-Path $destination 'unins000.exe'
$dataDir = Join-Path $env:LOCALAPPDATA 'DropBridge'
$profileFiles = @('device.dpapi', 'preferences.json', 'trusted-devices.json', 'trusted-pairs.dpapi')

function Invoke-Checked([string]$File, [string[]]$ArgsToPass) {
    $proc = Start-Process -FilePath $File -ArgumentList $ArgsToPass -PassThru
    if (!$proc.WaitForExit(180000)) {
        Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
        throw "$File exceeded the 180-second smoke-test timeout"
    }
    if ($proc.ExitCode -ne 0) { throw "$File exited with code $($proc.ExitCode)" }
}
function Assert-Installed {
    foreach ($path in @($app, $uninstaller, $desktopLink, $menuLink, $sendToLink)) {
        if (!(Test-Path $path)) { throw "Missing installed file or shortcut: $path" }
    }
    if ((Get-Item $app).VersionInfo.ProductVersion -ne $expectedVersion) { throw 'Installed EXE version metadata does not match package.json' }
    $target = (New-Object -ComObject WScript.Shell).CreateShortcut($desktopLink).TargetPath
    if ($target -ne $app) { throw "Wrong shortcut target: $target" }
    $sendTo = (New-Object -ComObject WScript.Shell).CreateShortcut($sendToLink)
    if ($sendTo.TargetPath -ne $app -or $sendTo.Arguments -ne '--share --') {
        throw 'Explorer Send To shortcut path or arguments incorrect'
    }
    if (!(Test-Path -LiteralPath $shareVerb)) { throw 'Explorer share verb is missing' }
    $command = (Get-Item -LiteralPath ($shareVerb + '\command')).GetValue('')
    if ($command -ne ('"' + $app + '" --share -- "%1"')) {
        throw "Wrong Explorer share verb command: $command"
    }
    $report = Join-Path $env:RUNNER_TEMP 'dropbridge-installed-self-test.txt'
    Remove-Item $report -ErrorAction SilentlyContinue
    try {
        Invoke-Checked $app @('--self-test', ('"' + $report + '"'))
    } finally {
        if (Test-Path "$report.trace.txt") { Get-Content "$report.trace.txt" }
        if (Test-Path $report) { Get-Content $report }
    }
    if (!(Test-Path $report)) { throw 'Installed app did not create its self-test report' }
    Get-Content $report
}
function Assert-ProfileUnchanged {
    foreach ($name in $profileFiles) {
        $path = Join-Path $dataDir $name
        if (!(Test-Path $path) -or (Get-FileHash $path -Algorithm SHA256).Hash -ne $before[$name]) {
            throw "Upgrade/uninstall changed profile data: $name"
        }
    }
}

Push-Location $root
try {
    # Seed a realistic persistent identity/settings in the ephemeral runner user's profile.
    if (Test-Path $dataDir) { throw "Unexpected pre-existing profile on clean test runner: $dataDir" }
    python -c "from desktop.identity import DeviceIdentity; from desktop.preferences import Preferences; i=DeviceIdentity(); p=Preferences(i.directory); p.set_theme('dark'); p.set_pair_preferences({'remember':False}); i.revoke('a'*64); i.save_pairs()"
    if ($LASTEXITCODE -ne 0) { throw 'Unable to create test user profile' }
    $before = @{}
    foreach ($name in $profileFiles) { $before[$name] = (Get-FileHash (Join-Path $dataDir $name) -Algorithm SHA256).Hash }

    try {
        Invoke-Checked $setup ($installArgs + ('/LOG="' + (Join-Path $env:RUNNER_TEMP 'dropbridge-install.log') + '"'))
        Assert-Installed
        Assert-ProfileUnchanged
        Invoke-Checked $setup ($installArgs + ('/LOG="' + (Join-Path $env:RUNNER_TEMP 'dropbridge-upgrade.log') + '"'))
        Assert-Installed
        Assert-ProfileUnchanged
        Invoke-Checked $uninstaller @('/VERYSILENT','/SUPPRESSMSGBOXES','/NORESTART', ('/LOG="' + (Join-Path $env:RUNNER_TEMP 'dropbridge-uninstall.log') + '"'))
        foreach ($path in @($app, $desktopLink, $menuLink, $sendToLink)) {
            if (Test-Path $path) { throw "Uninstaller did not remove: $path" }
        }
        if (Test-Path -LiteralPath $shareVerb) { throw 'Uninstall did not remove Explorer share verb' }
        Assert-ProfileUnchanged
        Write-Host 'Windows installer smoke passed: custom folder, shortcuts, installed self-test, reinstall, identity/settings preservation, uninstall.'
    } finally {
        foreach ($log in @(Get-ChildItem $env:RUNNER_TEMP -Filter 'dropbridge-*.log')) { Get-Content $log.FullName -Tail 35 }
    }
} finally {
    Pop-Location
}
