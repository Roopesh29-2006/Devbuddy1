# Tests for ports.ps1 (run by hand: powershell -ExecutionPolicy Bypass -File tools\angio\test-ports.ps1).
# A stub listener on a free loopback port stands in for a running app. Exit 0 = all passed.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'ports.ps1')
$failed = 0
function Check([bool]$ok, [string]$what) {
    if ($ok) { Write-Output "ok   $what" } else { Write-Output "FAIL $what"; $script:failed++ }
}

$stub = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, 0)
$stub.Start()
try {
    $busy = $stub.LocalEndpoint.Port
    # A port that was free a moment ago (bound and released), for the "free" case.
    $probe = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, 0)
    $probe.Start(); $free = $probe.LocalEndpoint.Port; $probe.Stop()

    Check ((Get-BusyPorts @($busy)) -contains $busy) 'a port with a listener is busy'
    Check ((Get-BusyPorts @($free)).Count -eq 0) 'a port without a listener is free'
    Check ((Get-BusyPorts @($free, $busy)) -join ',' -eq "$busy") 'only the busy one of two is reported'

    $m = @(Get-BusyPortMessages @($free, $busy) @{ $busy = 'the app' })
    Check ($m.Count -eq 1) 'one message per busy port'
    Check ($m[0] -like "port $busy is already in use (needed for the app). Find the process with: Get-NetTCPConnection -LocalPort $busy -State Listen*") 'the message names the port and how to find the process'
    Check (@(Get-BusyPortMessages @($free) @{}).Count -eq 0) 'no message when every port is free'
} finally {
    $stub.Stop()
}

# start-demo.ps1 checks the ports before it builds, starts Docker or starts anything else.
$script = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'start-demo.ps1')
$check = $script.IndexOf('Get-BusyPortMessages')
Check ($check -gt 0) 'start-demo.ps1 checks the ports'
foreach ($later in @("Invoke-Docker @('info'", "Invoke-Docker @('run'", 'building the runner', '& java @appArgs')) {
    Check ($check -lt $script.IndexOf($later)) "the port check comes before: $later"
}

if ($failed -gt 0) { Write-Output "$failed failed"; exit 1 }
Write-Output 'all passed'
