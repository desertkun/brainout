@echo off
setlocal enabledelayedexpansion
rem =====================================================================
rem brainout - Windows autostart installer (Task Scheduler).
rem
rem Registers (or removes) a scheduled task that runs bin\host.bat at logon,
rem so the hosted server stack starts automatically. Run this once as your
rem own user; the task then launches the stack each time you sign in.
rem
rem Usage (double-click, or from a terminal in this folder):
rem   install-service.bat install     register + run the task now
rem   install-service.bat uninstall   remove the task
rem
rem Reversible: uninstall removes everything it added. The task runs hidden
rem and minimized; the individual servers each open their own window and
rem log to bin\host-lobby.log / host-match.log / host-freeplay.log.
rem =====================================================================

set "BINDIR=%~dp0"
if "%BINDIR:~-1%"=="\" set "BINDIR=%BINDIR:~0,-1%"
set "TASK_NAME=brainout-host"
set "HOST_BAT=%BINDIR%\host.bat"

set "ACTION=%~1"
if "%ACTION%"=="" set "ACTION=install"

if /i "%ACTION%"=="uninstall" goto uninstall
if /i "%ACTION%"=="install" goto install
echo Usage: %~nx0 {install^|uninstall}
exit /b 1

:install
if not exist "%HOST_BAT%" (
    echo %HOST_BAT% not found - nothing to install.
    pause
    exit /b 1
)
if not exist "%BINDIR%\server-match\brainout-server.jar" if not exist "%BINDIR%\server\brainout-server.jar" (
    echo No server jar found. Build it first:  gradlew :server:dist
    pause
    exit /b 1
)

rem schtasks /create with the logon trigger. /sc onlogon needs no admin when
rem the task runs as the current user. RL HIGHEST is not required; RL LIMITED
rem keeps it un-elevated so it runs as your user.
schtasks /Create /F /TN "%TASK_NAME%" /TR "\"%HOST_BAT%\"" /SC ONLOGON /RL LIMITED >nul 2>&1
if errorlevel 1 (
    echo Failed to register the task. Try running this as your normal user.
    pause
    exit /b 1
)
echo Registered scheduled task "%TASK_NAME%" (runs %HOST_BAT% at logon).

rem Start it now so the stack is up without a reboot.
schtasks /Run /TN "%TASK_NAME%" >nul 2>&1

echo.
echo Installed. The stack is starting now; logs land in %BINDIR%.
echo To remove:  %~nx0 uninstall
pause
exit /b 0

:uninstall
schtasks /Query /TN "%TASK_NAME%" >nul 2>&1
if errorlevel 1 (
    echo Task "%TASK_NAME%" does not exist - nothing to remove.
    pause
    exit /b 0
)
schtasks /End /TN "%TASK_NAME%" >nul 2>&1
schtasks /Delete /F /TN "%TASK_NAME%" >nul 2>&1
echo Removed scheduled task "%TASK_NAME%".
pause
exit /b 0
