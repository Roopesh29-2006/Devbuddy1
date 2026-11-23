# Downloads the pinned OpenTelemetry Java agent and verifies its SHA-256 before keeping it.
#
#   powershell -ExecutionPolicy Bypass -File tools\angio\fetch-agent.ps1
#
# The version, URL and hash come from otel-agent.properties next to this script (committed).
# The jar goes to %LOCALAPPDATA%\DevBuddy\otel\<version>\opentelemetry-javaagent.jar, outside
# the repository; it is never committed. On a hash mismatch the download is deleted and the
# script exits 1. An existing jar is re-hashed; a wrong one is refused, never silently replaced.
$ErrorActionPreference = 'Stop'

function Exit-Fetch([string]$message, [int]$code) {
    [Console]::Error.WriteLine('error: ' + $message)
    exit $code
}

$pins = @{}
foreach ($line in Get-Content -LiteralPath (Join-Path $PSScriptRoot 'otel-agent.properties')) {
    if ($line -match '^\s*([a-z0-9]+)=(.+)$') { $pins[$Matches[1]] = $Matches[2].Trim() }
}
foreach ($k in 'version', 'url', 'sha256') {
    if (-not $pins.ContainsKey($k)) { Exit-Fetch "otel-agent.properties has no $k" 2 }
}
if ($pins.url -notmatch '^https://github\.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/') {
    Exit-Fetch 'otel-agent.properties url is not an official release URL' 2
}
if (-not $env:LOCALAPPDATA) { Exit-Fetch 'LOCALAPPDATA is not set' 2 }

$dir = Join-Path $env:LOCALAPPDATA ('DevBuddy\otel\' + $pins.version)
$jar = Join-Path $dir 'opentelemetry-javaagent.jar'
$want = $pins.sha256.ToLowerInvariant()

if (Test-Path -LiteralPath $jar) {
    $have = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($have -eq $want) { Write-Output "agent already present and verified: $jar"; exit 0 }
    Exit-Fetch "existing agent jar has the wrong SHA-256; refusing to use it. Delete $jar and run again." 1
}

New-Item -ItemType Directory -Force -Path $dir | Out-Null
$tmp = Join-Path $dir ('.download-' + [guid]::NewGuid().ToString('N') + '.part')
try {
    Write-Output "downloading $($pins.url)"
    $ProgressPreference = 'SilentlyContinue'
    Invoke-WebRequest -Uri $pins.url -OutFile $tmp -UseBasicParsing
    $have = (Get-FileHash -LiteralPath $tmp -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($have -ne $want) {
        Exit-Fetch "SHA-256 mismatch: expected $want, got $have. The download was deleted." 1
    }
    Move-Item -LiteralPath $tmp -Destination $jar
    Write-Output "verified (sha256 $want): $jar"
    exit 0
} finally {
    if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force }
}
