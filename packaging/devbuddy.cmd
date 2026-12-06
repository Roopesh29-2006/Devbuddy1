@echo off
rem DevBuddy launcher: runs the jar next to this file with your Java (21 or newer).
where java >nul 2>nul || (echo DevBuddy needs Java 21 or newer on the PATH. & exit /b 2)
java -jar "%~dp0devbuddy-agent.jar" %*
