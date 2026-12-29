@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist "target\classes" mkdir "target\classes"
if not exist "target\test-classes" mkdir "target\test-classes"

dir /s /b src\main\java\*.java > target\sources.txt
javac -encoding UTF-8 -d target\classes @target\sources.txt
if errorlevel 1 (
    echo [ERROR] Build main FAILED!
    exit /b 1
)

dir /s /b src\test\java\*.java > target\test-sources.txt
javac -encoding UTF-8 -cp target\classes -d target\test-classes @target\test-sources.txt
if errorlevel 1 (
    echo [ERROR] Build tests FAILED!
    exit /b 1
)

(
echo Manifest-Version: 1.0
echo Main-Class: com.collabcommander.server.ServerMain
echo Class-Path: lib/mysql-connector-j-8.4.0.jar
echo.
) > target\MANIFEST.MF
set "JAR_BIN=jar"
where jar >nul 2>nul
if errorlevel 1 (
    if defined JAVA_HOME if exist "%JAVA_HOME%\bin\jar.exe" set "JAR_BIN=%JAVA_HOME%\bin\jar.exe"
)
if "%JAR_BIN%"=="jar" (
    where jar >nul 2>nul
    if errorlevel 1 if exist "C:\Program Files\Java\jdk-22\bin\jar.exe" set "JAR_BIN=C:\Program Files\Java\jdk-22\bin\jar.exe"
)
"%JAR_BIN%" cfm target\CollabCommander-1.0.0.jar target\MANIFEST.MF -C target\classes .
if errorlevel 1 (
    echo [ERROR] Package JAR FAILED!
    exit /b 1
)

echo [OK] Build CollabCommander + JAR (target\CollabCommander-1.0.0.jar) succeeded!
