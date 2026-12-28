# Makes a small app with planted security problems, to try "devbuddy security" on:
#
#   powershell -ExecutionPolicy Bypass -File tools\security\make-practice-app.ps1
#
# It goes to target\practice-app (ignored by git) and is made new on every run. It has its own git history. The tokens
# are fake: random text with the shape of a GitHub token, made on this machine. Never deploy or run this app.
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$app = Join-Path $root 'target\practice-app'
if (Test-Path -LiteralPath $app) { Remove-Item -LiteralPath $app -Recurse -Force }
New-Item -ItemType Directory -Force -Path $app | Out-Null

function Save([string]$name, [string]$text) {
    [IO.File]::WriteAllText((Join-Path $app $name), $text, (New-Object Text.UTF8Encoding $false))
}

function New-FakeToken {
    $chars = [char[]]'abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789'
    return 'ghp_' + -join (1..36 | ForEach-Object { $chars | Get-Random })
}

function Invoke-Git {
    & git -C $app -c user.name=Practice -c user.email=practice@example.invalid -c core.autocrlf=false -c commit.gpgsign=false @args
    if ($LASTEXITCODE -ne 0) { throw "git failed: $args" }
}

# 1. a library with known problems
Save 'package.json' '{"name":"practice-app","version":"1.0.0","dependencies":{"lodash":"4.17.15"}}'
Save 'package-lock.json' '{"name":"practice-app","version":"1.0.0","lockfileVersion":3,"requires":true,"packages":{"":{"name":"practice-app","version":"1.0.0","dependencies":{"lodash":"4.17.15"}},"node_modules/lodash":{"version":"4.17.15"}}}'
# 2. a container that runs as root
Save 'Dockerfile' "FROM node:22-alpine`nCOPY . /app`nCMD [`"node`", `"/app/server.js`"]`n"
# 3. a token that was committed and then removed: still in the git history
Save 'config.js' "module.exports = { token: '$(New-FakeToken)' };`n"
Invoke-Git init -q
Invoke-Git add -A
Invoke-Git commit -q -m 'first version'
Save 'config.js' "module.exports = { token: process.env.APP_TOKEN };`n"
Invoke-Git commit -q -a -m 'remove the token'
# 4. a token in a file that was never committed
Save 'notes.txt' "my token is $(New-FakeToken)`n"
Write-Output "practice app made: $app"
