# Starts the QuickCart demo app with the pinned OpenTelemetry agent aimed at one endpoint.
#
#   powershell -ExecutionPolicy Bypass -File tools\angio\start-demo.ps1 -Graph C:\work\demo.rl
#       [-Endpoint "POST /checkout"] [-ItemsPerCart 50] [-Db h2|postgres] [-PoolSize N] [-Sample 0.1]
#       [-RunnerJar C:\dev\Proofix\runner\target\devbuddy-runner.jar]
#
# Steps: check that the app port (8080) and, with -Db postgres, 55432 are free (else: which port and how to
# find its process, nothing started) -> build the runner and demo jars if missing -> verify the agent jar against the pinned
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
#
# -PoolSize N (1-200; at most 90 with -Db postgres, whose container allows 100 connections): sets
# HikariCP's maximum pool size for this start only, as the app argument
# --spring.datasource.hikari.maximum-pool-size=N. No file is edited, and "scan" never sees it: the
# graph keeps describing the code's own config. Without -PoolSize the script reads the size the demo's
# own config sets (src\main\resources next to it: with -Db postgres application-postgres.properties
# first, then application.properties; HikariCP's default 10 when neither sets it) and passes that, so
# demo-start.json and every run record the pool size this start really got. (A DevBuddy fix proof
# starts each copy without -PoolSize: each copy then runs, and is recorded, with its own setting.)
# -Sample <ratio> (0.001-1.0): the share of requests
# traced, passed to "angio aim --sample".
# -RunnerJar <path>: use this runner jar (the tool that checks the agent jar and writes its config)
# instead of runner\target\devbuddy-runner.jar next to this script, and never build the runner. For a
# copy of the repo (a DevBuddy fix proof's worktree), so each copy builds only the demo app from its own
# code. The jar must exist; give an absolute path.
# Just before the app starts, live\demo-start.json records {db, sampleRatio, poolSizeOverride,
# poolEnvOverride} so "measure"/"stepup" state what the running app really got. It is deleted when
# the app exits (and a leftover one when this script starts).
# No [Parameter()] attributes on purpose: they would add PowerShell's common parameters, whose
# "-db" alias of -Debug would clash with -Db. -Graph is therefore checked by hand below.
param(
    [string]$Graph,
    [string]$Endpoint = 'POST /checkout',
    [ValidateRange(1, 10000)][int]$ItemsPerCart = 0,
    [ValidateSet('h2', 'postgres')][string]$Db = 'h2',
    [ValidateRange(0, 200)][int]$PoolSize = 0,
    [string]$Sample = '',
    [string]$RunnerJar = ''
)
$ErrorActionPreference = 'Stop'
$Inv = [System.Globalization.CultureInfo]::InvariantCulture

# Bump by hand: check with "docker buildx imagetools inspect <tag>" and update both parts together.
$PgImage = 'postgres:18.7-alpine3.24@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71'
$PgName = 'devbuddy-quickcart-pg'
$PgPort = 55432
$PgReadySeconds = 60
$AppPort = 8080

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
if ($PoolSize -gt 90 -and $Db -eq 'postgres') {
    Exit-Start '-PoolSize must be at most 90 with -Db postgres (the demo container allows 100 connections)'
}
if ($Sample) {
    $ratio = 0.0
    if ($Sample -notmatch '^\d{0,3}(\.\d{1,6})?$' -or
            -not [double]::TryParse($Sample, [System.Globalization.NumberStyles]::Float, $Inv, [ref]$ratio) -or
            $ratio -lt 0.001 -or $ratio -gt 1.0) {
        Exit-Start '-Sample must be a number between 0.001 and 1.0, like 0.1'
    }
}

# Before anything is built or started: the app's port (and with -Db postgres the database's) must be free.
. (Join-Path $PSScriptRoot 'ports.ps1')
$neededPorts = @{ $AppPort = 'the demo app' }
if ($Db -eq 'postgres') { $neededPorts[$PgPort] = 'the Postgres container' }
$busyMessages = @(Get-BusyPortMessages ([int[]]@($neededPorts.Keys | Sort-Object)) $neededPorts)
if ($busyMessages.Count -gt 0) {
    foreach ($m in $busyMessages) { [Console]::Error.WriteLine('error: ' + $m) }
    [Console]::Error.WriteLine('Nothing was started. Stop that process (or the earlier demo) and run this again.')
    exit 1
}

$live = Join-Path $env:LOCALAPPDATA 'DevBuddy\angio\live'
$demoStart = Join-Path $live 'demo-start.json'
# A leftover from a start that did not clean up must never describe this one.
Remove-Item -LiteralPath $demoStart -ErrorAction SilentlyContinue

$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
# PowerShell names ignore case: $runnerJar below IS the -RunnerJar parameter, so keep what was given first.
$givenRunnerJar = $RunnerJar
$runnerJar = Join-Path $root 'runner\target\devbuddy-runner.jar'
if ($givenRunnerJar) {
    if (-not [System.IO.Path]::IsPathRooted($givenRunnerJar) -or -not (Test-Path -LiteralPath $givenRunnerJar -PathType Leaf)) {
        Exit-Start '-RunnerJar must be the absolute path of an existing devbuddy-runner.jar'
    }
    $runnerJar = $givenRunnerJar
}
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

if (-not $givenRunnerJar -and -not (Test-Path -LiteralPath $runnerJar)) {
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

$aimArgs = @('-jar', $runnerJar, 'angio', 'aim', '--graph', $Graph, '--endpoint', $Endpoint)
if ($Sample) { $aimArgs += @('--sample', $Sample) }
& java @aimArgs | Out-Null
if ($LASTEXITCODE -ne 0) { Exit-Start 'angio aim failed' }

$config = Join-Path $env:LOCALAPPDATA 'DevBuddy\angio\live\otel.yaml'
if (-not (Test-Path -LiteralPath $config)) { Exit-Start "agent config not found at $config" }

# The pool size this start gets: -PoolSize, else the demo's own config, else HikariCP's default.
$pool = $PoolSize
$poolFrom = 'set for this start'
if ($pool -eq 0) {
    $pool = 10
    $poolFrom = "HikariCP's default"
    $configFiles = @()
    if ($Db -eq 'postgres') { $configFiles += 'application-postgres.properties' }
    $configFiles += 'application.properties'
    foreach ($name in $configFiles) {
        $file = Join-Path $demoDir (Join-Path 'src\main\resources' $name)
        if (-not (Test-Path -LiteralPath $file)) { continue }
        # the last line wins, as in Spring; only a literal whole number counts
        $hit = Select-String -LiteralPath $file -Pattern '^\s*spring\.datasource\.hikari\.maximum-?pool-?size\s*[=:]\s*(\d{1,4})\s*$' |
                Select-Object -Last 1
        if ($hit) {
            $pool = [int]$hit.Matches[0].Groups[1].Value
            $poolFrom = "from $name"
            break
        }
    }
    if ($pool -lt 1 -or $pool -gt 200) { Exit-Start "the pool size in the demo's $poolFrom must be 1 to 200" }
    if ($pool -gt 90 -and $Db -eq 'postgres') {
        Exit-Start "the pool size $poolFrom must be at most 90 with -Db postgres (the demo container allows 100 connections)"
    }
}

$appArgs = @("-javaagent:$agentJar", "-Dotel.config.file=$config", '-jar', $demoJar)
if ($ItemsPerCart -gt 0) { $appArgs += "--demo.items-per-cart=$ItemsPerCart" }
$appArgs += "--spring.datasource.hikari.maximum-pool-size=$pool"

# The ratio aim just wrote into the agent config (what this app start uses).
$settings = Get-Content -Raw -LiteralPath (Join-Path $live 'agent-settings.json') | ConvertFrom-Json
$startRatio = [double]$settings.sampleRatio
# An environment variable could also set the pool size; then the size in use is not known here.
$poolEnv = [bool]($env:SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE -or $env:SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE -or
        ($env:SPRING_APPLICATION_JSON -and $env:SPRING_APPLICATION_JSON -match 'hikari'))

function Write-DemoStart {
    $override = [string]$pool # always passed explicitly above, so this is what the app got
    $json = '{"schemaVersion":1,"db":"' + $Db + '","sampleRatio":' + $startRatio.ToString('R', $Inv) +
            ',"poolSizeOverride":' + $override + ',"poolEnvOverride":' + $poolEnv.ToString().ToLowerInvariant() + '}'
    [System.IO.File]::WriteAllText($demoStart, $json + "`n", (New-Object System.Text.UTF8Encoding($false)))
}

$poolText = "pool $pool ($poolFrom)"

if ($Db -eq 'h2') {
    $code = 1
    try {
        Write-DemoStart
        Write-Output "starting the demo on http://127.0.0.1:${AppPort} with agent $agentJar, sample $startRatio, $poolText (Ctrl+C to stop)"
        & java @appArgs
        $code = $LASTEXITCODE
    } finally {
        Remove-Item -LiteralPath $demoStart -ErrorAction SilentlyContinue
    }
    exit $code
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
    Write-DemoStart
    Write-Output "starting the demo on http://127.0.0.1:${AppPort} against Postgres with agent $agentJar, sample $startRatio, $poolText (Ctrl+C to stop)"
    & java @appArgs
    $code = $LASTEXITCODE
} finally {
    Remove-Item Env:POSTGRES_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:DEMO_PG_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $demoStart -ErrorAction SilentlyContinue
    if ($started) {
        Write-Output "stopping Postgres ($PgName) ..."
        $stop = Invoke-Docker @('stop', $PgName)
        if ($stop.Code -ne 0) {
            [Console]::Error.WriteLine("warning: could not stop $PgName; remove it with: docker rm -f $PgName")
        }
    }
}
exit $code
