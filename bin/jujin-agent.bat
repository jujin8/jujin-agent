@echo off
rem jujin-agent — 生产启停脚本（Windows / uber-jar 守护）
rem 用法: jujin-agent.bat {start [port] | stop | restart [port] | status | log | build | rebuild}
rem   jujin-agent.bat start        默认 8080
rem   jujin-agent.bat start 0      随机端口
rem   jujin-agent.bat start 9090   指定端口
rem   jujin-agent.bat build        增量构建并部署 jar
rem   jujin-agent.bat rebuild      clean 全量构建并部署 jar
rem 部署 jar:  %USERPROFILE%\.jujin-agent\bin\jujin-agent.jar
rem 启动器 PID/端口: %USERPROFILE%\.jujin-agent\runtime\agent.launcher.pid (PID:PORT)

chcp.com 65001 >nul
setlocal enabledelayedexpansion
set APP_DIR=%~dp0..
set DATA_DIR=%USERPROFILE%\.jujin-agent
set JAR=%DATA_DIR%\bin\jujin-agent.jar
set CLI_JAR=%DATA_DIR%\bin\jujin-local-cli.jar
set SRC_JAR=%APP_DIR%\jujin-local\local-app\target\jujin-agent.jar
set SRC_CLI_JAR=
set LAUNCHER_PID_FILE=%DATA_DIR%\runtime\agent.launcher.pid
set PORT_FILE=%DATA_DIR%\runtime\agent.port
set LOG_DIR=%DATA_DIR%\logs
set STDOUT=%LOG_DIR%\stdout.log

call :check_curl || goto :eof
if "%1"=="" goto :usage

if /i "%1"=="start"   call :cmd_start %2
if /i "%1"=="stop"    call :cmd_stop
if /i "%1"=="restart" call :cmd_restart %2
if /i "%1"=="status"  call :cmd_status
if /i "%1"=="log"     call :cmd_log
if /i "%1"=="build"   call :cmd_build
if /i "%1"=="rebuild" call :cmd_rebuild
goto :eof

:usage
echo 用法: %~nx0 {start [port] ^| stop ^| restart [port] ^| status ^| log ^| build ^| rebuild}
echo.
echo   start [port]   启动（默认 :8080，0 = 随机端口）
echo   stop           停止
echo   restart [port] 重启
echo   status         状态 + 调度器
echo   log            实时日志 (stdout.log)
echo   build          增量构建并部署 jar
echo   rebuild        clean 全量构建并部署 jar
exit /b 1

:check_curl
where curl.exe >nul 2>&1
if errorlevel 1 (
    echo 错误: 未找到 curl.exe，Windows 10 1803+ 自带，请检查 PATH
    exit /b 1
)
exit /b 0

rem ── 工具 ──────────────────────────────────────────

:running
if not exist "%LAUNCHER_PID_FILE%" exit /b 1
set /p RUNRAW=<"%LAUNCHER_PID_FILE%"
for /f "tokens=1 delims=:" %%p in ("%RUNRAW%") do set RUNPID=%%p
tasklist /FI "PID eq %RUNPID%" /NH 2>nul | findstr /I "java.exe" >nul 2>&1
exit /b %errorlevel%

:agent_port
if exist "%PORT_FILE%" (
    set /p PORT=<"%PORT_FILE%"
) else (
    set PORT=8080
)
exit /b 0

:health
call :agent_port
curl -sf -m 2 "http://localhost:%PORT%/healthz" >nul 2>&1
exit /b %errorlevel%

rem ── 构建 ──────────────────────────────────────────

:deploy_jar
if not exist "%DATA_DIR%\bin" md "%DATA_DIR%\bin"
copy /y "%SRC_JAR%" "%JAR%" >nul
set SRC_CLI_JAR=
for /f "delims=" %%J in ('dir /b /o-d "%APP_DIR%\jujin-local\local-cli\target\jujin-local-cli-*.jar" 2^>nul ^| findstr /V /I "sources javadoc original"') do if not defined SRC_CLI_JAR set "SRC_CLI_JAR=%APP_DIR%\jujin-local\local-cli\target\%%J"
if defined SRC_CLI_JAR (
    copy /y "%SRC_CLI_JAR%" "%CLI_JAR%" >nul
    echo TUI jar 已部署到 %CLI_JAR%
) else (
    echo WARN: 未找到 jujin-local-cli 产物，TUI 不可用
)
echo jar 已部署到 %JAR%
exit /b 0

:cmd_build
if not exist "%JAR%" goto :build_run
for %%A in ("%SRC_JAR%") do set SRC_TIME=%%~tA
for %%A in ("%JAR%") do set JAR_TIME=%%~tA
if "%SRC_TIME%"=="%JAR_TIME%" (
    echo jar 已是最新，无需构建
    exit /b 0
)
:build_run
echo 构建 jujin-agent + TUI ...
pushd "%APP_DIR%"
call mvn -pl jujin-local/local-app,jujin-local/local-cli -am package -DskipTests -q
set RC=%errorlevel%
popd
if not "%RC%"=="0" (
    echo 构建失败
    exit /b 1
)
call :deploy_jar
exit /b 0

:cmd_rebuild
echo 全量构建 jujin-agent ...
pushd "%APP_DIR%"
call mvn clean package -DskipTests -q
set RC=%errorlevel%
popd
if not "%RC%"=="0" (
    echo 构建失败
    exit /b 1
)
call :deploy_jar
exit /b 0

rem ── 启停 ──────────────────────────────────────────

:setup_hint
echo Web UI: http://127.0.0.1:%PORT%
echo 首次使用请打开 http://127.0.0.1:%PORT%/setup（或 tui.bat 后输入 /setup）
exit /b 0

:cmd_start
set PORT=8080
if not "%1"=="" set PORT=%1

call :running
if not errorlevel 1 (
    call :health
    if not errorlevel 1 (
        echo jujin-agent 已在运行
        call :setup_hint
        exit /b 0
    )
)
if not exist "%JAR%" (
    echo 错误: %JAR% 不存在，请先 jujin-agent.bat build
    exit /b 1
)
if exist "%DATA_DIR%\store\fundamentals.lock.db" del "%DATA_DIR%\store\fundamentals.lock.db"
if not exist "%LOG_DIR%" md "%LOG_DIR%"
if not exist "%DATA_DIR%\runtime" md "%DATA_DIR%\runtime"

echo 启动 jujin-agent ^(端口 %PORT%^) ...
start "" /b java --enable-native-access=ALL-UNNAMED -Dfreeway.http.server.port=%PORT% -jar "%JAR%" > "%STDOUT%" 2>&1

if "%PORT%"=="0" (
    for /L %%i in (1,1,30) do (
        timeout /t 1 /nobreak >nul
        for /f "usebackq delims=" %%a in (`powershell -NoProfile -Command "(Select-String -Path '%STDOUT%' -Pattern 'started on 127\.0\.0\.1:\d+' | Select-Object -Last 1).Line -replace '.*:(\d+)$','$1'"`) do set PORT=%%a
        if not "!PORT!"=="0" (
            echo !PORT!> "%PORT_FILE%"
            echo ^(分配端口 !PORT!^)
            goto :port_found
        )
    )
    echo 失败：30s 内未检测到端口
    exit /b 1
) else (
    echo %PORT%> "%PORT_FILE%"
)
:port_found

rem 取本次启动的 Java 进程 PID：按命令行里的 jar 路径匹配，不能拿任意 java.exe 的 PID。
set "JPID="
for /f "usebackq delims=" %%p in (`powershell -NoProfile -Command "Get-CimInstance -ClassName Win32_Process | Where-Object { $_.Name -eq 'java.exe' -and $_.CommandLine -like '*%JAR%*' } | Select-Object -First 1 -ExpandProperty ProcessId"`) do set "JPID=%%p"
if not defined JPID (
    echo 失败：未找到启动的 java 进程
    exit /b 1
)
echo !JPID!:%PORT%> "%LAUNCHER_PID_FILE%"

for /L %%i in (1,1,30) do (
    call :health
    if not errorlevel 1 (
        echo 完成 -^> http://localhost:%PORT%
        call :setup_hint
        exit /b 0
    )
    timeout /t 1 /nobreak >nul
)
echo 失败：30s 未就绪
exit /b 1

:cmd_stop
call :running
if errorlevel 1 (
    echo jujin-agent 未运行
    del "%LAUNCHER_PID_FILE%" "%PORT_FILE%" 2>nul
    exit /b 0
)
set /p STOPRAW=<"%LAUNCHER_PID_FILE%"
for /f "tokens=1 delims=:" %%p in ("%STOPRAW%") do set STOPPID=%%p
echo 停止 jujin-agent ^(PID %STOPPID%^) ...
taskkill /PID %STOPPID% >nul 2>&1
for /L %%i in (1,1,15) do (
    call :running
    if errorlevel 1 (
        echo 完成
        del "%LAUNCHER_PID_FILE%" "%PORT_FILE%" 2>nul
        exit /b 0
    )
    timeout /t 1 /nobreak >nul
)
echo 强制终止 ...
taskkill /PID %STOPPID% /F >nul 2>&1
del "%LAUNCHER_PID_FILE%" "%PORT_FILE%" 2>nul
echo 完成
exit /b 0

:cmd_restart
call :cmd_stop
timeout /t 1 /nobreak >nul
call :cmd_start %1
exit /b 0

:cmd_status
call :running
if not errorlevel 1 (
    set /p STATRAW=<"%LAUNCHER_PID_FILE%"
    for /f "tokens=1,2 delims=:" %%p in ("%STATRAW%") do set SPID=%%p & set SPORT=%%q
    echo jujin-agent 运行中 ^| PID: !SPID! ^| 端口: !SPORT!
    call :health
    if not errorlevel 1 (echo 健康: ok) else (echo 健康: 异常)
    curl -sf "http://localhost:!SPORT!/api/scheduler" 2>nul
    echo.
) else (
    echo jujin-agent 已停止
)
exit /b 0

:cmd_log
powershell -NoProfile -Command "Get-Content -Path '%STDOUT%' -Wait -Encoding UTF8"
exit /b 0

goto :eof