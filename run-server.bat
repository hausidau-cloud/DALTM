@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist "target\classes" call build.bat
java -Dfile.encoding=UTF-8 -cp "target\classes;lib\mysql-connector-j-8.4.0.jar" com.collabcommander.server.ServerMain
