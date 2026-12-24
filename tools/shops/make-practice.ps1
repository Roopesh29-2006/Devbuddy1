# Makes a practice repository of one demo shop: main (slow), fix/good and fix/wrong.
#   powershell -ExecutionPolicy Bypass -File tools\shops\make-practice.ps1 -Shop flask|django|go [-Out <new folder>]
# The folder must not exist yet; nothing in it is ever overwritten or deleted. For Flask and Django it
# also makes a virtual environment (.venv, not in git) and installs the shop's packages from pypi.org.
param(
    [Parameter(Mandatory = $true)][ValidateSet('flask', 'django', 'go')][string]$Shop,
    [string]$Out = "$env:LOCALAPPDATA\DevBuddy\practice\$Shop-shop"
)
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path (Join-Path $PSScriptRoot "..\..\demo\$Shop-shop")).Path
$fixes = Join-Path $PSScriptRoot 'fixes'
if (Test-Path -LiteralPath $Out) {
    Write-Output "This folder already exists, so nothing was changed: $Out"
    exit 2
}

function Invoke-Step([string]$What, [scriptblock]$Do) {
    & $Do
    if ($LASTEXITCODE -ne 0) { throw "$What failed (exit code $LASTEXITCODE)" }
}

New-Item -ItemType Directory -Path $Out | Out-Null
$Out = (Resolve-Path -LiteralPath $Out).Path
# only the files git knows or would add: no virtual environment, database or build output
$files = & git -C $source ls-files --cached --others --exclude-standard
if ($LASTEXITCODE -ne 0 -or -not $files) { throw "could not list the shop's files" }
foreach ($f in $files) {
    $to = Join-Path $Out $f
    New-Item -ItemType Directory -Force -Path (Split-Path $to) | Out-Null
    Copy-Item -LiteralPath (Join-Path $source $f) -Destination $to
}

$git = @('-C', $Out, '-c', 'user.name=DevBuddy practice', '-c', 'user.email=practice@localhost', '-c', 'commit.gpgsign=false')
Invoke-Step 'git init' { git -C $Out init -q -b main }
Invoke-Step 'git config' { git -C $Out config core.autocrlf false }
Invoke-Step 'git add' { git @git add -A }
Invoke-Step 'git commit' { git @git commit -q -m "The $Shop shop, with one slow page" }
foreach ($kind in 'good', 'wrong') {
    $message = if ($kind -eq 'good') { 'Load the products of a cart in one query' } else { 'Load the products of a cart in one query (counts a repeated product once)' }
    Invoke-Step 'git switch' { git @git switch -q -c "fix/$kind" main }
    Invoke-Step 'git apply' { git @git apply --index (Join-Path $fixes "$Shop-$kind.patch") }
    Invoke-Step 'git commit' { git @git commit -q -m $message }
}
Invoke-Step 'git switch' { git @git switch -q main }

if ($Shop -ne 'go') {
    Write-Output 'Installing the shop''s packages into its own .venv ...'
    Invoke-Step 'python -m venv' { python -m venv (Join-Path $Out '.venv') }
    Invoke-Step 'pip install' { & (Join-Path $Out '.venv\Scripts\python.exe') -m pip install --quiet --disable-pip-version-check -r (Join-Path $Out 'requirements.txt') }
}
Write-Output "Practice repository: $Out (branches main, fix/good, fix/wrong)"
