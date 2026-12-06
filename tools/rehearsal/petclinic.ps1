# PetClinic rehearsal: DevBuddy on an app it has never seen, end to end, as a client would run it.
#   1. clone spring-petclinic (outside this repo)   2. build DevBuddy   3. devbuddy init
#   4. edit devbuddy.yml (10,000 users, a click every 10 s, sample ids, leave out /oups)   5. devbuddy test
# Needs: Java 21+, git, internet (clone and the app's first build). Usage: powershell -File tools/rehearsal/petclinic.ps1 [-WorkDir <dir>]
param(
    [string]$WorkDir = (Join-Path $env:LOCALAPPDATA "DevBuddy\rehearsal"),
    [int]$TargetUsers = 10000,
    [int]$SecondsBetweenClicks = 10
)
$ErrorActionPreference = "Stop"
$repo = Resolve-Path (Join-Path $PSScriptRoot "..\..")
$app = Join-Path $WorkDir "spring-petclinic"
$cfg = Join-Path $WorkDir "devbuddy.yml"
New-Item -ItemType Directory -Force $WorkDir | Out-Null

if (-not (Test-Path (Join-Path $app ".git"))) {
    Write-Host "Cloning spring-petclinic..."
    git clone --depth 1 https://github.com/spring-projects/spring-petclinic.git $app
    if ($LASTEXITCODE -ne 0) { throw "git clone failed" }
}

$jar = Join-Path $repo "agent\target\devbuddy-agent.jar"
if (-not (Test-Path $jar)) {
    Write-Host "Building DevBuddy..."
    Push-Location (Join-Path $repo "runner"); & .\mvnw.cmd -q -DskipTests install; $rc = $LASTEXITCODE; Pop-Location
    if ($rc -ne 0) { throw "runner build failed" }
    Push-Location (Join-Path $repo "agent"); & .\mvnw.cmd -q -DskipTests package; $rc = $LASTEXITCODE; Pop-Location
    if ($rc -ne 0) { throw "agent build failed" }
}

Write-Host "devbuddy init..."
& java -jar $jar init $app --out $cfg --force
if ($LASTEXITCODE -ne 0) { throw "init failed" }

# the edits a person makes by hand after reading the file
$y = Get-Content $cfg -Raw
$y = $y -replace "(?m)^  targetUsers: \d+", "  targetUsers: $TargetUsers"
$y = $y -replace "(?m)^  secondsBetweenClicks: \d+", "  secondsBetweenClicks: $SecondsBetweenClicks"
$y = $y -replace "(?m)^  exclude: \[\]", "  exclude: ['GET /oups']   # fails on purpose (PetClinic's error demo)"
$y = $y -replace "(?m)^    # (\w+): 1", '    $1: 1'
Set-Content -Path $cfg -Value $y -Encoding utf8

Write-Host "devbuddy test..."
Push-Location $WorkDir
try {
    & java -jar $jar test --config devbuddy.yml --report-dir report
    $rc = $LASTEXITCODE
} finally { Pop-Location }
Write-Host "Report: $(Join-Path $WorkDir 'report\report.html')"
exit $rc
