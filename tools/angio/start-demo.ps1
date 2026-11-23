# Starts the QuickCart demo app with the pinned OpenTelemetry agent aimed at one endpoint.
#
#   powershell -ExecutionPolicy Bypass -File tools\angio\start-demo.ps1 -Graph C:\work\demo.rl
#       [-Endpoint "POST /checkout"] [-ItemsPerCart 50]
#
# Steps: build the runner and demo jars if missing -> verify the agent jar against the pinned
# SHA-256 (refuses to start on a mismatch) -> "angio aim" writes the agent config into
# %LOCALAPPDATA%\DevBuddy\angio\live\ -> run the app in this window (Ctrl+C stops it).
# Traces go to %LOCALAPPDATA%\DevBuddy\angio\live\traces.jsonl. Run "angio measure" from another window.
param(
    [Parameter(Mandatory = $true)][string]$Graph,
    [string]$Endpoint = 'POST /checkout',
    [ValidateRange(1, 10000)][int]$ItemsPerCart = 0
)
$ErrorActionPreference = 'Stop'

function Exit-Start([string]$message) {
    [Console]::Error.WriteLine('error: ' + $message)
    exit 1
}

$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$runnerJar = Join-Path $root 'runner\target\devbuddy-runner.jar'
$demoDir = Join-Path $root 'demo\quickcart-demo'
$demoJar = Join-Path $demoDir 'target\quickcart-demo.jar'

if (-not (Test-Path -LiteralPath $runnerJar)) {
    Write-Output 'building the runner ...'
    & (Join-Path $root 'runner\mvnw.cmd') -q -f (Join-Path $root 'runner\pom.xml') -DskipTests package
    if ($LASTEXITCODE -ne 0) { Exit-Start 'runner build failed' }
}
if (-not (Test-Path -LiteralPath $demoJar)) {
    Write-Output 'building the demo app ...'
    & (Join-Path $demoDir 'mvnw.cmd') -q -f (Join-Path $demoDir 'pom.xml') -DskipTests package
    if ($LASTEXITCODE -ne 0) { Exit-Start 'demo build failed' }
}

# [SEC] The jar is hashed by the runner right before launch; a mismatch stops here.
$agentJar = & java -jar $runnerJar angio verify-agent
if ($LASTEXITCODE -ne 0) { Exit-Start 'agent jar check failed; run tools\angio\fetch-agent.ps1' }
$agentJar = ($agentJar | Select-Object -Last 1).Trim()

& java -jar $runnerJar angio aim --graph $Graph --endpoint $Endpoint | Out-Null
if ($LASTEXITCODE -ne 0) { Exit-Start 'angio aim failed' }

$config = Join-Path $env:LOCALAPPDATA 'DevBuddy\angio\live\otel.yaml'
if (-not (Test-Path -LiteralPath $config)) { Exit-Start "agent config not found at $config" }

$appArgs = @("-javaagent:$agentJar", "-Dotel.config.file=$config", '-jar', $demoJar)
if ($ItemsPerCart -gt 0) { $appArgs += "--demo.items-per-cart=$ItemsPerCart" }
Write-Output "starting the demo on http://127.0.0.1:8080 with agent $agentJar (Ctrl+C to stop)"
& java @appArgs
exit $LASTEXITCODE
