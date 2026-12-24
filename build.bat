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

echo [OK] Build CollabCommander succeeded!
