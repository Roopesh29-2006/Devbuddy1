# Starts a practice shop (see make-practice.ps1) with fresh demo data; Ctrl+C stops it.
#   powershell -ExecutionPolicy Bypass -File tools\shops\start-shop.ps1 -Shop flask|django|go
#       [-Repo <practice repository>] [-Database postgres|sqlite] [-DevBuddy] [-Command "<command>"]
# -Database postgres (default): a throwaway Postgres container on 127.0.0.1:55433 only, removed at the end.
# -Database sqlite: a file in the repository, no Docker. The slow page is less slow there.
# -DevBuddy: opens the practice repository on DevBuddy's page instead of starting the shop; press Start App there.
# -Command: runs this command (in the repository, with the database ready) instead of the shop.
param(
    [Parameter(Mandatory = $true)][ValidateSet('flask', 'django', 'go')][string]$Shop,
    [string]$Repo = "$env:LOCALAPPDATA\DevBuddy\practice\$Shop-shop",
    [ValidateSet('postgres', 'sqlite')][string]$Database = 'postgres',
    [switch]$DevBuddy,
    [string]$Command
)
$ErrorActionPreference = 'Stop'
# the same image, pinned by digest, as tools\angio\start-demo.ps1
$image = 'postgres:18.7-alpine3.24@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71'
$name = 'devbuddy-practice-pg'
$port = 55433
if (-not (Test-Path -LiteralPath $Repo)) {
    Write-Output "There is no practice repository in $Repo. Make it first: tools\shops\make-practice.ps1 -Shop $Shop"
    exit 2
}
$Repo = (Resolve-Path -LiteralPath $Repo).Path
$jar = Join-Path $PSScriptRoot '..\..\agent\target\devbuddy-agent.jar'
$python = Join-Path $Repo '.venv\Scripts\python.exe'
$started = $false
$urlBefore = $env:DATABASE_URL
$code = 1

# Docker writes progress to stderr, which must not end this script.
function Invoke-Docker([string[]]$Arguments) {
    $ErrorActionPreference = 'Continue'
    $text = & docker @Arguments 2>&1 | ForEach-Object { "$_" }
    return @{ Code = $LASTEXITCODE; Output = @($text) }
}

Push-Location -LiteralPath $Repo
try {
    $env:DATABASE_URL = $null
    if ($Database -eq 'postgres') {
        if ((Invoke-Docker @('version', '--format', '{{.Server.Version}}')).Code -ne 0) {
            Write-Output 'Docker is not running. Start Docker Desktop, or use -Database sqlite.'
            exit 2
        }
        $bytes = New-Object byte[] 24
        $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        $password = -join ($bytes | ForEach-Object { $_.ToString('x2') })
        # [SEC] only the variable's name is on docker's command line; the password is never printed or saved
        $env:POSTGRES_PASSWORD = $password
        Write-Output "Starting Postgres on 127.0.0.1:$port ..."
        $run = Invoke-Docker @('run', '-d', '--rm', '--name', $name, '-p', "127.0.0.1:${port}:5432", '-e', 'POSTGRES_PASSWORD',
            '-e', 'POSTGRES_USER=shop', '-e', 'POSTGRES_DB=shop', $image)
        Remove-Item Env:POSTGRES_PASSWORD
        if ($run.Code -ne 0) {
            Write-Output ('Postgres could not start: ' + ($run.Output | Select-Object -Last 1))
            exit 2
        }
        $started = $true
        $ready = $false
        for ($i = 0; $i -lt 60 -and -not $ready; $i++) {
            $ready = (Invoke-Docker @('exec', $name, 'pg_isready', '-q', '-h', '127.0.0.1', '-U', 'shop', '-d', 'shop')).Code -eq 0
            if (-not $ready) { Start-Sleep -Seconds 1 }
        }
        if (-not $ready) { throw 'Postgres was not ready after 60 seconds' }
        $env:DATABASE_URL = "postgresql://shop:$password@127.0.0.1:$port/shop"
    }

    $ErrorActionPreference = 'Continue' # the shops log to stderr
    switch ($Shop) {
        'flask' { & $python -m flask --app app seed }
        'django' { & $python manage.py seed }
        'go' { & go run . seed }
    }
    if ($LASTEXITCODE -ne 0) { throw 'the demo data could not be written' }

    if ($Command) {
        cmd /c $Command
    } elseif ($DevBuddy) {
        Write-Output "Practice repository: $Repo"
        & java -jar $jar ui --repo $Repo
    } else {
        switch ($Shop) {
            'flask' { & $python -m flask --app app run --host 127.0.0.1 --port 5000 --no-reload --no-debugger }
            'django' { & $python manage.py runserver 127.0.0.1:8000 --noreload }
            'go' { & go run . }
        }
    }
    $code = $LASTEXITCODE
} finally {
    $env:DATABASE_URL = $urlBefore
    Remove-Item Env:POSTGRES_PASSWORD -ErrorAction SilentlyContinue
    if ($started) {
        Write-Output 'Stopping Postgres ...'
        if ((Invoke-Docker @('stop', $name)).Code -ne 0) { Write-Output "Could not stop it; remove it with: docker rm -f $name" }
    }
    Pop-Location
}
exit $code
