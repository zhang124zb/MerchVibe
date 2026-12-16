@echo off
setlocal
set "GX_PWSH="
if exist "%~dp0..\runtime\pwsh\pwsh.exe" set "GX_PWSH=%~dp0..\runtime\pwsh\pwsh.exe"
if not defined GX_PWSH for /f "delims=" %%P in ('where pwsh.exe 2^>nul') do if not defined GX_PWSH set "GX_PWSH=%%P"
if not defined GX_PWSH if exist "%ProgramFiles%\PowerShell\7\pwsh.exe" set "GX_PWSH=%ProgramFiles%\PowerShell\7\pwsh.exe"
if not defined GX_PWSH if exist "%USERPROFILE%\.cache\codex-runtimes\codex-primary-runtime\dependencies\native\powershell\pwsh.exe" set "GX_PWSH=%USERPROFILE%\.cache\codex-runtimes\codex-primary-runtime\dependencies\native\powershell\pwsh.exe"
if not defined GX_PWSH (
  echo PowerShell 7.4 or newer is required.
  pause
  exit /b 1
)
if /i "%~1"=="stop" (
  "%GX_PWSH%" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0desktop-stop.ps1"
) else if /i "%~1"=="tester" (
  "%GX_PWSH%" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0tester-start.ps1" -Open "%~2"
) else if /i "%~1"=="key" (
  "%GX_PWSH%" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0set-deepseek.ps1"
) else (
  "%GX_PWSH%" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0desktop-launch.ps1" -Open "%~2"
)
set "GX_RESULT=%errorlevel%"
if not "%GX_RESULT%"=="0" pause
exit /b %GX_RESULT%
