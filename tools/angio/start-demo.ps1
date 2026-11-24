# Starts the QuickCart demo app with the pinned OpenTelemetry agent aimed at one endpoint.
#
#   powershell -ExecutionPolicy Bypass -File tools\angio\start-demo.ps1 -Graph C:\work\demo.rl
#       [-Endpoint "POST /checkout"] [-ItemsPerCart 50] [-Db h2|postgres]
#
# Steps: build the runner and demo jars if missing -> verify the agent jar against the pinned
# SHA-256 (refuses to start on a mismatch) -> "angio aim" writes the agent config into
# %LOCALAPPDATA%\DevBuddy\angio\live\ -> run the app in this window (Ctrl+C stops it).
# Traces go to %LOCALAPPDATA%\DevBuddy\angio\live\traces.jsonl. Run "angio measure" from another window.
#
# -Db postgres (default h2): first starts a throwaway Postgres container, then the app with the
# "postgres" profile, so every query is a real network round trip. The container:
#   - image pinned by digest ($PgImage); --rm; fixed name $PgName; no host volumes (the image's own
#     anonymous data volume is deleted with the container);
#   - port published on 127.0.0.1 only ($PgPort);
#   - [SEC] a fresh random password per start, handed to docker and the app through environment
#     variables of this process only: never printed, never written to a file, cleared on exit.
# Ctrl+C or the app exiting stops the container.
# No [Parameter()] attributes on purpose: they would add PowerShell's common parameters, whose
# "-db" alias of -Debug would clash with -Db. -Graph is therefore checked by hand below.
param(
    [string]$Graph,
    [string]$Endpoint = 'POST /checkout',
    [ValidateRange(1, 10000)][int]$ItemsPerCart = 0,
    [ValidateSet('h2', 'postgres')][string]$Db = 'h2'
)
$ErrorActionPreference = 'Stop'

# Bump by hand: check with "docker buildx imagetools inspect <tag>" and update both parts together.
$PgImage = 'postgres:18.7-alpine3.24@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71'
$PgName = 'devbuddy-quickcart-pg'
$PgPort = 55432
$PgReadySeconds = 60

function Exit-Start([string]$message) {
    [Console]::Error.WriteLine('error: ' + $message)
    exit 1
}

# Runs docker with its output captured; never throws (PowerShell 5.1 turns native stderr into errors).
function Invoke-Docker([string[]]$dockerArgs) {
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = & docker @dockerArgs 2>&1 | ForEach-Object { "$_" }
        return [pscustomobject]@{ Code = $LASTEXITCODE; Output = @($output) }
    } finally {
        $ErrorActionPreference = $saved
    }
}

function Test-JarHasEntry([string]$jar, [string]$prefix) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($jar)
    try {
        foreach ($e in $zip.Entries) { if ($e.FullName.StartsWith($prefix)) { return $true } }
        return $false
    } finally {
        $zip.Dispose()
    }
}

if (-not $Graph) { Exit-Start '-Graph <g.rl> is required (the graph from "scan --graph")' }

$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$runnerJar = Join-Path $root 'runner\target\devbuddy-runner.jar'
$demoDir = Join-Path $root 'demo\quickcart-demo'
$demoJar = Join-Path $demoDir 'target\quickcart-demo.jar'

# Docker first, so a stopped Docker fails before any build.
if ($Db -eq 'postgres') {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        Exit-Start 'Docker is not installed (docker not found on PATH). Install Docker Desktop, or run with -Db h2.'
    }
    if ((Invoke-Docker @('info', '--format', '{{.ServerVersion}}')).Code -ne 0) {
        Exit-Start 'Docker is not running. Start Docker Desktop and run this again.'
    }
    $existing = Invoke-Docker @('ps', '-a', '--filter', "name=^$PgName`$", '--format', '{{.Names}}')
    if ($existing.Code -ne 0) { Exit-Start 'could not list Docker containers' }
    if ($existing.Output -contains $PgName) {
        Exit-Start ("a container named $PgName already exists (left over from an earlier start?). " +
                "This script never removes containers for you. To remove it: docker rm -f $PgName")
    }
}

if (-not (Test-Path -LiteralPath $runnerJar)) {
    Write-Output 'building the runner ...'
    & (Join-Path $root 'runner\mvnw.cmd') -q -f (Join-Path $root 'runner\pom.xml') -DskipTests package
    if ($LASTEXITCODE -ne 0) { Exit-Start 'runner build failed' }
}
# A demo jar built before the postgres profile existed has no PostgreSQL driver: rebuild it.
$needDemoBuild = -not (Test-Path -LiteralPath $demoJar)
if (-not $needDemoBuild -and $Db -eq 'postgres') {
    $needDemoBuild = -not (Test-JarHasEntry $demoJar 'BOOT-INF/lib/postgresql-')
}
if ($needDemoBuild) {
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

if ($Db -eq 'h2') {
    Write-Output "starting the demo on http://127.0.0.1:8080 with agent $agentJar (Ctrl+C to stop)"
    & java @appArgs
    exit $LASTEXITCODE
}

# --- postgres ---------------------------------------------------------------------------------
$bytes = New-Object byte[] 32
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
# [SEC] Only "-e POSTGRES_PASSWORD" (the name) goes on docker's command line; docker reads the value
# from this process's environment, so it never shows in a process list or in this window.
$env:POSTGRES_PASSWORD = -join ($bytes | ForEach-Object { $_.ToString('x2') })
[Array]::Clear($bytes, 0, $bytes.Length)

$code = 1
$started = $false
try {
    Write-Output "starting Postgres ($PgName on 127.0.0.1:$PgPort) ..."
    $run = Invoke-Docker @('run', '-d', '--rm', '--name', $PgName, '-p', "127.0.0.1:${PgPort}:5432",
            '-e', 'POSTGRES_PASSWORD', '-e', 'POSTGRES_USER=quickcart', '-e', 'POSTGRES_DB=quickcart', $PgImage)
    if ($run.Code -ne 0) {
        $why = ($run.Output | Where-Object { $_ -match 'port is already allocated|bind' } | Select-Object -First 1)
        if ($why) { Exit-Start "could not start Postgres: port $PgPort on 127.0.0.1 is already in use" }
        Exit-Start ('could not start Postgres: ' + (($run.Output | Select-Object -Last 1) -replace '\s+', ' '))
    }
    $started = $true
    # The app gets the same value under its own name; docker no longer needs it.
    $env:DEMO_PG_PASSWORD = $env:POSTGRES_PASSWORD
    Remove-Item Env:POSTGRES_PASSWORD

    # Ready = pg_isready over TCP succeeds; the image's setup-time server listens on the socket only,
    # so this passes only once the real server is up. Polled once a second before any measurement.
    $ready = $false
    for ($i = 0; $i -lt $PgReadySeconds; $i++) {
        $check = Invoke-Docker @('exec', $PgName, 'pg_isready', '-q', '-h', '127.0.0.1', '-U', 'quickcart', '-d', 'quickcart')
        if ($check.Code -eq 0) { $ready = $true; break }
        $alive = Invoke-Docker @('ps', '-q', '--filter', "name=^$PgName`$")
        if (-not ($alive.Output -join '').Trim()) { Exit-Start 'Postgres stopped while starting up' }
        Start-Sleep -Seconds 1
    }
    if (-not $ready) { Exit-Start "Postgres was not ready after $PgReadySeconds seconds" }

    $appArgs += '--spring.profiles.active=postgres'
    Write-Output "starting the demo on http://127.0.0.1:8080 against Postgres with agent $agentJar (Ctrl+C to stop)"
    & java @appArgs
    $code = $LASTEXITCODE
} finally {
    Remove-Item Env:POSTGRES_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:DEMO_PG_PASSWORD -ErrorAction SilentlyContinue
    if ($started) {
        Write-Output "stopping Postgres ($PgName) ..."
        $stop = Invoke-Docker @('stop', $PgName)
        if ($stop.Code -ne 0) {
            [Console]::Error.WriteLine("warning: could not stop $PgName; remove it with: docker rm -f $PgName")
        }
    }
}
exit $code
