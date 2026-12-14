@echo off
chcp 65001 >nul
rem ============================================================
rem  SimOS build & run script (Windows, pure ASCII for cmd.exe)
rem  Usage:
rem    run.bat                compile, package and launch GUI
rem    run.bat selftest [N]   compile and run headless selftest (default 600)
rem    run.bat build          compile and build target\simos.jar only
rem    run.bat test           run all 5 regression test suites
rem  Requires complete JDK 21+ (java, javac, jar).
rem ============================================================
setlocal EnableDelayedExpansion
cd /d "%~dp0"

if not exist "src\main\java" (
    echo [ERROR] Please run this script from the SimOS project root.
    exit /b 1
)

rem ---------- Probe JDK 21+ ----------
set "JDK_HOME="
set "JAVAC=javac"
set "JAVA=java"
set "JAR=jar"
set "FOUND_VERSION="

call :probe_jdk "%JAVA_HOME%"
if not defined JDK_HOME if exist "%USERPROFILE%\.jdks" (
    for /f "delims=" %%d in ('dir /b /ad /o-n "%USERPROFILE%\.jdks" 2^>nul') do (
        if not defined JDK_HOME call :probe_jdk "%USERPROFILE%\.jdks\%%d"
    )
)
if not defined JDK_HOME call :probe_path

if not defined JDK_HOME (
    echo [ERROR] No complete JDK 21+ found - java, javac and jar are required.
    if defined FOUND_VERSION echo         Detected javac version: %FOUND_VERSION%
    if defined JAVA_HOME echo         JAVA_HOME = %JAVA_HOME%
    echo         Please install JDK 21+ or set JAVA_HOME and retry.
    exit /b 1
)
echo [JDK] %FOUND_VERSION%   %JDK_HOME%
echo.

if not exist "target\classes" mkdir "target\classes"
del /s /q "target\classes\*.class" >nul 2>nul

echo [1/3] Compiling sources...
> "target\sources.txt" (
    for /r "src\main\java" %%f in (*.java) do (
        set "SOURCE=%%f"
        set "REL=!SOURCE:%CD%\=!"
        echo "!REL:\=/!"
    )
)
"%JAVAC%" --release 21 -encoding UTF-8 -d "target\classes" "@target\sources.txt"
if errorlevel 1 (
    echo [ERROR] Compilation failed.
    exit /b 1
)

echo [2/3] Packaging target\simos.jar ...
> "target\MANIFEST.MF" echo Manifest-Version: 1.0
>> "target\MANIFEST.MF" echo Main-Class: cn.edu.scau.os.app.SimOsApp
"%JAR%" --create --file "target\simos.jar" --manifest "target\MANIFEST.MF" -C "target\classes" .
if errorlevel 1 (
    echo [ERROR] Packaging failed. Please ensure a complete JDK 21+ is used.
    exit /b 1
)

if /i "%~1"=="build" (
    echo Build complete: target\simos.jar
    exit /b 0
)

if /i "%~1"=="selftest" (
    set "TICKS=%~2"
    if not defined TICKS set "TICKS=600"
    echo [3/3] Running selftest: !TICKS! ticks...
    "%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "target\classes" cn.edu.scau.os.app.SimOsApp --selftest !TICKS!
    if errorlevel 1 exit /b 1
    exit /b 0
)

if /i "%~1"=="test" (
    if not exist "target\test-classes" mkdir "target\test-classes"
    del /s /q "target\test-classes\*.class" >nul 2>nul
    > "target\test-sources.txt" (
        for /r "src\test\java" %%f in (*.java) do (
            set "SOURCE=%%f"
            set "REL=!SOURCE:%CD%\=!"
            echo "!REL:\=/!"
        )
    )
    "%JAVAC%" --release 21 -encoding UTF-8 -cp "target\classes" -d "target\test-classes" "@target\test-sources.txt"
    if errorlevel 1 exit /b 1
    "%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Djava.awt.headless=true -cp "target\classes;target\test-classes" cn.edu.scau.os.RequirementsRegressionTest
    if errorlevel 1 exit /b 1
    "%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Djava.awt.headless=true -cp "target\classes;target\test-classes" cn.edu.scau.os.RobustnessRegressionTest
    if errorlevel 1 exit /b 1
    "%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Djava.awt.headless=true -cp "target\classes;target\test-classes" cn.edu.scau.os.ui.DirectoryTreeRegressionTest
    if errorlevel 1 exit /b 1
    "%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Djava.awt.headless=true -cp "target\classes;target\test-classes" cn.edu.scau.os.ui.TextAreaScrollRegressionTest
    if errorlevel 1 exit /b 1
    "%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Djava.awt.headless=true -cp "target\classes;target\test-classes" cn.edu.scau.os.FileCommandRegressionTest
    if errorlevel 1 exit /b 1
    exit /b 0
)

echo [3/3] Launching SimOS GUI...
start "SimOS" cmd /c "chcp 65001 >nul && "%%JAVA%%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp target\classes cn.edu.scau.os.app.SimOsApp"
endlocal
exit /b 0

:probe_jdk
set "CAND=%~1"
if "%CAND%"=="" goto :eof
if not exist "%CAND%\bin\javac.exe" goto :eof
if not exist "%CAND%\bin\java.exe" goto :eof
if not exist "%CAND%\bin\jar.exe" goto :eof
call :read_version "%CAND%\bin\javac.exe"
if not defined MAJOR goto :eof
if %MAJOR% LSS 21 goto :eof
set "JDK_HOME=%CAND%"
set "JAVAC=%CAND%\bin\javac.exe"
set "JAVA=%CAND%\bin\java.exe"
set "JAR=%CAND%\bin\jar.exe"
goto :eof

:probe_path
where javac >nul 2>nul || goto :eof
where java >nul 2>nul || goto :eof
where jar >nul 2>nul || goto :eof
call :read_version "javac"
if not defined MAJOR goto :eof
if %MAJOR% LSS 21 goto :eof
set "JDK_HOME=(PATH)"
set "JAVAC=javac"
set "JAVA=java"
set "JAR=jar"
goto :eof

:read_version
set "VER="
set "MAJOR="
for /f "tokens=2" %%v in ('"%~1" -version 2^>^&1') do set "VER=%%v"
if not defined VER goto :eof
set "FOUND_VERSION=%VER%"
for /f "tokens=1 delims=." %%m in ("%VER%") do set "MAJOR=%%m"
if not defined MAJOR goto :eof
echo %MAJOR%| findstr /r "^[0-9][0-9]*$" >nul || set "MAJOR="
goto :eof
