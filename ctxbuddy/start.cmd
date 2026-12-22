@echo off
rem One click: builds if needed, starts the router and the dashboard, opens the browser.
cd /d "%~dp0"
if not exist node_modules call npm install
if not exist packages\router\dist\cli.js call npm run build
if not exist apps\web\node_modules (pushd apps\web & call npm install & popd)
start "CTX router (keep open)" cmd /k node packages\router\dist\cli.js
start "CTX dashboard (keep open)" cmd /k "cd /d apps\web && npm run dev"
echo Waiting for the dashboard to start...
timeout /t 8 /nobreak >nul
start "" http://localhost:5173/
