@echo off
cd /d "%~dp0"
java -version >nul 2>&1
if errorlevel 1 (
    echo Java not found. Please install Java 17 or newer.
    echo Download: https://adoptium.net/
    pause
    exit /b 1
)
java -jar QueryGeneration-standalone.jar
pause
