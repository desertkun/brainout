@echo off
setlocal enabledelayedexpansion
rem =====================================================================
rem brainout - host launcher (Windows).
rem
rem Windows twin of host.sh: starts the full hosted server stack from
rem bin\server-match (lobby hub + all-modes match + free play), each on
rem its own port block from host.conf. The first time it runs it assembles
rem server-match from bin\server plus the server jar, so a fresh checkout
rem only needs the jar built (./gradlew :server:dist) - nothing else.
rem
rem Each server runs in its own minimized window and logs to
rem bin\host-lobby.log, host-match.log, host-freeplay.log. Close a window
rem to stop that server; this window reports if one stops.
rem
rem All behaviour is controlled by host.conf next to this script (same
rem keys as host.sh). Delete both files to launch things by hand.
rem =====================================================================

rem --- locate this script's directory (no trailing backslash) -----------
set "BINDIR=%~dp0"
if "%BINDIR:~-1%"=="\" set "BINDIR=%BINDIR:~0,-1%"

rem --- locate a Java runtime: the bundled dist runtime first, then PATH -
set "JAVA=java"
if exist "%BINDIR%\runtime\bin\java.exe" set "JAVA=%BINDIR%\runtime\bin\java.exe"

rem --- defaults (host.conf overrides each of these) ---------------------
set "SERVER_DOMAIN=brainout.org"
set "LOBBY_PORTS=36555;36556;36557"
set "MATCH_PORTS=36558;36559;36560"
set "FREEPLAY_PORTS=36561;36562;36563"
set "FREEPLAY_MAX=4"
set "OFFLINE=true"

rem --- read host.conf (key="value" lines, # comments) --------------------
set "CONF=%BINDIR%\host.conf"
if exist "%CONF%" (
    for /f "usebackq eol=# tokens=1,* delims==" %%k in ("%CONF%") do (
        set "_k=%%k"
        set "_v=%%l"
        call :apply_conf
    )
)

rem strip the quotes off any value we kept, and convert the port blocks
rem from "tcp;udp;http" to the "tcp,udp,http" the server jar expects.
set "LOBBY_SOCKETS=%LOBBY_PORTS:;=,%"
set "MATCH_SOCKETS=%MATCH_PORTS:;=,%"
set "FREEPLAY_SOCKETS=%FREEPLAY_PORTS:;=,%"
for /f "tokens=1 delims=;" %%p in ("%LOBBY_PORTS%") do set "LOBBY_TCP=%%p"
for /f "tokens=1 delims=;" %%p in ("%MATCH_PORTS%") do set "MATCH_TCP=%%p"
for /f "tokens=1 delims=;" %%p in ("%FREEPLAY_PORTS%") do set "FREEPLAY_TCP=%%p"

rem --- assemble server-match on first run (generated, not in git) -------
set "SERVER_DIR=%BINDIR%\server-match"
if not exist "%SERVER_DIR%\brainout-server.jar" (
    if exist "%BINDIR%\server\brainout-server.jar" (
        echo Assembling %SERVER_DIR% from bin\server ^(first run^)...
        mkdir "%SERVER_DIR%" 2>nul
        xcopy "%BINDIR%\server\*" "%SERVER_DIR%\" /i /e /q /y >nul
    )
)
if not exist "%SERVER_DIR%\brainout-server.jar" (
    echo Missing %SERVER_DIR%\brainout-server.jar - build the server distribution first:
    echo     ./gradlew :server:dist
    pause
    exit /b 1
)

rem --- shared JVM flags + the --offline flag ----------------------------
set "JVM=-Dbrainout.server.domain=%SERVER_DOMAIN% -XX:-OmitStackTraceInFastThrow -server -XX:MaxHeapFreeRatio=25 -XX:MinHeapFreeRatio=25 -XX:+UseG1GC -Xms16m -Xmx256m -XX:InitiatingHeapOccupancyPercent=20 -Djava.net.preferIPv4Stack=true"
set "OFFLINE_FLAG="
if /i "%OFFLINE%"=="true" set "OFFLINE_FLAG=--offline"

rem --- abort if the lobby port is already taken -------------------------
netstat -an 2>nul | findstr "LISTENING" | findstr ":%LOBBY_TCP " >nul
if not errorlevel 1 (
    echo Port %LOBBY_TCP% is already open - is a brainout stack already running? Aborting.
    pause
    exit /b 1
)

rem --- launch the three servers (each in its own minimized window) ------
pushd "%SERVER_DIR%"
start "brainout-lobby"    /min cmd /c ""%JAVA%" %JVM% -jar brainout-server.jar no %LOBBY_SOCKETS%    --mode lobby --settings server-lobby.json %OFFLINE_FLAG% > "%BINDIR%\host-lobby.log" 2>&1"
start "brainout-match"    /min cmd /c ""%JAVA%" %JVM% -jar brainout-server.jar no %MATCH_SOCKETS%    --settings server-settings.json --maps maps-set.json %OFFLINE_FLAG% > "%BINDIR%\host-match.log" 2>&1"
set "game_max_players=%FREEPLAY_MAX%"
start "brainout-freeplay" /min cmd /c ""%JAVA%" %JVM% -jar brainout-server.jar no %FREEPLAY_SOCKETS% --mode free --settings server-free.json --map freeplay-maps.shuffle %OFFLINE_FLAG% > "%BINDIR%\host-freeplay.log" 2>&1"
popd

echo.
echo Hosting stack is up:
echo   lobby:    %LOBBY_PORTS%   ^(host-lobby.log^)
echo   match:    %MATCH_PORTS%   ^(host-match.log^)
echo   freeplay: %FREEPLAY_PORTS%   ^(host-freeplay.log^)
echo.
echo Players connect to the lobby block (see docs\HOSTING.md).
echo Each server runs in its own minimized window; closing a window stops it.
echo.

rem --- watch the stack: report when a server stops -----------------------
:monitor
timeout /t 2 /nobreak >nul
call :port_open %LOBBY_TCP%
if errorlevel 1 goto stack_down
call :port_open %MATCH_TCP%
if errorlevel 1 goto stack_down
call :port_open %FREEPLAY_TCP%
if errorlevel 1 goto stack_down
goto monitor

:port_open
rem %1 = port. Returns errorlevel 1 when nothing is listening on it.
netstat -an 2>nul | findstr "LISTENING" | findstr /r /c":%1 " >nul
exit /b %errorlevel%

:stack_down
echo.
echo A server stopped. Close the remaining minimized server windows, or
echo press any key to stop everything and exit.
pause >nul
call :kill_brainout
exit /b 1

:kill_brainout
rem Best effort: stop the java processes running brainout-server.jar.
for /f "skip=1 tokens=1" %%p in ('wmic process where "name='java.exe' and commandline like '%%brainout-server.jar%%'" get processid 2^>nul') do (
    taskkill /pid %%p /f >nul 2>&1
)
exit /b 0

:apply_conf
rem %_k% = key, %_v% = raw value (possibly quoted). Percent-expansion here
rem runs line-by-line, so stripping quotes with %_v:"=% is safe.
set "_v=%_v:"=%"
if not defined _v exit /b 0
if "%_k%"=="server_domain" set "SERVER_DOMAIN=%_v%"
if "%_k%"=="lobby_ports" set "LOBBY_PORTS=%_v%"
if "%_k%"=="match_ports" set "MATCH_PORTS=%_v%"
if "%_k%"=="freeplay_ports" set "FREEPLAY_PORTS=%_v%"
if "%_k%"=="freeplay_max_players" set "FREEPLAY_MAX=%_v%"
if "%_k%"=="offline" set "OFFLINE=%_v%"
exit /b 0