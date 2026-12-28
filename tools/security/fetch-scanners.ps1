# Downloads the pinned scanners of "devbuddy security" (Windows x64): Gitleaks and Trivy. Each file's
# SHA-256 is verified before it is kept.
#
#   powershell -ExecutionPolicy Bypass -File tools\security\fetch-scanners.ps1 [-DataDir <folder>]
#
# The versions, URLs and hashes come from gitleaks.properties and trivy.properties next to this script
# (committed). The programs go to <DataDir>\tools\<name>\<version>\<name>.exe, outside the repository; they
# are never committed. DataDir is %LOCALAPPDATA%\DevBuddy unless given; with another folder, start DevBuddy
# with java -Ddevbuddy.data.dir=<folder>. On a hash mismatch the download is deleted and the script exits 1.
# An existing program is re-hashed; a wrong one is refused, never silently replaced.
param([string]$DataDir = '')
$ErrorActionPreference = 'Stop'

function Exit-Fetch([string]$message, [int]$code) {
    [Console]::Error.WriteLine('error: ' + $message)
    exit $code
}

function Get-Sha([string]$file) {
    return (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Install-Scanner([string]$name, [string]$urlPrefix) {
    $pins = @{}
    foreach ($line in Get-Content -LiteralPath (Join-Path $PSScriptRoot "$name.properties")) {
        if ($line -match '^\s*([a-z0-9]+)=(.+)$') { $pins[$Matches[1]] = $Matches[2].Trim() }
    }
    foreach ($k in 'version', 'url', 'sha256', 'exesha256') {
        if (-not $pins.ContainsKey($k)) { Exit-Fetch "$name.properties has no $k" 2 }
    }
    if (-not $pins.url.StartsWith($urlPrefix, [StringComparison]::Ordinal)) {
        Exit-Fetch "$name.properties url is not an official release URL" 2
    }

    $dir = Join-Path $DataDir "tools\$name\$($pins.version)"
    $exe = Join-Path $dir "$name.exe"
    if (Test-Path -LiteralPath $exe) {
        if ((Get-Sha $exe) -eq $pins.exesha256) { Write-Output "$name already present and verified: $exe"; return }
        Exit-Fetch "existing $name.exe has the wrong SHA-256; refusing to use it. Delete $exe and run again." 1
    }

    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $id = [guid]::NewGuid().ToString('N')
    $zip = Join-Path $dir ".download-$id.zip"
    $part = Join-Path $dir ".$name-$id.part"
    try {
        Write-Output "downloading $($pins.url)"
        $ProgressPreference = 'SilentlyContinue'
        Invoke-WebRequest -Uri $pins.url -OutFile $zip -UseBasicParsing
        $have = Get-Sha $zip
        if ($have -ne $pins.sha256) { Exit-Fetch "$name SHA-256 mismatch: expected $($pins.sha256), got $have. The download was deleted." 1 }
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $archive = [IO.Compression.ZipFile]::OpenRead($zip)
        try {
            $entry = $archive.GetEntry("$name.exe")
            if ($null -eq $entry) { throw "the release zip has no $name.exe" }
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $part)
        } finally {
            $archive.Dispose()
        }
        $have = Get-Sha $part
        if ($have -ne $pins.exesha256) { Exit-Fetch "$name.exe SHA-256 mismatch: expected $($pins.exesha256), got $have. It was deleted." 1 }
        Move-Item -LiteralPath $part -Destination $exe
        Write-Output "verified (sha256 $($pins.exesha256)): $exe"
    } finally {
        foreach ($f in $zip, $part) { if (Test-Path -LiteralPath $f) { Remove-Item -LiteralPath $f -Force } }
    }
}

if (-not $DataDir) {
    if (-not $env:LOCALAPPDATA) { Exit-Fetch 'LOCALAPPDATA is not set' 2 }
    $DataDir = Join-Path $env:LOCALAPPDATA 'DevBuddy'
}
Install-Scanner 'gitleaks' 'https://github.com/gitleaks/gitleaks/releases/download/'
Install-Scanner 'trivy' 'https://github.com/aquasecurity/trivy/releases/download/'
exit 0
