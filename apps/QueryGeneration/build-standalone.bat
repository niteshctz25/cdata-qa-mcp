@echo off
:: Double-click this to build QueryGeneration-standalone.jar
cd /d "%~dp0"
powershell -ExecutionPolicy Bypass -File "%~dp0build-standalone.ps1"
pause
