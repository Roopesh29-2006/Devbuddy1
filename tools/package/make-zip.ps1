# Builds the DevBuddy package: dist\devbuddy-<version>.zip with the jar, the launchers, the README and the
# pinned OpenTelemetry agent in lib\ (checked against tools\angio\otel-agent.properties before it goes in).
#
#   powershell -ExecutionPolicy Bypass -File tools\package\make-zip.ps1 [-SkipBuild] [-Online]
#
# -SkipBuild uses the jar already in agent\target. Without -Online Maven runs offline. The agent jar is taken from
# DevBuddy's data folder; when it is missing, tools\angio\fetch-agent.ps1 downloads and verifies it first.
param([switch]$SkipBuild, [switch]$Online)
$ErrorActionPreference = 'Stop'

function Exit-Package([string]$message) {
    [Console]::Error.WriteLine('error: ' + $message)
    exit 1
}

$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$mvnFlags = @('-q', '-DskipTests')
if (-not $Online) { $mvnFlags = @('-o') + $mvnFlags }

if (-not $SkipBuild) {
    Write-Output 'Building DevBuddy (tests are run separately)...'
    Push-Location (Join-Path $repo 'runner'); & .\mvnw.cmd @mvnFlags clean install; $rc = $LASTEXITCODE; Pop-Location
    if ($rc -ne 0) { Exit-Package 'runner build failed' }
    Push-Location (Join-Path $repo 'agent'); & .\mvnw.cmd @mvnFlags clean package; $rc = $LASTEXITCODE; Pop-Location
    if ($rc -ne 0) { Exit-Package 'agent build failed' }
}
$jar = Join-Path $repo 'agent\target\devbuddy-agent.jar'
if (-not (Test-Path -LiteralPath $jar)) { Exit-Package 'agent\target\devbuddy-agent.jar not found; build first' }

# version from the agent pom (its own <version>, the first after <artifactId>devbuddy-agent)
$pom = Get-Content -LiteralPath (Join-Path $repo 'agent\pom.xml') -Raw
if ($pom -notmatch '<artifactId>devbuddy-agent</artifactId>\s*<version>([^<]+)</version>') { Exit-Package 'no version in agent\pom.xml' }
$version = $Matches[1] -replace '-SNAPSHOT$', ''

# the pinned OpenTelemetry agent
$pins = @{}
foreach ($line in Get-Content -LiteralPath (Join-Path $repo 'tools\angio\otel-agent.properties')) {
    if ($line -match '^\s*([a-z0-9]+)=(.+)$') { $pins[$Matches[1]] = $Matches[2].Trim() }
}
$otel = Join-Path $env:LOCALAPPDATA ('DevBuddy\otel\' + $pins.version + '\opentelemetry-javaagent.jar')
if (-not (Test-Path -LiteralPath $otel)) {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $repo 'tools\angio\fetch-agent.ps1')
    if ($LASTEXITCODE -ne 0) { Exit-Package 'the OpenTelemetry agent could not be fetched' }
}
$have = (Get-FileHash -LiteralPath $otel -Algorithm SHA256).Hash.ToLowerInvariant()
if ($have -ne $pins.sha256.ToLowerInvariant() -or (Get-Item -LiteralPath $otel).Length -ne [long]$pins.size) {
    Exit-Package 'the OpenTelemetry agent does not match the pinned SHA-256 and size; refusing to package it'
}

$dist = Join-Path $repo 'dist'
$name = 'devbuddy-' + $version
$stage = Join-Path $dist $name
$zip = Join-Path $dist ($name + '.zip')
if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
New-Item -ItemType Directory -Force -Path (Join-Path $stage 'lib') | Out-Null

Copy-Item -LiteralPath $jar -Destination (Join-Path $stage 'devbuddy-agent.jar')
Copy-Item -LiteralPath $otel -Destination (Join-Path $stage 'lib\opentelemetry-javaagent.jar')
foreach ($f in 'README.txt', 'devbuddy.cmd', 'devbuddy') {
    Copy-Item -LiteralPath (Join-Path $repo ('packaging\' + $f)) -Destination (Join-Path $stage $f)
}

$sums = foreach ($f in 'devbuddy-agent.jar', 'lib/opentelemetry-javaagent.jar', 'devbuddy.cmd', 'devbuddy', 'README.txt') {
    (Get-FileHash -LiteralPath (Join-Path $stage $f) -Algorithm SHA256).Hash.ToLowerInvariant() + '  ' + $f
}
[IO.File]::WriteAllText((Join-Path $stage 'SHA256SUMS.txt'), ($sums -join "`n") + "`n", (New-Object Text.UTF8Encoding $false))

# Entries are added one by one with forward-slash names (Windows PowerShell's ZipFile writes backslashes, which
# Mac and Linux unzip as file names). A fresh 250 MB jar may still be held by a virus scan, so a few tries.
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$files = Get-ChildItem -LiteralPath $stage -Recurse -File
for ($try = 1; ; $try++) {
    try {
        $archive = [IO.Compression.ZipFile]::Open($zip, [IO.Compression.ZipArchiveMode]::Create)
        try {
            foreach ($f in $files) {
                $entry = $name + '/' + $f.FullName.Substring($stage.Length + 1).Replace('\', '/')
                [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $f.FullName, $entry, [IO.Compression.CompressionLevel]::Optimal)
            }
        } finally { $archive.Dispose() }
        break
    } catch [IO.IOException] {
        if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
        if ($try -ge 5) { Exit-Package 'the package files stayed locked by another program; run again' }
        Start-Sleep -Seconds 3
    }
}
$mb = [math]::Round((Get-Item -LiteralPath $zip).Length / 1MB, 1)
Write-Output "Package: dist\$name.zip ($mb MB)"
