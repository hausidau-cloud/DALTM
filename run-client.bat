@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist "target\classes" call build.bat
java -Dfile.encoding=UTF-8 -cp target\classes com.collabcommander.client.ClientMain
