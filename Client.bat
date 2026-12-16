@echo off
setlocal
set "GX_ACTION=start"
if exist "%~dp0test-config\providers.enc.json" set "GX_ACTION=tester"
if exist "%~dp0test-config\providers.json" set "GX_ACTION=tester"
call "%~dp0scripts\desktop-entry.cmd" %GX_ACTION% Client
exit /b %errorlevel%
