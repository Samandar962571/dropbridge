# Run from a Windows checkout after building dist/DropBridge with PyInstaller.
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Push-Location $root
try {
    $version = (Get-Content package.json -Raw | ConvertFrom-Json).version
    if ($version -notmatch '^(\d+\.\d+\.\d+)(?:-[0-9A-Za-z.-]+)?$') {
        throw "Expected a valid numeric app version in package.json: $version"
    }
    $numeric = $Matches[1]
    if (!(Test-Path 'dist\DropBridge\DropBridge.exe')) { throw 'Build the portable package first.' }

    # Preserve the project license in both portable and installed distributions.
    Copy-Item -Path 'LICENSE' -Destination 'dist\DropBridge\LICENSE' -Force

    # Official Microsoft Evergreen Bootstrapper (see the Microsoft WebView2 deployment docs).
    # The URL follows new releases, so verify the publisher signature instead of a stale fixed hash.
    $staging = New-Item -Path 'build\installer' -ItemType Directory -Force
    $bootstrapper = Join-Path $staging.FullName 'MicrosoftEdgeWebview2Setup.exe'
    Invoke-WebRequest -Uri 'https://go.microsoft.com/fwlink/p/?LinkId=2124703' -OutFile $bootstrapper
    $sign = Get-AuthenticodeSignature -FilePath $bootstrapper
    if ($sign.Status -ne 'Valid' -or $null -eq $sign.SignerCertificate -or
        $sign.SignerCertificate.Subject -notmatch '(^|,\s*)CN=Microsoft Corporation(,|$)') {
        throw "Refusing to package WebView2 bootstrapper: Authenticode status $($sign.Status), signer $($sign.SignerCertificate.Subject)"
    }
    Write-Host "Verified Microsoft WebView2 bootstrapper SHA-256: $((Get-FileHash $bootstrapper -Algorithm SHA256).Hash)"

    $iscc = (Get-Command ISCC.exe -ErrorAction SilentlyContinue).Source
    if (!$iscc) {
        $iscc = Join-Path ${env:ProgramFiles(x86)} 'Inno Setup 6\ISCC.exe'
    }
    if (!(Test-Path $iscc)) {
        choco install innosetup --yes --no-progress
        if ($LASTEXITCODE -ne 0) { throw 'Inno Setup installation failed.' }
    }
    if (!(Test-Path $iscc)) { throw 'Inno Setup compiler not found.' }
    $release = New-Item -Path 'dist\release' -ItemType Directory -Force
    & $iscc "/DAppVersion=$version" "/DAppVersionNumeric=$numeric" 'installers\windows\DropBridge.iss'
    if ($LASTEXITCODE -ne 0) { throw 'Inno Setup compiler failed.' }
    $setup = Join-Path $release.FullName 'DropBridge-Setup-x64.exe'
    if (!(Test-Path $setup)) { throw 'Installer output missing.' }

    # Portable ZIP is an optional advanced download; Setup is recommended.
    $portable = Join-Path $release.FullName 'DropBridge-Portable-x64.zip'
    Compress-Archive -Path 'dist\DropBridge' -DestinationPath $portable -CompressionLevel Optimal -Force
    @($setup, $portable) | ForEach-Object {
        $hash = (Get-FileHash -Path $_ -Algorithm SHA256).Hash.ToLowerInvariant()
        "$hash  $([IO.Path]::GetFileName($_))"
    } | Set-Content -Path (Join-Path $release.FullName 'SHA256SUMS.txt') -Encoding ascii
    Get-ChildItem $release.FullName | Select-Object Name, Length
} finally {
    Pop-Location
}
